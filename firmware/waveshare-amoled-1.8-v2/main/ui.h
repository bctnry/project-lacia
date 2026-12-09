#pragma once

#include "power.h"

/*
 * Device-local instrument panel. The panel can be stale or dead without
 * touching the BLE path: every setter takes the LVGL lock, so they are safe
 * to call from BLE host callbacks, and a panel failure never blocks BLE.
 */

void ui_init(void);
void ui_set_status(const char *text);
void ui_set_detail(const char *text);
void ui_set_battery(const power_snapshot_t *status);
/** The capture state line (contract v2 recorder), updated by the recorder task. */
void ui_set_capture(const char *text);
 /** The most recent received control line, for bring-up diagnosis. */
void ui_log_line(const char *line);
