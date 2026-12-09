#include "power.h"

#include <string.h>

#include <bsp/esp-bsp.h>
#include <driver/i2c_master.h>
#include <esp_log.h>

/*
 * The V2 board routes supply and battery through an AXP2101 PMU on the shared
 * I2C bus. Register map is the standard AXP2101 datasheet one; when the chip
 * is missing (board variant without it) every call degrades to ESP_ERR and
 * the rest of the firmware reports '?' instead of a level.
 */

#define TAG "power"

#define AXP2101_ADDRESS 0x34
#define AXP2101_CHIP_ID 0x4A

#define AXP2101_STATUS1 0x00
#define AXP2101_STATUS2 0x01
#define AXP2101_IC_TYPE 0x03
#define AXP2101_GAUGE_CTRL 0x18
#define AXP2101_ADC_CHANNEL_CTRL 0x30
#define AXP2101_VBAT_H 0x34
#define AXP2101_VBAT_L 0x35
#define AXP2101_BAT_DET_CTRL 0x68
#define AXP2101_BAT_PERCENT 0xA4

static i2c_master_dev_handle_t s_device;

static esp_err_t read_register(uint8_t reg, uint8_t *value)
{
    return i2c_master_transmit_receive(s_device, &reg, 1, value, 1, 100);
}

static esp_err_t write_register(uint8_t reg, uint8_t value)
{
    uint8_t payload[2] = {reg, value};
    return i2c_master_transmit(s_device, payload, sizeof(payload), 100);
}

static esp_err_t set_register_bit(uint8_t reg, uint8_t bit)
{
    uint8_t value = 0;
    esp_err_t error = read_register(reg, &value);
    if (error != ESP_OK) {
        return error;
    }
    if (value & (1u << bit)) {
        return ESP_OK;
    }
    return write_register(reg, value | (1u << bit));
}

static int percent_from_millivolts(int millivolts)
{
    static const struct {
        int millivolts;
        int percent;
    } curve[] = {
        {4200, 100}, {4100, 90}, {4000, 80}, {3900, 65}, {3800, 50},
        {3700, 35},  {3600, 20}, {3500, 10}, {3400, 5},  {3300, 0},
    };

    if (millivolts >= curve[0].millivolts) {
        return 100;
    }
    for (size_t i = 1; i < sizeof(curve) / sizeof(curve[0]); i++) {
        if (millivolts >= curve[i].millivolts) {
            const int high_mv = curve[i - 1].millivolts;
            const int low_mv = curve[i].millivolts;
            const int high_pct = curve[i - 1].percent;
            const int low_pct = curve[i].percent;
            return low_pct + (millivolts - low_mv) * (high_pct - low_pct) / (high_mv - low_mv);
        }
    }
    return 0;
}

esp_err_t power_init(void)
{
    i2c_master_bus_handle_t bus = bsp_i2c_get_handle();
    if (bus == NULL) {
        return ESP_ERR_INVALID_STATE;
    }

    i2c_device_config_t config = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = AXP2101_ADDRESS,
        .scl_speed_hz = 100000,
    };
    esp_err_t error = i2c_master_bus_add_device(bus, &config, &s_device);
    if (error != ESP_OK) {
        ESP_LOGE(TAG, "could not add AXP2101: %s", esp_err_to_name(error));
        s_device = NULL;
        return error;
    }

    uint8_t chip_id = 0;
    error = read_register(AXP2101_IC_TYPE, &chip_id);
    if (error != ESP_OK) {
        ESP_LOGE(TAG, "AXP2101 not responding: %s", esp_err_to_name(error));
        return error;
    }
    if (chip_id != AXP2101_CHIP_ID && chip_id != 0x47) {
        ESP_LOGW(TAG, "unexpected AXP2101 chip id 0x%02x", chip_id);
    }

    /* Enable the battery-voltage ADC, fuel gauge, and battery detection. */
    error = set_register_bit(AXP2101_ADC_CHANNEL_CTRL, 0);
    if (error == ESP_OK) {
        error = set_register_bit(AXP2101_GAUGE_CTRL, 3);
    }
    if (error == ESP_OK) {
        error = set_register_bit(AXP2101_BAT_DET_CTRL, 0);
    }
    if (error != ESP_OK) {
        ESP_LOGW(TAG, "could not enable battery measurements: %s", esp_err_to_name(error));
    }

    ESP_LOGI(TAG, "AXP2101 ready (chip id 0x%02x)", chip_id);
    return ESP_OK;
}

esp_err_t power_read(power_snapshot_t *status)
{
    if (s_device == NULL || status == NULL) {
        return ESP_ERR_INVALID_STATE;
    }

    memset(status, 0, sizeof(*status));
    status->percent = -1;

    uint8_t status1 = 0;
    uint8_t status2 = 0;
    esp_err_t error = read_register(AXP2101_STATUS1, &status1);
    if (error == ESP_OK) {
        error = read_register(AXP2101_STATUS2, &status2);
    }
    if (error != ESP_OK) {
        return error;
    }

    status->present = (status1 & 0x08) != 0;
    status->vbus = (status2 & 0x08) == 0 && (status1 & 0x20) != 0;
    status->charging = status->present && ((status2 >> 5) & 0x07) == 1;

    if (!status->present) {
        return ESP_OK;
    }

    uint8_t high = 0;
    uint8_t low = 0;
    error = read_register(AXP2101_VBAT_H, &high);
    if (error == ESP_OK) {
        error = read_register(AXP2101_VBAT_L, &low);
    }
    if (error != ESP_OK) {
        return error;
    }

    status->millivolts = (int)(((high & 0x3F) << 8) | low);
    status->valid = status->millivolts >= 2500 && status->millivolts <= 5000;

    uint8_t percent = 0;
    const bool gauge_read = read_register(AXP2101_BAT_PERCENT, &percent) == ESP_OK;
    if (gauge_read && percent <= 100 && (percent > 0 || !status->valid || status->millivolts < 3500)) {
        status->percent = percent;
    } else if (status->valid) {
        status->percent = percent_from_millivolts(status->millivolts);
    }

    return ESP_OK;
}
