#include <stdbool.h>

#include <bsp/esp-bsp.h>
#include <esp_io_expander.h>
#include <esp_log.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <nvs_flash.h>

#include "alert.h"
#include "power.h"
#include "recorder.h"
#include "session_library.h"
#include "sidecar_ble.h"
#include "ui.h"
#include "version.h"

static const char *TAG = "lacia_sidecar";

static void init_nvs(void)
{
    esp_err_t error = nvs_flash_init();
    if (error == ESP_ERR_NVS_NO_FREE_PAGES || error == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        error = nvs_flash_init();
    }
    ESP_ERROR_CHECK(error);
}

/* Power is re-polled past the point where the gauge's own percent register
 * changes noticeably; a change is what triggers a UI refresh and a STATE
 * report to the paired app, so both stay quiet while nothing changes. */
static void power_poll_task(void *argument)
{
    (void)argument;
    power_snapshot_t last = {0};
    last.percent = -1;
    bool have_last = false;

    for (;;) {
        power_snapshot_t snapshot;
        const esp_err_t error = power_read(&snapshot);
        ui_set_battery(error == ESP_OK ? &snapshot : NULL);
        const bool changed = !have_last || error != ESP_OK ||
                             snapshot.present != last.present ||
                             snapshot.charging != last.charging ||
                             snapshot.percent != last.percent;
        if (changed) {
            ESP_LOGI(TAG, "power present=%d charging=%d percent=%d mV=%d vbus=%d err=%s",
                     snapshot.present, snapshot.charging, snapshot.percent,
                     snapshot.millivolts, snapshot.vbus, esp_err_to_name(error));
            last = snapshot;
            have_last = error == ESP_OK;
            sidecar_ble_report_state();
        }
        vTaskDelay(pdMS_TO_TICKS(5000));
    }
}

/*
 * V2 boards put the panel power/reset behind the TCA9554 expander, and the
 * stock BSP never drives it. Without this pulse the panel can stay dark after
 * a software reset or flash even while every LCD call reports success.
 * (Same quirk, same fix, as the paseo firmware on this board.)
 */
static void panel_reset_release(void)
{
    esp_io_expander_handle_t expander = bsp_io_expander_init();
    if (expander == NULL) {
        ESP_LOGW(TAG, "TCA9554 unavailable; panel reset cannot be pulsed");
        return;
    }
    const uint32_t outputs = IO_EXPANDER_PIN_NUM_0 | IO_EXPANDER_PIN_NUM_1 |
                             IO_EXPANDER_PIN_NUM_2 | IO_EXPANDER_PIN_NUM_7;
    const uint32_t reset_pins = IO_EXPANDER_PIN_NUM_0 | IO_EXPANDER_PIN_NUM_1 |
                                IO_EXPANDER_PIN_NUM_2;
    ESP_ERROR_CHECK_WITHOUT_ABORT(
        esp_io_expander_set_dir(expander, outputs, IO_EXPANDER_OUTPUT));
    ESP_ERROR_CHECK_WITHOUT_ABORT(
        esp_io_expander_set_dir(expander, IO_EXPANDER_PIN_NUM_4, IO_EXPANDER_INPUT));
    ESP_ERROR_CHECK_WITHOUT_ABORT(esp_io_expander_set_level(expander, outputs, 1));
    vTaskDelay(pdMS_TO_TICKS(100));
    ESP_ERROR_CHECK_WITHOUT_ABORT(esp_io_expander_set_level(expander, reset_pins, 0));
    vTaskDelay(pdMS_TO_TICKS(300));
    ESP_ERROR_CHECK_WITHOUT_ABORT(esp_io_expander_set_level(expander, reset_pins, 1));
    vTaskDelay(pdMS_TO_TICKS(100));
    ESP_LOGI(TAG, "pulsed panel reset through TCA9554");
}

void app_main(void)
{
    ESP_LOGI(TAG, "Lacia Sidecar %s starting", SIDECAR_FW_VERSION);

    init_nvs();

    panel_reset_release();

    lv_display_t *display = bsp_display_start();
    if (display == NULL) {
        ESP_LOGE(TAG, "display initialization failed");
        return;
    }
    ESP_ERROR_CHECK(bsp_display_brightness_set(30));

    ui_init();

    if (power_init() == ESP_OK) {
        xTaskCreate(power_poll_task, "power", 4096, NULL, 2, NULL);
    } else {
        ui_set_battery(NULL);
    }

    /* Recorder before BLE: the phone's first LIST should see a working store,
     * and the recorder's state listener lives in the BLE layer. */
    if (sessions_init() != ESP_OK) {
        ESP_LOGW(TAG, "recording disabled: no usable SD card");
    }
    recorder_init();
    alert_init();
    /* Both codec handles are open now; say the gain last, after the speaker's
     * open() had its chance to touch the shared ES8311 registers. */
    recorder_apply_gain();

    /* Last: BLE startup is allowed to be slow, the panel is already showing. */
    sidecar_ble_start();

    while (true) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
}
