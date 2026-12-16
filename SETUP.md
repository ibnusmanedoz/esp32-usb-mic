# Fresh start: new board / new phone

The board is a standard USB Audio Class device (mic + speaker, 48 kHz/16-bit mono).
It has no pairing, no app state and nothing tied to a particular phone. The firmware
lives on the board; the APK lives on the phone. The two only meet over the USB cable.

## A new phone (same board, already flashed)

1. Install the app: copy `KashMoniMic-1.0.apk` to the phone (Files, or download the
   `KashMoniMic-apk` artifact from the latest green `build-android` run on GitHub) and tap it.
   Allow "install unknown apps" for the file manager when asked.
2. Open **KashMoni Mic**, allow the microphone and notification permissions.
3. Plug the board into the OTG port. Android shows the headphone icon if its status-bar
   icons allow it; the app's status line reads the board's VID:PID (`303A:8000`).
4. Pick a file on the phone -> it plays to the board's speaker endpoint -> the board
   loops it into its mic -> press Record to save the USB mic to a WAV in the app library.

No flashing is needed on a phone the board has already been set up on.
To update the app later, sign with the same keystore (`android/signing.jks`); Android
refuses to update an app signed with a different key.

## A new board

Any **ESP32-S3** board with the native USB port exposed (labelled USB / OTG, not the
UART/COM one) and **16 MB flash** works with the prebuilt image. (An 8 MB board needs
`CONFIG_ESPTOOLPY_FLASHSIZE_16MB` removed in `sdkconfig.defaults` and a smaller
`storage` partition in `partitions.csv` first.)

Getting the tools on a phone (Termux, once):

```bash
pkg install libusb termux-api python git
pip install nrflash
# put GITHUB_TOKEN=... in ~/.kashmoni/secrets.env (repo read access is enough)
```

Flash steps:

```bash
git clone https://github.com/ibnusmanedoz/esp32-usb-mic
cd esp32-usb-mic
bash tools/get_firmware.sh       # -> firmware/esp32-usb-mic.bin (~14.6 MB merged image)
bash tools/flash.sh              # tap Allow on the USB permission dialog
# unplug the board, plug it back in (without holding BOOT)
bash tools/usb_info.sh           # should show 303A:8000, "audio" interfaces
```

The merged image is bootloader + partition table + app + SPIFFS audio at offset 0x0, so a
single write of `firmware/esp32-usb-mic.bin` to `0x0` is the whole install. From a PC:

```bash
esptool.py --chip esp32s3 write_flash 0x0 firmware/esp32-usb-mic.bin
```

## Change the audio content

Audio lives in `main/audio/` inside the firmware. Add/replace files, push, wait for the
green `build-firmware` run, then `get_firmware.sh` + `flash.sh` again. Details in README.md.

## Telling boards apart

Board identity is the USB serial string, derived from each chip's factory MAC
(e.g. `A0B1C2D3E4F0`), so every board flashed with this firmware is unique and the
phone/USB list shows them separately. It is fixed per chip: reflashing keeps it.

## Where things are

- `firmware/esp32-usb-mic.bin` — merged image (downloaded, not in git).
- `android/app-release.apk` — built APK (not in git; taken from the Actions artifact).
- `android/signing.jks` + `android/signing.properties` — signing key/passwords (in the repo
  because the token cannot write repo secrets; fine while the repo is private).
