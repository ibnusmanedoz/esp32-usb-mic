#!/usr/bin/env bash
# Download the merged firmware image from the latest successful GitHub Actions build
# into firmware/esp32-usb-mic.bin. Needs $GITHUB_TOKEN in the environment.
set -euo pipefail
R=ibnusmanedoz/esp32-usb-mic
cd "$(dirname "$0")/.."
AUTH="Authorization: Bearer ${GITHUB_TOKEN:?GITHUB_TOKEN not set}"

# Only the firmware workflow: the android workflow also succeeds and has an APK artifact.
run=$(curl -s -H "$AUTH" -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/$R/actions/runs?branch=main&status=success&per_page=20" \
  | python3 -c "import sys,json; r=[x for x in json.load(sys.stdin)['workflow_runs'] if x['name']=='build-firmware']; print(r[0]['id'] if r else '')")
[ -n "$run" ] || { echo "No successful build found yet"; exit 1; }
echo "Run $run: https://github.com/$R/actions/runs/$run"

url=$(curl -s -H "$AUTH" -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/$R/actions/runs/$run/artifacts" \
  | python3 -c "import sys,json; a=json.load(sys.stdin)['artifacts']; a=[x for x in a if 'esp32-usb-mic' in x['name']]; print(a[0]['archive_download_url'] if a else '')")
[ -n "$url" ] || { echo "The build has no artifact"; exit 1; }

mkdir -p firmware
zip=firmware/esp32-usb-mic-$(date +%Y%m%d-%H%M%S).zip
curl -sL -H "$AUTH" -o "$zip" "$url"
python3 - "$zip" <<'PY'
import sys, zipfile, os, struct
z = zipfile.ZipFile(sys.argv[1])
names = [n for n in z.namelist() if n.endswith(".bin")]
if not names:
    sys.exit("No .bin inside the artifact")
# prefer the merged image if the artifact ever contains more than one file
n = next((x for x in names if "merged" in x), names[0])
b = z.read(n)
# sanity check the layout: bootloader@0x0, app@0x10000 (not a bootloader copy!)
if len(b) < 0x10020 or b[0] != 0xE9 or b[0x10000] != 0xE9 or b[0:0x40] == b[0x10000:0x10040]:
    sys.exit(f"Bad merged image layout in {n}: no distinct app image at 0x10000")
entry = struct.unpack("<I", b[0x10004:0x10008])[0]
if not 0x40300000 <= entry < 0x40400000:
    sys.exit(f"Bad app entry point 0x{entry:08x}")
open("firmware/esp32-usb-mic.bin", "wb").write(b)
os.remove(sys.argv[1])
print(f"firmware/esp32-usb-mic.bin  ({len(b)//1024} KB, from {n}, app entry 0x{entry:08x})")
PY
