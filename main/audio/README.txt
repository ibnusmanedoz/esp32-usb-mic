Audio tracks played by the "ESP32-S3 Mic" (alphabetical order, first one starts on boot, each loops).

WAV: mono, 16-bit, 48000 Hz (or CONFIG_UAC_SAMPLE_RATE), 96 kB/s - short clips only.
MP3: mono, 48000 Hz, ~40 kbps, 5 kB/s - long recordings; decoded on device by minimp3.

Convert with:
  tools/prep_audio.sh yourfile.mp3          -> WAV
  tools/prep_audio.sh -m 40k yourfile.mp3   -> MP3
Files here are packed into the "storage" SPIFFS partition at build time (idf.py flash).
