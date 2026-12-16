#!/usr/bin/env bash
# Convert any audio file into something the firmware can play.
#
#   WAV mode (default): PCM, mono, 16-bit, 48000 Hz (or the rate given with -r).
#       ~96 kB per second - only short clips fit (see README).
#   MP3 mode (-m BITRATE): MPEG layer 3, mono, 48000 Hz - ~12x smaller, so long
#       recordings fit in flash. Played on the device by minimp3.
#
# usage: tools/prep_audio.sh [-r RATE] [-o OUTDIR] input [input...]
#        tools/prep_audio.sh -m BITRATE [-o OUTDIR] input [input...]
#   e.g. tools/prep_audio.sh -m 40k conversation.mp3   -> main/audio/conversation.mp3 (4.9 MB for 16 min)
# Needs ffmpeg (Termux: pkg install ffmpeg). libmp3lame is required for -m.
set -e
RATE=48000
MP3=0
BITRATE=40k
OUTDIR="$(cd "$(dirname "$0")/.." && pwd)/main/audio"
usage() { echo "usage: $0 [-r rate] [-m bitrate] [-o outdir] input..." >&2; exit 2; }
while getopts "r:o:m:" opt; do
  case $opt in
    r) RATE="$OPTARG" ;;
    m) MP3=1; BITRATE="$OPTARG" ;;
    o) OUTDIR="$OPTARG" ;;
    *) usage ;;
  esac
done
shift $((OPTIND - 1))
[ $# -ge 1 ] || usage
command -v ffmpeg >/dev/null || { echo "ffmpeg not found (pkg install ffmpeg)" >&2; exit 1; }
mkdir -p "$OUTDIR"
for f in "$@"; do
  base="$(basename "$f")"
  if [ "$MP3" = 1 ]; then
    out="$OUTDIR/${base%.*}.mp3"
    ffmpeg -y -loglevel error -i "$f" -ac 1 -ar 48000 -c:a libmp3lame -b:a "$BITRATE" -map_metadata -1 "$out"
    echo "wrote $out ($(du -k "$out" | cut -f1) KB, 48 kHz mono MP3 $BITRATE)"
  else
    out="$OUTDIR/${base%.*}.wav"
    ffmpeg -y -loglevel error -i "$f" -ac 1 -ar "$RATE" -sample_fmt s16 -c:a pcm_s16le "$out"
    echo "wrote $out ($(du -k "$out" | cut -f1) KB, ${RATE} Hz mono 16-bit)"
  fi
done
echo "Now commit + push (cloud build) or: idf.py build flash"
