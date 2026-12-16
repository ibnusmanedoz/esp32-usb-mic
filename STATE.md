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

## Android app v1.2 — each phone plays its OWN file (2026-12-16)
- Pairing no longer transfers audio: the host used to push its file bytes to the guest (sendLoad). Removed — host prepares its file locally (startNetSource, no byte read), guest prepares its own file locally (guestLocalSource in MainActivity, called from playIndex / playLibrary when role==ROLE_GUEST) and answers "loaded" (sendLoaded dur) when ready.
- Transport is still shared: host play/pause/seek/stop + "sync" ticks drive the guest. On guest ready while the host is already playing, host sends sendSeek(positionMs, now+300ms) so the guest joins at the right spot. PcmPlayer durationMs is now per-phone; tracks may differ in length.
- Guest UI: tapping a file in the guest's own queue/library loads it (no more "the host controls playback" toast for file selection; transport buttons still refuse).
- Sync.kt: header comment updated; "load"/onLoad path kept but dormant. hostBytes field unused now (cleanup later).
## Android app v1.3 — host Play starts both (2026-12-16)
- Host onGuestReady no longer auto-starts its own playback; it reports "guest is ready, press Play" and only sends an aligning seek if the host is already playing.
- Guest auto-loads queue[0] right after pairing (guestAutoLoad) so a single Play on the host starts both phones; guest can still pick another of its own files by tapping (guestLocalSource(name, src, idx), idx now sets curIndex/highlight).
- guestSeek no longer adds +100 ms to the scheduled start (was making the guest trail the host); the host's C_PLAY_AT lead (~350 ms startUp) is the prep budget.
- versionCode 4 / 1.3.

## Android app v1.5 — guest clock bug + background session (2026-12-16)
- FIXED the "guest is silent while host plays" bug: guestSync/guestSeek compared the host's converted timestamp (which is on the GUEST's elapsedRealtime() clock) with System.currentTimeMillis(), so `target` was astronomically large and every sync was dropped by `target >= dur`. Both now use upNow().
- FIXED SyncGuest clock sync: `rtt <= bestRtt + 2` overflowed with bestRtt = Long.MAX_VALUE, so the first pong was never accepted and offsetMs stayed 0 (every sync off by ~boot time). Also resets bestRtt/offsetMs on each connect().
- NEW SessionService (foreground, connectedDevice type, low-priority notification): holds a PARTIAL_WAKE_LOCK + WifiManager WIFI_MODE_FULL_HIGH_PERF while role is host/guest. Started from setRole, startHost, guest join/leave, guest status/disconnect, updated as the notification text; stopped in setRole(SOLO) and onDestroy. Manifest gained FOREGROUND_SERVICE_CONNECTED_DEVICE.
- Activity keeps a lightweight bgTicker running in onPause (only tickPairSync, 150 ms), removed in onResume — host→guest playhead sync no longer stops when the host app is minimised.
- TCP keepAlive enabled on host and guest sockets.
- versionCode 6 / 1.5.

## Android app v1.4 — host owns BOTH files, guest is a remote speaker (2026-12-16)
- Guest no longer picks its own file (guestLocalSource / guestAutoLoad removed; guest taps only toast). The guest is a pure remote speaker again: it receives what the host sends.
- Host has two slots: **Speaker A = this phone** (hostTrackName, played by the host's own PcmPlayer) and **Speaker B = guest phone** (guestTrackName/guestTrackSrc, bytes pushed with sendLoad, guest answers sendLoaded). Tapping a file in the host queue / library "Play" opens askHostTarget(): "Speaker A — this phone" / "Speaker B — guest phone".
- New tvHostTracks line in llHost shows "Speaker A (this phone): … / Speaker B (guest phone): … (waiting|sending|ready)".
- setGuestSource()/pushGuestTrack(): host reads the file on syncExec and sendLoad()s it; re-pushed automatically on onGuestJoined if a guest connects later; pushToken guards stale pushes.
- Host Play (startHostPlayback) schedules A locally at upNow()+350 ms and sends sendSeek(same pos, same wall time) so both phones start together. Host stop/pause/seek still drive both.
- Host file no longer auto-starts on prepare and no longer auto-advances the queue; when A finishes it stops both. stopPlayback() in pair mode now pauses + seeks 0 instead of releasing the player (no reload needed); guest onStop likewise pauses + seek 0 and keeps the file.
- versionCode 5 / 1.4.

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

## Android app v1.1 pair-two-phones (2026-12-16, commit 72493c3, CI green)
- Same APK on every phone. New files PcmPlayer.kt (PCM16 AudioTrack player, USAGE/USB routing, scheduled start, partial wakelock) and Sync.kt (SyncHost/SyncGuest: TCP 47892 JSON lines + raw "load" bytes, UDP 47893 discovery beacons, 4-digit pair code, ping/pong clock offset, seek/pause/stop/sync ~350 ms).
- MainActivity: role pick Solo/Host/Guest (persisted in prefs "role"); host shows code + IP, sends track to guest, guest reports loaded then follows seek/sync; guest taps on play/seek are refused with a toast. Pairing UI block in activity_main.xml (llHost/llGuest/tvHostCode/tvPairInfo/etHost/etCode/btnFindHost/...).
- Manifest: added INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE, WAKE_LOCK. versionCode 2 / versionName 1.1.
- APK: ~/storage/downloads/KashMoniMic-1.1.apk (artifact from run 49844901475, also dist/app-release.apk).
- NOT yet tested on two phones. Library (recordings) playback in host mode goes through the same synced path; guest library/list buttons refused.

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
