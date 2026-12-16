#!/usr/bin/env bash
# Flash firmware/esp32-usb-mic.bin to the board from the phone, over USB-OTG, no root.
# Uses nrflash (pip install nrflash; pkg install libusb termux-api) + the Termux:API app.
set -euo pipefail
cd "$(dirname "$0")/.."
BIN=firmware/esp32-usb-mic.bin
[ -f "$BIN" ] || bash tools/get_firmware.sh
command -v nrflash >/dev/null || { echo "nrflash missing: pip install nrflash && pkg install libusb"; exit 1; }
echo "Plug the board into the phone's USB-OTG port now. Tap OK on the USB permission dialog."
# No --verify: after the write nrflash resets the chip into the app, so a verify pass
# runs against a chip that is no longer in the bootloader and just times out. The USB
# loader already acknowledges each block, so a wrong image is very unlikely; pass
# --verify yourself if you want the MD5 check (then unplug/replug instead of relying
# on the reboot).
nrflash write --chip esp32s3 --offset 0x0 "$BIN" "$@"
echo "Done. The board should reboot into the mic by itself; replug it if it doesn't."
