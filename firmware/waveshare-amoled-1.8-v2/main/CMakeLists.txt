idf_component_register(
    SRCS "main.c" "sidecar_ble.c" "power.c" "ui.c" "recorder.c" "session_library.c" "alert.c"
    INCLUDE_DIRS "."
    REQUIRES esp32_s3_touch_amoled_1_8 bt nvs_flash fatfs
)
