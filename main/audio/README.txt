Drop PCM WAV files here: mono, 16-bit, 48000 Hz (or your CONFIG_UAC_SAMPLE_RATE).
Convert with: tools/prep_audio.sh yourfile.mp3
They are packed into the "storage" SPIFFS partition and flashed with: idf.py flash
