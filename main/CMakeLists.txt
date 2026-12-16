idf_component_register(SRCS "main.c" "minimp3.c"
                       INCLUDE_DIRS "."
                       REQUIRES spiffs esp_driver_gpio esp_timer)

# Pack main/audio/ (wav + mp3) into the "storage" SPIFFS partition and flash it
# together with the app (idf.py flash).
spiffs_create_partition_image(storage audio FLASH_IN_PROJECT)
