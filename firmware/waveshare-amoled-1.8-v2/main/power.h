#pragma once

#include <stdbool.h>
#include <esp_err.h>

typedef struct {
    bool present;
    bool charging;
    bool vbus;
    bool valid;
    /** Fuel-gauge percent, or -1 when the gauge gives nothing usable. */
    int percent;
    int millivolts;
} power_snapshot_t;

esp_err_t power_init(void);
esp_err_t power_read(power_snapshot_t *status);
