#!/usr/bin/env bash
# Dump the ESP32-S3 boot log over USB-Serial-JTAG (read-only).
# usage: bash tools/serial_log.sh [seconds]
set -euo pipefail
cd "$(dirname "$0")/.."
DEV="$(termux-usb -l | grep -o '/dev/bus/usb/[0-9]*/[0-9]*' | head -n 1)"
[ -n "$DEV" ] || { echo "no USB device found"; exit 1; }
echo "device: $DEV  (tap OK on the permission dialog)"
termux-usb -r -E -e "python3 tools/serial_log.py ${1:-6}" "$DEV"
