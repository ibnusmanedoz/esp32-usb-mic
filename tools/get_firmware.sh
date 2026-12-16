#!/usr/bin/env bash
# Download the merged firmware image from the latest successful GitHub Actions build
# into firmware/esp32-usb-mic.bin. Needs $GITHUB_TOKEN in the environment.
set -euo pipefail
R=ibnusmanedoz/esp32-usb-mic
cd "$(dirname "$0")/.."
AUTH="Authorization: Bearer ${GITHUB_TOKEN:?GITHUB_TOKEN not set}"

run=$(curl -s -H "$AUTH" -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/$R/actions/runs?branch=main&status=success&per_page=1" \
  | python3 -c "import sys,json; r=json.load(sys.stdin)['workflow_runs']; print(r[0]['id'] if r else '')")
[ -n "$run" ] || { echo "No successful build found yet"; exit 1; }
echo "Run $run: https://github.com/$R/actions/runs/$run"

url=$(curl -s -H "$AUTH" -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/$R/actions/runs/$run/artifacts" \
  | python3 -c "import sys,json; a=json.load(sys.stdin)['artifacts']; print(a[0]['archive_download_url'] if a else '')")
[ -n "$url" ] || { echo "The build has no artifact"; exit 1; }

mkdir -p firmware
zip=firmware/esp32-usb-mic-$(date +%Y%m%d-%H%M%S).zip
curl -sL -H "$AUTH" -o "$zip" "$url"
python3 - "$zip" <<'PY'
import sys, zipfile, os
z = zipfile.ZipFile(sys.argv[1])
names = [n for n in z.namelist() if n.endswith(".bin")]
if not names:
    sys.exit("No .bin inside the artifact")
n = names[0]
open("firmware/esp32-usb-mic.bin", "wb").write(z.read(n))
os.remove(sys.argv[1])
print(f"firmware/esp32-usb-mic.bin  ({len(z.read(n))//1024} KB, from {n})")
PY
