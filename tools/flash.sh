#!/usr/bin/env bash
# Flash firmware/esp32-usb-mic.bin to the board from the phone, over USB-OTG, no root.
# Uses nrflash (pip install nrflash; pkg install libusb termux-api) + the Termux:API app.
set -euo pipefail
cd "$(dirname "$0")/.."
BIN=firmware/esp32-usb-mic.bin
[ -f "$BIN" ] || bash tools/get_firmware.sh
command -v nrflash >/dev/null || { echo "nrflash missing: pip install nrflash && pkg install libusb"; exit 1; }
echo "Plug the board into the phone's USB-OTG port now. Tap OK on the USB permission dialog."
nrflash write --chip esp32s3 --offset 0x0 "$BIN" --verify
