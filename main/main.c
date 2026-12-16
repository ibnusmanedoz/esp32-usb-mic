/*
 * ESP32-S3 "USB microphone" that plays WAV/MP3 files stored in flash.
 *
 * The board enumerates as a USB Audio Class device with a single capture
 * (microphone) channel. A player task streams the current WAV (PCM 16-bit
 * mono at CONFIG_UAC_SAMPLE_RATE) into a small FIFO; the UAC mic callback
 * drains that FIFO at exactly the rate the USB host is recording at, so the
 * phone just "hears" the file as live microphone audio.
 *
 * Audio files in main/audio/, packed into the "storage" SPIFFS partition at
 * build time:
 *   .wav  - 48 kHz (or CONFIG_UAC_SAMPLE_RATE) mono 16-bit PCM (uncompressed)
 *   .mp3  - 48 kHz mono MPEG layer 3, decoded on the fly by minimp3 (~12x
 *           smaller than WAV, so a long recording fits in flash)
 *
 * Phone audio (v0.5): the board also enumerates a USB Audio Class *speaker*
 * (host -> device, OUT endpoint). Anything the phone plays to it is
 * downmixed to mono and pushed into the same FIFO, so the phone can play any
 * file it likes and the mic "hears" it. Phone audio wins over the flash
 * track; when the phone stops sending (0.4 s of silence) the flash track
 * takes over again from the start.
 *
 * Control: BOOT button (GPIO0) short press = next track, long press = pause/resume.
 *          Serial console (UART port): help / list / next / prev / play N / pause / resume / status
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <dirent.h>

#include "sdkconfig.h"
#include "esp_err.h"
#include "esp_log.h"
#include "esp_spiffs.h"
#include "esp_timer.h"
#include "driver/gpio.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/stream_buffer.h"
#include "usb_device_uac.h"
#include "minimp3.h"

static const char *TAG = "usbmic";

#define SPIFFS_BASE     "/audio"
#define STORAGE_LABEL   "storage"
#define BUTTON_GPIO     GPIO_NUM_0

#define UAC_RATE        CONFIG_UAC_SAMPLE_RATE
#define FRAME_BYTES     2                                   /* 16-bit mono */
#define BYTES_PER_MS    (UAC_RATE / 1000 * FRAME_BYTES)     /* 96 @ 48 kHz */
#define CHUNK_MS        CONFIG_UAC_MIC_INTERVAL_MS          /* must match the UAC driver */
#define CHUNK_BYTES     (BYTES_PER_MS * CHUNK_MS)           /* 960 @ 48 kHz / 10 ms */
#define FIFO_MS         250                                 /* playback look-ahead */
#define FIFO_BYTES      (BYTES_PER_MS * FIFO_MS)

#define MAX_TRACKS      32
#define NAME_LEN        48

typedef struct {
    uint32_t data_off;  /* file offset of the first PCM byte */
    uint32_t data_len;  /* PCM byte count (even) */
} wav_info_t;

static char s_names[MAX_TRACKS][NAME_LEN];
static int s_track_count;
static volatile int s_track = -1;       /* current track index, -1 = none */
static volatile bool s_playing;
static StreamBufferHandle_t s_fifo;

/* Phone audio arriving on the UAC speaker endpoint takes priority over flash */
#define SPK_CHANNELS         CONFIG_UAC_SPEAKER_CHANNEL_NUM
#define USB_AUDIO_GAP_US     400000     /* phone audio "has stopped" after 400 ms */
static volatile int64_t s_usb_last_us;
static int16_t s_mono_buf[CHUNK_BYTES / 2];

static bool usb_stream_active(void)
{
    int64_t last = s_usb_last_us;
    return last != 0 && (esp_timer_get_time() - last) < USB_AUDIO_GAP_US;
}

/* ------------------------------------------------------------------ storage */

static int name_cmp(const void *a, const void *b)
{
    return strcasecmp((const char *)a, (const char *)b);
}

static void scan_tracks(void)
{
    DIR *d = opendir(SPIFFS_BASE);
    if (d == NULL) {
        ESP_LOGE(TAG, "cannot open %s", SPIFFS_BASE);
        return;
    }
    s_track_count = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        const char *n = e->d_name;
        size_t l = strlen(n);
        if (l < 5 || l >= NAME_LEN ||
            (strcasecmp(n + l - 4, ".wav") != 0 && strcasecmp(n + l - 4, ".mp3") != 0)) {
            continue;
        }
        if (s_track_count >= MAX_TRACKS) {
            ESP_LOGW(TAG, "more than %d files, ignoring the rest", MAX_TRACKS);
            break;
        }
        strcpy(s_names[s_track_count], n);
        s_track_count++;
    }
    closedir(d);
    qsort(s_names, s_track_count, NAME_LEN, name_cmp);

    for (int i = 0; i < s_track_count; i++) {
        ESP_LOGI(TAG, "track %d: %s", i + 1, s_names[i]);
    }
    if (s_track_count == 0) {
        ESP_LOGW(TAG, "no .wav/.mp3 files in %s - flash the storage image (idf.py flash)", SPIFFS_BASE);
    }
}

/* Check that the file is PCM, mono, 16-bit, at the UAC sample rate. */
static bool wav_check(FILE *f, wav_info_t *out)
{
    uint8_t hdr[12];
    if (fread(hdr, 1, 12, f) != 12 || memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) {
        ESP_LOGE(TAG, "not a RIFF/WAVE file");
        return false;
    }
    fseek(f, 0, SEEK_END);
    long fsize = ftell(f);
    fseek(f, 12, SEEK_SET);
    bool have_fmt = false;

    while (true) {
        uint8_t ch[8];
        if (fread(ch, 1, 8, f) != 8) {
            break;
        }
        uint32_t size = (uint32_t)ch[4] | (uint32_t)ch[5] << 8 | (uint32_t)ch[6] << 16 | (uint32_t)ch[7] << 24;
        long next = ftell(f) + (long)size + (long)(size & 1);

        if (memcmp(ch, "fmt ", 4) == 0) {
            uint8_t fmt[16];
            if (size < 16 || fread(fmt, 1, 16, f) != 16) {
                return false;
            }
            uint16_t tag  = (uint16_t)(fmt[0] | fmt[1] << 8);
            uint16_t chn  = (uint16_t)(fmt[2] | fmt[3] << 8);
            uint32_t rate = (uint32_t)fmt[4] | (uint32_t)fmt[5] << 8 | (uint32_t)fmt[6] << 16 | (uint32_t)fmt[7] << 24;
            uint16_t bits = (uint16_t)(fmt[14] | fmt[15] << 8);
            if (tag != 1 || chn != 1 || bits != 16 || rate != UAC_RATE) {
                ESP_LOGE(TAG, "unsupported WAV (tag=%u ch=%u bits=%u rate=%lu) - need PCM, 1 ch, 16-bit, %d Hz",
                         tag, chn, bits, (unsigned long)rate, UAC_RATE);
                return false;
            }
            have_fmt = true;
        } else if (memcmp(ch, "data", 4) == 0) {
            if (!have_fmt) {
                return false;
            }
            long off = ftell(f);
            uint32_t len = size;
            if (len == 0 || len == 0xFFFFFFFFu || (long)len > fsize - off) {
                len = (uint32_t)(fsize - off);      /* streaming WAV with unknown length */
            }
            len &= ~(uint32_t)(FRAME_BYTES - 1);
            if (len < FRAME_BYTES) {
                ESP_LOGE(TAG, "empty data chunk");
                return false;
            }
            out->data_off = (uint32_t)off;
            out->data_len = len;
            return true;
        }
        if (next <= 12 || next >= fsize) {
            break;
        }
        fseek(f, next, SEEK_SET);
    }
    ESP_LOGE(TAG, "no data chunk found");
    return false;
}

/* ------------------------------------------------------------------ controls */

static void log_state(void)
{
    if (s_track < 0 || s_track >= s_track_count) {
        ESP_LOGI(TAG, "state: no track loaded");
    } else {
        ESP_LOGI(TAG, "state: %s, track %d/%d: %s",
                 s_playing ? "playing (looping)" : "paused", s_track + 1, s_track_count, s_names[s_track]);
    }
}

static void next_track(void)
{
    if (s_track_count == 0) {
        return;
    }
    s_track = (s_track + 1) % s_track_count;
    s_playing = true;
    log_state();
}

static void prev_track(void)
{
    if (s_track_count == 0) {
        return;
    }
    s_track = (s_track <= 0) ? s_track_count - 1 : s_track - 1;
    s_playing = true;
    log_state();
}

static void play_track(int idx)
{
    if (idx < 0 || idx >= s_track_count) {
        return;
    }
    s_track = idx;
    s_playing = true;
    log_state();
}

static void toggle_pause(void)
{
    if (s_track_count == 0) {
        return;
    }
    s_playing = !s_playing;
    log_state();
}

/* ------------------------------------------------------------------ USB mic */

/* Called by the UAC driver every CONFIG_UAC_MIC_INTERVAL_MS. Must fill the
 * whole buffer: whatever the FIFO cannot supply is sent as silence. */
static esp_err_t uac_mic_cb(uint8_t *buf, size_t len, size_t *bytes_read, void *cb_ctx)
{
    size_t n = xStreamBufferReceive(s_fifo, buf, len, 0);
    if (n < len) {
        memset(buf + n, 0, len - n);
    }
    *bytes_read = len;
    return ESP_OK;
}

/* Called by the UAC driver with each block the phone plays to the speaker
 * endpoint. Downmix to mono and push into the mic FIFO; never block here
 * (spk task), so drop the overflow if the FIFO is full. */
static esp_err_t uac_spk_cb(uint8_t *buf, size_t len, void *cb_ctx)
{
    const int16_t *pcm = (const int16_t *)buf;
    size_t frames = len / (SPK_CHANNELS * sizeof(int16_t));
    if (frames > sizeof(s_mono_buf) / sizeof(s_mono_buf[0])) {
        frames = sizeof(s_mono_buf) / sizeof(s_mono_buf[0]);
    }
    if (SPK_CHANNELS == 1) {
        memcpy(s_mono_buf, pcm, frames * sizeof(int16_t));
    } else {
        for (size_t i = 0; i < frames; i++) {
            int32_t v = 0;
            for (int c = 0; c < SPK_CHANNELS; c++) {
                v += pcm[i * SPK_CHANNELS + c];
            }
            s_mono_buf[i] = (int16_t)(v / SPK_CHANNELS);
        }
    }
    if (frames > 0) {
        s_usb_last_us = esp_timer_get_time();
        xStreamBufferSend(s_fifo, s_mono_buf, frames * sizeof(int16_t), 0);
    }
    return ESP_OK;
}

/* ------------------------------------------------------------------ tasks */

/* ------------------------------------------------------------------ mp3 */

#define MP3_BUF 4096        /* input staging buffer (> one max-size mp3 frame) */

typedef struct {
    mp3dec_t            dec;
    mp3dec_frame_info_t info;
    int16_t             pcm[MINIMP3_MAX_SAMPLES_PER_FRAME];
    uint8_t             in[MP3_BUF];
    size_t              in_len;     /* bytes currently in in[] */
    int                 pcm_pos;    /* mono samples already handed out of pcm[] */
    int                 pcm_len;    /* mono samples in pcm[] */
    bool                eof;
    bool                started;    /* first decoded frame seen */
} mp3_stream_t;

static void mp3_reset(FILE *f, mp3_stream_t *m)
{
    mp3dec_init(&m->dec);
    m->in_len = 0;
    m->pcm_pos = 0;
    m->pcm_len = 0;
    m->eof = false;
    m->started = false;
    fseek(f, 0, SEEK_SET);
}

/* Decode the next block of mono PCM into m->pcm (m->pcm_len samples, m->pcm_pos = 0).
 * Returns the sample count, 0 at end of file, -1 on an unsupported stream. */
static int mp3_next_block(FILE *f, mp3_stream_t *m)
{
    for (;;) {
        if (m->in_len == 0) {
            if (m->eof) {
                return 0;
            }
            size_t n = fread(m->in, 1, MP3_BUF, f);
            if (n == 0) {
                m->eof = true;
                return 0;
            }
            m->in_len = n;
        }

        int samples = mp3dec_decode_frame(&m->dec, m->in, (int)m->in_len, m->pcm, &m->info);
        int used = m->info.frame_bytes;

        if (used <= 0) {
            /* Need more bytes to complete a frame. If the buffer is full and no
             * frame was found, drop everything except the last 3 bytes (a sync
             * word can straddle the buffer boundary) and read more. */
            if (m->in_len >= MP3_BUF) {
                memmove(m->in, m->in + m->in_len - 3, 3);
                m->in_len = 3;
            }
            if (m->eof) {
                return 0;
            }
            size_t n = fread(m->in + m->in_len, 1, MP3_BUF - m->in_len, f);
            if (n == 0) {
                m->eof = true;
                return 0;
            }
            m->in_len += n;
            continue;
        }

        if ((size_t)used > m->in_len) {
            used = (int)m->in_len;
        }
        memmove(m->in, m->in + used, m->in_len - used);
        m->in_len -= used;

        if (samples <= 0) {
            continue;                   /* junk skipped or a non-audio frame */
        }

        if (!m->started) {
            m->started = true;
            ESP_LOGI(TAG, "mp3 stream: %d Hz, %d ch, %d kbps", m->info.hz, m->info.channels, m->info.bitrate_kbps);
            if (m->info.hz != UAC_RATE) {
                ESP_LOGE(TAG, "mp3 must be %d Hz (this one is %d Hz) - convert with tools/prep_audio.sh -m 40k",
                         UAC_RATE, m->info.hz);
                return -1;
            }
        }
        if (m->info.channels == 2) {
            for (int i = 0; i < samples; i++) {
                m->pcm[i] = (int16_t)(((int)m->pcm[2 * i] + (int)m->pcm[2 * i + 1]) / 2);
            }
        }
        m->pcm_pos = 0;
        m->pcm_len = samples;
        return samples;
    }
}

/* Push one CHUNK_BYTES block to the FIFO (blocks with a short timeout while the
 * FIFO is full, i.e. while the host is not recording, so pause/track change
 * stays responsive). Returns false if playback was paused or the track changed. */
static bool push_chunk(const uint8_t *buf, int idx)
{
    size_t sent = 0;
    while (sent < CHUNK_BYTES && s_playing && s_track == idx && !usb_stream_active()) {
        sent += xStreamBufferSend(s_fifo, buf + sent, CHUNK_BYTES - sent, pdMS_TO_TICKS(20));
    }
    return sent == CHUNK_BYTES;
}

/* Loops the current mp3 track into the FIFO until paused or the track changes. */
static void play_mp3(FILE *f, int idx, uint8_t *chunk, mp3_stream_t *m)
{
    int16_t *dst = (int16_t *)chunk;
    const size_t need = CHUNK_BYTES / 2;            /* samples per chunk */

    mp3_reset(f, m);
    xStreamBufferReset(s_fifo);                     /* we are the only writer */

    while (s_playing && s_track == idx) {
        size_t got = 0;
        while (got < need) {
            if (m->pcm_pos >= m->pcm_len) {
                int n = mp3_next_block(f, m);
                if (n < 0) {
                    return;
                }
                if (n == 0) {
                    mp3_reset(f, m);                /* end of file: loop the track */
                    continue;
                }
            }
            size_t take = (size_t)(m->pcm_len - m->pcm_pos);
            if (take > need - got) {
                take = need - got;
            }
            memcpy(dst + got, m->pcm + m->pcm_pos, take * sizeof(int16_t));
            m->pcm_pos += (int)take;
            got += take;
        }
        if (!push_chunk(chunk, idx)) {
            break;
        }
    }
}

/* Reads the current track and keeps the FIFO topped up. It only advances when
 * the host is actually recording (the FIFO drains), so the phone hears the
 * track from the beginning no matter when it starts recording. */
static void player_task(void *arg)
{
    uint8_t *chunk = malloc(CHUNK_BYTES);
    mp3_stream_t *mp3 = malloc(sizeof(mp3_stream_t));
    if (chunk == NULL || mp3 == NULL) {
        ESP_LOGE(TAG, "out of memory");
        vTaskDelete(NULL);
        return;
    }

    for (;;) {
        int idx = s_track;
        if (usb_stream_active()) {
            /* The phone is playing its own audio: stay off the FIFO. When it
             * stops we come back here and restart the flash track. */
            vTaskDelay(pdMS_TO_TICKS(20));
            continue;
        }
        if (!s_playing || idx < 0 || idx >= s_track_count) {
            vTaskDelay(pdMS_TO_TICKS(20));
            continue;
        }

        char path[sizeof(SPIFFS_BASE) + NAME_LEN];
        snprintf(path, sizeof(path), SPIFFS_BASE "/%s", s_names[idx]);
        FILE *f = fopen(path, "rb");
        if (f == NULL) {
            ESP_LOGE(TAG, "cannot open %s", path);
            s_playing = false;
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }

        size_t nl = strlen(s_names[idx]);
        bool is_mp3 = (nl >= 4 && strcasecmp(s_names[idx] + nl - 4, ".mp3") == 0);

        if (is_mp3) {
            ESP_LOGI(TAG, "playing %s (mp3, loops)", s_names[idx]);
            play_mp3(f, idx, chunk, mp3);
        } else {
            wav_info_t w;
            if (!wav_check(f, &w)) {
                ESP_LOGE(TAG, "skipping %s", s_names[idx]);
                fclose(f);
                s_playing = false;
                vTaskDelay(pdMS_TO_TICKS(200));
                continue;
            }

            /* We are the only writer, so resetting the FIFO here is safe. */
            xStreamBufferReset(s_fifo);
            fseek(f, (long)w.data_off, SEEK_SET);
            ESP_LOGI(TAG, "playing %s (%lu ms, loops)", s_names[idx], (unsigned long)(w.data_len / BYTES_PER_MS));

            while (s_playing && s_track == idx) {
                size_t got = 0;
                while (got < CHUNK_BYTES) {
                    size_t n = fread(chunk + got, 1, CHUNK_BYTES - got, f);
                    if (n == 0) {
                        fseek(f, (long)w.data_off, SEEK_SET);   /* loop the track */
                        continue;
                    }
                    got += n;
                }
                if (!push_chunk(chunk, idx)) {
                    break;
                }
            }
        }
        fclose(f);
        ESP_LOGI(TAG, "stopped %s", s_names[idx]);
    }
}

static void button_task(void *arg)
{
    gpio_config_t io = {
        .pin_bit_mask = 1ULL << BUTTON_GPIO,
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE,
    };
    ESP_ERROR_CHECK(gpio_config(&io));

    int stable = 1;
    int count = 0;
    TickType_t pressed_at = 0;

    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(15));
        int lvl = gpio_get_level(BUTTON_GPIO);
        if (lvl == stable) {
            count = 0;
            continue;
        }
        if (++count < 3) {          /* ~45 ms debounce */
            continue;
        }
        stable = lvl;
        count = 0;
        if (stable == 0) {
            pressed_at = xTaskGetTickCount();
        } else {
            TickType_t held = xTaskGetTickCount() - pressed_at;
            if (held > pdMS_TO_TICKS(800)) {
                toggle_pause();
            } else {
                next_track();
            }
        }
    }
}

static void console_task(void *arg)
{
    char line[64];
    printf("usbmic console: help | list | next | prev | play N | pause | resume | status\n");
    for (;;) {
        if (fgets(line, sizeof(line), stdin) == NULL) {
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        char *p = line;
        while (*p == ' ' || *p == '\t') {
            p++;
        }
        size_t n = strlen(p);
        while (n > 0 && (p[n - 1] == '\n' || p[n - 1] == '\r' || p[n - 1] == ' ')) {
            p[--n] = '\0';
        }
        if (n == 0) {
            continue;
        }
        if (strcmp(p, "help") == 0) {
            printf("commands: list | next | prev | play N | pause | resume | status\n");
        } else if (strcmp(p, "list") == 0) {
            if (s_track_count == 0) {
                printf("no tracks\n");
            }
            for (int i = 0; i < s_track_count; i++) {
                printf("%2d  %s%s\n", i + 1, s_names[i], (i == s_track) ? "  <-" : "");
            }
        } else if (strcmp(p, "next") == 0) {
            next_track();
        } else if (strcmp(p, "prev") == 0) {
            prev_track();
        } else if (strncmp(p, "play", 4) == 0) {
            int idx = atoi(p + 4);
            if (idx >= 1 && idx <= s_track_count) {
                play_track(idx - 1);
            } else {
                printf("no such track\n");
            }
        } else if (strcmp(p, "pause") == 0) {
            s_playing = false;
            log_state();
        } else if (strcmp(p, "resume") == 0) {
            if (s_track_count > 0) {
                s_playing = true;
                log_state();
            }
        } else if (strcmp(p, "status") == 0) {
            log_state();
        } else {
            printf("unknown: %s\n", p);
        }
        fflush(stdout);
    }
}

/* ------------------------------------------------------------------ main */

void app_main(void)
{
    esp_vfs_spiffs_conf_t conf = {
        .base_path = SPIFFS_BASE,
        .partition_label = STORAGE_LABEL,
        .max_files = 4,
        .format_if_mount_failed = true,
    };
    esp_err_t err = esp_vfs_spiffs_register(&conf);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "SPIFFS mount failed: %s", esp_err_to_name(err));
    } else {
        size_t total = 0, used = 0;
        if (esp_spiffs_info(STORAGE_LABEL, &total, &used) == ESP_OK) {
            ESP_LOGI(TAG, "storage: %u KB total, %u KB used", (unsigned)(total / 1024), (unsigned)(used / 1024));
        }
        scan_tracks();
    }

    s_fifo = xStreamBufferCreate(FIFO_BYTES, 1);
    configASSERT(s_fifo != NULL);

    if (s_track_count > 0) {
        s_track = 0;
        s_playing = true;
    }

    xTaskCreate(player_task, "player", 24576, NULL, 5, NULL);   /* minimp3 puts ~16 KB scratch on the stack */
    xTaskCreate(button_task, "button", 3072, NULL, 3, NULL);
    xTaskCreate(console_task, "console", 4096, NULL, 2, NULL);

    ESP_LOGI(TAG, "enumerating as USB microphone: %d Hz, 1 ch, 16-bit, %d ms chunks",
             UAC_RATE, CHUNK_MS);

    uac_device_config_t cfg = {
        .skip_tinyusb_init = false,
        .output_cb = uac_spk_cb,    /* phone audio in -> same FIFO as mic */
        .input_cb = uac_mic_cb,
        .set_mute_cb = NULL,
        .set_volume_cb = NULL,
        .cb_ctx = NULL,
    };
    ESP_ERROR_CHECK(uac_device_init(&cfg));
}
