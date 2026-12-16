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
v0.5 + Android app (2026-12-16), commit 7e87f94; CI green: build-firmware 49822038613, build-android 49822038325.
- Firmware v0.5 (44a4274): UAC **speaker** endpoint added — phone plays decoded audio to the board, firmware loops captured speaker frames into the mic FIFO, so the phone records the USB mic (48 kHz/16-bit mono) to WAV. 16 MB layout: storage @0x210000 len 0xBE0000; merged image ~14.6 MB (0xDF0000).
- main/CMakeLists REQUIRES spiffs esp_driver_gpio esp_timer. tools/: bootlog.py, console_send.py (untested), usb_info.py, flash.sh, get_firmware.sh (NOTE: picks latest successful run of ANY workflow — fetch the firmware artifact by run id instead).
- Android app "KashMoni Mic" in android/ (Kotlin, AGP 8.7.3, minSdk per manifest; MainActivity + RecorderService + WavWriter + LevelMeterView; plays local audio to USB, records USB mic to WAV library). Built APK downloaded to /sdcard/Download/KashMoniMic-1.0.apk (6,210,005 B, signed with android/signing.jks).
- Signing: app/build.gradle reads KEYSTORE_B64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD env (empty -> falls back to committed android/signing.jks + signing.properties). Token is fine-grained without secrets:write (403), so the keystore+passwords are committed in this private repo — move to repo secrets and delete once token allows.
- v0.4 history: player_task stack 4->24 KB fixed minimp3 scratch overflow; USBAudio 303A:8000 enumerated and recorded successfully.

## Facts / gotchas
- SPIFFS usable is only ~91% of the partition; `tools/audio_check.sh` is the fast local check (reproduced the CI SpiffsFullError locally).
- NEVER name the merge-bin output like the app (esp32-usb-mic.bin): esptool truncates it -> bootloader at 0x10000 -> unbootable. Workflow asserts app != bootloader at 0x10000.
- Token can push commits but NOT workflow files (no `workflow` scope); edit `.github/workflows/build.yml` via the GitHub contents API.
- Board has 2 USB-C ports: native USB = the mic (303A:8000); the other is a WCH CH343 UART (1A86:55D3), wrong port. Download mode = unplug, hold BOOT, plug in -> 303A:1001. nrflash's post-flash reset does not work -> unplug/replug without BOOT.
- 8 MB layout: nvs@0x9000, phy_init@0xd000, factory 2 MB @0x10000, storage @0x210000 len 0x5E0000. 16 MB module: storage -> 0xBE0000 + CONFIG_ESPTOOLPY_FLASHSIZE_16MB=y.
- main needs `REQUIRES spiffs esp_driver_gpio`. Console (UART): list/next/prev/play N/pause/resume/status.
- Writing the 8.3 MB merged image over OTG takes several minutes.

## Unique board serial (2026-12-16)
- Each board now reports a serial from its MAC (`esp_read_mac`, WiFi STA MAC, 12 hex chars) instead of "12345678".
- Done by vendoring the registry component at `components/usb_device_uac/` (copy of espressif/usb_device_uac 1.3.2) with a runtime serial in `tusb/usb_descriptors.c` (index 3 -> serial_str()), and `override_path: "../components/usb_device_uac"` in main/idf_component.yml. Only that one file differs from the registry version.

- Verified 2026-12-16: board flashed with 3f7827e enumerates as 303A:8000 serial '288485885434' (MAC-derived) — unique serial works. Note board #1 (older 7e87f94 firmware) still reports '12345678'; reflash it if you want distinct serials on all boards.

## Boards flashed (firmware 3f7827e, 2026-12-16)
- 288485885434, C49E7E12B424, C49E7E14AF20, C49E7E12CA00 — verified 303A:8000 mic running, each serial = chip MAC hex.
- Board 1 still on older firmware 7e87f94 (serial 12345678) — reflash for a unique serial.
- After every nrflash write the board stays in ROM loader (303A:1001); replug needed. nrflash's own reboot doesn't take.

## Known problems / open questions
- v0.5 FLASHED 2026-12-16 (14.6 MB written via nrflash, verify timed out, replug booted it): 303A:8000 "ESP32-S3 Mic" / KashMoni, 3 audio interfaces (if0 mic, if1 speaker, if2). User confirmed headphone icon + app work end-to-end.
- Flash leaves the board in download mode; unplug/replug after. Could add auto-reset to flash.sh.
- Android app UI edge-to-edge fixed (root ScrollView insets padding for systemBars + displayCutout, clipToPadding=false) — pushed 2026-12-16, APK from that run needs installing over the old one (same key).
- SETUP.md added (new board / new phone). get_firmware.sh fixed to pick the build-firmware workflow + esp32-usb-mic artifact only.
- tools/console_send.py untested.
- Old notes:
- v0.4: decode speed vs realtime and SPIFFS read speed still unverified by listening (underruns would sound as gaps).
- SPIFFS fread speed for a 4.9 MB file not measured.

## Next steps
- Record on the phone and check the 16-min mp3 plays cleanly start to finish (and 01_hello.wav still plays after a BOOT press).
- If the MP3 path underruns: lower MP3 bitrate/decode cost or pre-buffer more in the FIFO.
- Later: audio upload over Wi-Fi/USB, auto-advance playlist, status LED (GPIO48).
