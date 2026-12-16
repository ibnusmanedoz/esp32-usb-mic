#!/usr/bin/env bash
# Convert any audio file into a WAV the firmware can play:
#   PCM, mono, 16-bit, 48000 Hz (or the rate given with -r).
#
# usage: tools/prep_audio.sh [-r RATE] [-o OUTDIR] input [input...]
# Needs ffmpeg (Termux: pkg install ffmpeg).
set -e
RATE=48000
OUTDIR="$(cd "$(dirname "$0")/.." && pwd)/main/audio"
while getopts "r:o:" opt; do
  case $opt in
    r) RATE="$OPTARG" ;;
    o) OUTDIR="$OPTARG" ;;
    *) echo "usage: $0 [-r rate] [-o outdir] input..." >&2; exit 2 ;;
  esac
done
shift $((OPTIND - 1))
[ $# -ge 1 ] || { echo "usage: $0 [-r rate] [-o outdir] input..." >&2; exit 2; }
command -v ffmpeg >/dev/null || { echo "ffmpeg not found (pkg install ffmpeg)" >&2; exit 1; }
mkdir -p "$OUTDIR"
for f in "$@"; do
  base="$(basename "$f")"
  out="$OUTDIR/${base%.*}.wav"
  ffmpeg -y -loglevel error -i "$f" -ac 1 -ar "$RATE" -sample_fmt s16 -c:a pcm_s16le "$out"
  echo "wrote $out ($(du -k "$out" | cut -f1) KB, ${RATE} Hz mono 16-bit)"
done
echo "Now rebuild and flash: idf.py build flash"
