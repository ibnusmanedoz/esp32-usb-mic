#!/usr/bin/env bash
# Pre-flight check: does main/audio/ fit in the "storage" SPIFFS partition?
# Runs the same spiffsgen packing as the firmware build (tools/local/spiffsgen.py,
# copied from ESP-IDF v5.4 components/spiffs, Apache-2.0), so you find out here
# instead of after a 5-minute cloud build.
set -euo pipefail
cd "$(dirname "$0")/.."
SIZE=$(awk -F, '/^storage/{gsub(/ /,"",$5); print $5}' partitions.csv)
PART=$((SIZE))
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
USED=$(du -sb main/audio | cut -f1)
if python3 tools/local/spiffsgen.py "$SIZE" main/audio "$TMP/img.bin" 2>"$TMP/err"; then
  echo "OK - $(du -sh main/audio | cut -f1) of audio ($USED bytes) packed into $(ls -l "$TMP/img.bin" | awk '{print $5}') bytes (partition $PART B)"
else
  echo "TOO BIG - $(du -sh main/audio | cut -f1) of audio does not fit the $PART byte storage partition"
  echo "  8 MB layout: ~5.6 MB usable. Lower the mp3 bitrate (-m 32k) or remove a file."
  exit 1
fi
