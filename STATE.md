# esp32-usb-mic

What: ESP32-S3 firmware that enumerates as a **USB Audio Class microphone (mic only)** and plays WAV files from flash into the USB capture stream, so a phone records the file as "live mic" audio.
Stack: ESP-IDF (v5.5.x recommended, >= 5.3), `espressif/usb_device_uac` ^1.3.2 (TinyUSB), built-in `spiffs`. Path: `~/KashMoniProjects/esp32-usb-mic`.

## Build / run (on a PC with ESP-IDF)
`idf.py set-target esp32s3 && idf.py build && idf.py -p <UART port> flash monitor`
Audio: 48 kHz mono 16-bit PCM `.wav` in `main/audio/` (`tools/prep_audio.sh x.mp3` converts, needs ffmpeg).
`spiffs_create_partition_image(storage audio FLASH_IN_PROJECT)` packs + flashes it with the app.
Controls: BOOT (GPIO0) short = next track, long = pause/resume; UART console: list/next/prev/play N/pause/resume/status.
Layout: `partitions.csv` is 8 MB safe (factory 2 MB @0x10000, storage 0x3E0000 @0x210000, ~40 s @48 kHz). 16 MB modules: storage -> 0xBE0000 + `CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y`.
Config (`sdkconfig.defaults`): mic only (SPEAKER=0, MIC=1), 48000 Hz, 10 ms interval, FREERTOS_HZ=1000, product "ESP32-S3 Mic", VID:PID 303A:8000.

## Status
v0.1 (2026-12-16): all files written. **Not yet built with ESP-IDF, not flashed** - only `clang -fsyntax-only` checked against stub headers. Test clips in `main/audio`: 01_hello.wav (10.1 s TTS), 02_track2.wav (5.9 s TTS).

## Known problems / open questions
- Board has 2x USB-C: user must use the native-USB port (other is a USB-UART bridge, for the serial monitor).
- Phone model/OS unconfirmed (Android assumed; iPhone needs 15+/USB-C or a camera adapter).
- `usb_device_uac` v1.3.x speaks UAC2; very old Android kernels may not enumerate it.
- No CI: Termux can't run the ESP-IDF xtensa toolchain, so the build must happen on a PC or in GitHub Actions.
- Flash size of the user's modules unknown (assumed 8 MB safe layout).

## Next steps
- Optional: GitHub Actions workflow (espressif/esp-idf action) to build the .bin in the cloud.
- Later: on-device MP3 (minimp3), audio upload over Wi-Fi/USB, status LED (GPIO48 likely), auto-advance playlist.
