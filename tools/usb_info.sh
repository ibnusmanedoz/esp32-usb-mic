#!/usr/bin/env bash
# Show what the phone sees on the board's USB port (read-only).
# usage: bash tools/usb_info.sh
set -euo pipefail
cd "$(dirname "$0")/.."
DEV="$(termux-usb -l | grep -o '/dev/bus/usb/[0-9]*/[0-9]*' | head -n 1)"
[ -n "$DEV" ] || { echo "no USB device found (termux-usb -l is empty)"; exit 1; }
echo "device: $DEV  (tap OK on the permission dialog)"
termux-usb -r -E -e "python3 tools/usb_info.py" "$DEV"
