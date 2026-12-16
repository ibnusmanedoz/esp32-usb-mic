# esp32-usb-mic

ESP32-S3 firmware that turns the board into a **USB microphone** (USB Audio Class device, mic only) and streams WAV/MP3 files from flash into it. Plug the board into a phone (or PC), start recording on the phone, and the phone records the WAV as if it were live microphone audio.

Built on ESP-IDF with Espressif's `usb_device_uac` component (TinyUSB). The whole loop (edit audio -> cloud build -> flash from the phone) runs without a PC; see "Build in the cloud" and "Flash from the phone".

## How it works

```
main/audio/*.wav|*.mp3  ->  SPIFFS "storage" partition (+ minimp3 decoder for mp3)
        |  player task (keeps a 250 ms FIFO topped up)
        v
   UAC mic callback (10 ms = 960 bytes @ 48 kHz mono 16-bit)  ->  TinyUSB  ->  USB-C  ->  phone
```

The player only advances while the host is pulling audio, so the track starts from the beginning whenever the phone begins recording, and it loops until you skip.

## Hardware

- ESP32-S3 dev board with two USB-C ports (like the ones in the photo).
  - **USB / OTG port** (wired straight to the ESP32-S3's USB pins) = the microphone. This is the one that goes to the phone.
  - **UART / COM port** (through the USB-serial chip) = optional serial log + console, can stay on a PC.
    If you are unsure which is which: the UART port shows up as a COM/ttyUSB port on a PC; the native USB port is the other one.
- Phone: Android (UAC 2.0, Linux `snd-usb-audio`) or iPhone 15+/iPad with USB-C. Android phones act as USB host and power the board over the cable. If a USB-C to USB-C cable does not work, use an OTG adapter (USB-A female) + a USB-A to USB-C cable.
- The board itself is powered by the phone (about 100 mA), nothing else is needed.

## Audio files

Put `.wav` or `.mp3` files in `main/audio/`. They play in alphabetical order; the first one starts on power-up.

**WAV** - PCM, mono, 16-bit, 48000 Hz (or whatever you set `CONFIG_UAC_SAMPLE_RATE` to): 96 kB/s, only good for short clips.
**MP3** - mono, 48000 Hz, 40 kbps (default): 5 kB/s, **~12x smaller**; decoded on the fly by `minimp3` (`main/minimp3.c`, CC0) and output at 48 kHz, so the phone still sees a 48 kHz mic.

```bash
tools/prep_audio.sh clip.mp3                 # -> main/audio/clip.wav  (48 kHz mono 16-bit PCM)
tools/prep_audio.sh -m 40k long.mp3          # -> main/audio/long.mp3  (48 kHz mono MP3, 5 kB/s)
tools/prep_audio.sh -r 16000 clip.mp3        # small WAV, set CONFIG_UAC_SAMPLE_RATE=16000 to match
```

The script needs `ffmpeg` (on the phone: `pkg install ffmpeg`; `-m` needs libmp3lame). Files are packed into the `storage` partition at build time, so adding audio = rebuild + flash (no separate upload step).

Capacity in the default 8 MB partition layout (`storage` = `0x5E0000`, about 6.1 MB usable):

| Format | Size per second | Audio that fits |
|---|---|---|
| WAV 48 kHz | 96 kB/s | ~60 s |
| WAV 16 kHz | 32 kB/s | ~3 min |
| MP3 48 kHz mono 40 kbps | 5 kB/s | **~19 min** |
| MP3 48 kHz mono 32 kbps | 4 kB/s | ~24 min |

(The current `main/audio/` holds `00_college_conversation.mp3`, 16 min 25 s, 4.9 MB.) On a 16 MB module, grow `storage` to `0xBE0000` in `partitions.csv` and set `CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y` in `sdkconfig.defaults` for double the room. Check your module: `idf.py flash` prints "Detected flash size" (or run `esptool.py flash_id`).

An MP3 must be **48 kHz** (the firmware rejects other rates with a log message) and mono is recommended (stereo files are downmixed to mono).

## Build in the cloud (no PC needed)

The repo `github.com/ibnusmanedoz/esp32-usb-mic` has a GitHub Actions workflow (`.github/workflows/build.yml`) that runs `idf.py build` in the `espressif/idf:release-v5.4` container and uploads the merged image `esp32-usb-mic.bin` (bootloader + partition table + app + SPIFFS audio at offset 0) as the artifact `esp32-usb-mic`. Every push to `main` starts a build (~5 min).

On the phone, in Termux:

```bash
bash tools/get_firmware.sh     # pulls the newest artifact -> firmware/esp32-usb-mic.bin
```

On a PC with ESP-IDF v5.3+ you can of course still build locally: `idf.py set-target esp32s3 && idf.py build`.

## Flash from the phone (Termux, no root, no PC)

```bash
pkg install -y libusb termux-api && pip install nrflash   # one-time
bash tools/flash.sh                                       # nrflash write 0x0 firmware.bin --verify
```

`tools/flash.sh` uses [nrflash](https://github.com/7wp81x/Termux-ESP-Flasher), which talks to the chip's USB-Serial-JTAG peripheral directly over the USB file descriptor that `termux-usb` hands out. Needs the **Termux:API** app (F-Droid). Plug the board's **native USB port** into the phone through OTG; a "Allow Termux to access USB device?" dialog pops up - tap OK. If it cannot enter download mode, hold BOOT while plugging in, then run the command again.

PC alternative: `idf.py -p /dev/ttyUSB0 flash monitor` on the **UART port**, or `esptool.py --chip esp32s3 write_flash 0x0 firmware/esp32-usb-mic.bin`.

## Using it

1. Plug the board's **native USB port** into the phone with a USB-C cable.
2. The board boots, shows up as "ESP32-S3 Mic" and starts looping the first track (`00_college_conversation.mp3`) as soon as an app records from it.
3. On the phone, open a recorder app (or any app that records audio), make sure its input is the USB mic if it lets you pick, and record. You should hear the TTS test clip.

Controls:

- **BOOT button (GPIO0)**: short press = next track, hold > 0.8 s = pause / resume.
- **Serial console** on the UART port: `list`, `next`, `prev`, `play N`, `pause`, `resume`, `status`, `help`.

## Troubleshooting

- **Nothing appears on the phone**: make sure it's the native USB port (not the UART one), the cable is a data cable, and the phone supports USB host mode (try an OTG adapter). `dmesg`/`lsusb` on a Linux PC or Device Manager on Windows is the quickest sanity check: you should see a USB audio device with one microphone input.
- **Phone records from its own mic**: in the recorder app pick "USB" as input source; some apps ignore USB mics, try another recorder. Also try unplugging/replugging while the app is open.
- **Crackling / gaps**: the phone is not draining fast enough (other USB traffic) - or the board is browning out on a weak OTG port. Try a different cable/adapter.
- **Host is a Mac**: enable `CONFIG_UAC_SUPPORT_MACOS=y` in `sdkconfig.defaults` and rebuild (this can break Windows hosts).
- **Windows host**: known to work with the default settings; the device appears under "Sound > Recording" as "ESP32-S3 Mic".

## Not done yet (next steps)

- Uploading new audio over Wi-Fi or USB instead of rebuilding.
- Auto-advance through the playlist instead of looping one track.
- Status LED (WS2812 on GPIO48 on many S3 boards).
