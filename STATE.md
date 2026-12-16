# esp32-usb-mic

ESP32-S3 firmware that enumerates as a **USB Audio Class microphone (mic only)** and streams WAV/MP3 files from flash into the USB capture stream, so an Android phone records the file as "live mic" audio.
Repo: github.com/ibnusmanedoz/esp32-usb-mic (public). Branch `backup-i2s-mic` = old I2S INMP441 version (never flashed).

## Flow (no PC needed)
1. `tools/prep_audio.sh file.mp3` -> 48 kHz mono 16-bit WAV; `tools/prep_audio.sh -m 40k file.mp3` -> 48 kHz mono MP3 (5 kB/s).
2. `bash tools/audio_check.sh` -> packs main/audio with spiffsgen (tools/local/spiffsgen.py) to confirm it fits (cap ~5.6 MB).
3. `git push` -> GitHub Actions `.github/workflows/build.yml` (espressif/idf:release-v5.4) builds ~4 min, uploads merged `esp32-usb-mic-merged.bin` (bootloader+ptable+app+SPIFFS @0x0).
4. `bash tools/get_firmware.sh` -> `firmware/esp32-usb-mic.bin` (needs $GITHUB_TOKEN).
5. `bash tools/flash.sh` -> `nrflash write --chip esp32s3 --offset 0x0 firmware/esp32-usb-mic.bin --verify` over OTG.

## Status
v0.4 (2026-12-16), commit 8bafb5f, CI run 49803442341 green; merged image 8,323,072 B (ends at 0x7F0000).
- v0.3 worked end-to-end: flashed, phone saw 303A:8000 "KashMoni / ESP32-S3 Mic" (if1 IN ep82), user recorded and played back the audio. BOOT short=next, hold=pause/resume.
- v0.4: fixed 2026-12-16 — player_task stack 4 KB -> 24 KB (minimp3 mp3dec_decode_frame has a ~16 KB mp3dec_scratch_t local; the overflow wedged the app BEFORE tinyusb init, so the board stayed 303A:1001 and no UAC device appeared — that was the whole 'did not work' bug). Flashed + replugged: board now enumerates 303A:8000 KashMoni / ESP32-S3 Mic (if0 audio control, if1 audio streaming IN ep82). Audio quality not yet confirmed by listening.
- On-device MP3 playback via vendored minimp3 (main/minimp3.h + minimp3.c, CC0, MINIMP3_ONLY_MP3). Scan accepts .mp3; mp3 stream decoded frame-by-frame into the same 10 ms chunks, stereo downmixed, rate must equal CONFIG_UAC_SAMPLE_RATE (48 kHz), loops at EOF. mp3_stream_t (~16 KB) + chunk are malloc'd in player_task.
- Partition storage grown 0x3E0000 -> 0x5E0000 (~6.16 MB raw, **5,617,129 B usable** measured with spiffsgen).
- main/audio: 00_college_conversation.mp3 (16 min 25 s student conversation, 48 kHz mono 40 kbps, 4,923,837 B), 01_hello.wav (trimmed to 5 s, 480,078 B), README.txt. 02_track2.wav removed to make room.

## Facts / gotchas
- SPIFFS usable is only ~91% of the partition; `tools/audio_check.sh` is the fast local check (reproduced the CI SpiffsFullError locally).
- NEVER name the merge-bin output like the app (esp32-usb-mic.bin): esptool truncates it -> bootloader at 0x10000 -> unbootable. Workflow asserts app != bootloader at 0x10000.
- Token can push commits but NOT workflow files (no `workflow` scope); edit `.github/workflows/build.yml` via the GitHub contents API.
- Board has 2 USB-C ports: native USB = the mic (303A:8000); the other is a WCH CH343 UART (1A86:55D3), wrong port. Download mode = unplug, hold BOOT, plug in -> 303A:1001. nrflash's post-flash reset does not work -> unplug/replug without BOOT.
- 8 MB layout: nvs@0x9000, phy_init@0xd000, factory 2 MB @0x10000, storage @0x210000 len 0x5E0000. 16 MB module: storage -> 0xBE0000 + CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y.
- main needs `REQUIRES spiffs esp_driver_gpio`. Console (UART): list/next/prev/play N/pause/resume/status.
- Writing the 8.3 MB merged image over OTG takes several minutes.

## Known problems / open questions
- v0.4: decode speed vs realtime and SPIFFS read speed still unverified by listening (underruns would sound as gaps).
- SPIFFS fread speed for a 4.9 MB file not measured.

## Next steps
- Record on the phone and check the 16-min mp3 plays cleanly start to finish (and 01_hello.wav still plays after a BOOT press).
- If the MP3 path underruns: lower MP3 bitrate/decode cost or pre-buffer more in the FIFO.
- Later: audio upload over Wi-Fi/USB, auto-advance playlist, status LED (GPIO48).
