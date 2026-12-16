# esp32-usb-mic

What: ESP32-S3 firmware that enumerates as a **USB Audio Class microphone (mic only)** and plays WAV files from flash into the USB capture stream, so an Android phone records the file as "live mic" audio.
Repo: github.com/ibnusmanedoz/esp32-usb-mic (public). Branch `backup-i2s-mic` = old I2S INMP441 mic version (never flashed), kept for reference.

## Flow (no PC needed)
1. `tools/prep_audio.sh song.mp3` -> 48 kHz mono 16-bit WAV in `main/audio/`.
2. `git push` -> GitHub Actions `.github/workflows/build.yml` (espressif/idf:release-v5.4) builds ~5 min, uploads merged image `esp32-usb-mic.bin` (bootloader + part table + app + SPIFFS storage @0x0, ~6.2 MB).
3. `bash tools/get_firmware.sh` -> `firmware/esp32-usb-mic.bin` (needs $GITHUB_TOKEN).
4. `bash tools/flash.sh` -> `nrflash write --chip esp32s3 --offset 0x0 ... --verify` over OTG; one-time setup `pkg install libusb termux-api && pip install nrflash`.
   nrflash v1.2.0 (github.com/7wp81x/Termux-ESP-Flasher) talks USB-Serial-JTAG via termux-usb, no root.

## Status
v0.3 (2026-12-16): IDF 5.4, usb_device_uac 1.3.2, storage.bin merged at 0x210000.
- First flash (6,225,920 B via nrflash, MD5 OK) did NOT boot: serial log shows bootloader OK + partition table right, then "Segment 0 0x3fce2810-0x3fce3da0 invalid: overlaps bootloader stack / Factory app partition is not bootable" and a reset loop.
- Root cause found 2026-12-16: CI ran `idf.py merge-bin -o esp32-usb-mic.bin` in build/, i.e. the output name was the SAME as the app input build/esp32-usb-mic.bin. esptool merged into the file it was still reading, so the image contained the bootloader at 0x10000 (and ptable at 0x18000) instead of the app - the app was never in the merged bin. Firmware code was fine.
- Fix: workflow (commit 8c6d69f) now `idf.py merge-bin -o esp32-usb-mic-merged.bin`, uploads that, and asserts app != bootloader at 0x10000 before uploading. get_firmware.sh also rejects a merged image whose 0x10000 slot is a bootloader copy.
- **WORKING 2026-12-16**: fixed CI build (run 49796431051) flashed via nrflash from the phone (6,225,920 B, MD5 8acfbbb2199dc0594dff2dcd8b201d0c). After replugging the board it enumerates as VID:PID 303A:8000, manufacturer "KashMoni", product "ESP32-S3 Mic", 2 interfaces: if0 audio/01 (control), if1 audio/01+02 with ep82 (streaming IN = mic). `tools/usb_info.sh` reports "Audio class interface present".
- nrflash's post-flash reset does NOT work on this board (it stays in ROM download mode, 303A:1001); just unplug/replug the cable without holding BOOT.
- Still to test on the phone: record with a voice recorder / USB Audio Recorder app and confirm the WAV plays as mic input; BOOT short press = next clip, hold = pause/resume.
- Clips: 01_hello.wav (10.1 s), 02_track2.wav (5.9 s).

## Facts / gotchas
- main needs `REQUIRES spiffs esp_driver_gpio` (IDF >=5.3 split driver components).
- Repo token can push commits but NOT workflow files via git (no `workflow` scope); edit `.github/workflows/build.yml` through the GitHub contents API or the web UI (needs a fine-grained token with Workflows permission).
- NEVER name the merge-bin output like the app (esp32-usb-mic.bin): esptool truncates it and the result has the bootloader at 0x10000 -> unbootable.
- serial_log.sh reads the ROM-mode CDC (303A:1001); the app's own USB-Serial-JTAG log needs the app running.
- Board has 2 USB-C ports: native USB = the mic; the other is a USB-UART bridge (WCH CH343, 1A86:55D3 -> "Resource busy", nrflash can't use it).
- Flashing: nrflash's soft reset fails when the app is running (device shows 303A:4001). Put the chip in ROM download mode by hand: unplug, hold BOOT, plug in, hold ~1 s, release -> 303A:1001, then `bash tools/flash.sh`.
- Layout 8 MB: factory 2 MB @0x10000, storage 0x3E0000 @0x210000 (~40 s @48 kHz). 16 MB modules: storage -> 0xBE0000 + `CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y`.
- If the module is really 4 MB flash the 6.2 MB image will fail to flash -> need smaller storage + 4MB flash setting.
- Controls: BOOT (GPIO0) short = next track, hold = pause/resume; UART console: list/next/prev/play N/pause/resume/status.

## Known problems / open questions
- Unconfirmed: Android phone enumeration (UAC2 vs very old kernels), recording app picking the USB mic, flash size of the module.
- 6.2 MB flash over OTG may take a couple of minutes.

## Next steps
- Flash + test on the phone, record a clip, confirm Android's recorder sees "ESP32-S3 Mic".
- Later: on-device MP3, audio upload over Wi-Fi/USB, auto-advance playlist, status LED (GPIO48).
