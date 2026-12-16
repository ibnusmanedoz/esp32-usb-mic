idf_component_register(SRCS "main.c"
                       INCLUDE_DIRS "."
                       REQUIRES spiffs esp_driver_gpio)

# Pack main/audio/*.wav into the "storage" SPIFFS partition and flash it
# together with the app (idf.py flash).
spiffs_create_partition_image(storage audio FLASH_IN_PROJECT)
