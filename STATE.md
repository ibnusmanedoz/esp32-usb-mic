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
v0.2 (2026-12-16): CI build green (run 49789823836, commit e5623db): IDF 5.4, usb_device_uac 1.3.2, storage.bin merged at 0x210000.
**Flashed to hardware 2026-12-16** from the phone via nrflash: 6,225,920 B at 0x0, 31.5 s (~193 KB/s), MD5 verify OK (ba5477739b299122c6622408b57e4f50), rebooted into app. Not yet confirmed working as a USB mic on the phone. Clips: 01_hello.wav (10.1 s), 02_track2.wav (5.9 s).

## Facts / gotchas
- main needs `REQUIRES spiffs esp_driver_gpio` (IDF >=5.3 split driver components).
- Repo token can push commits but NOT workflow files via git (no `workflow` scope); edit `.github/workflows/build.yml` through the GitHub contents API or the web UI.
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
