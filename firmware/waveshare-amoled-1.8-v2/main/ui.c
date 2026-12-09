#include "ui.h"

#include <stdio.h>
#include <string.h>

#include <bsp/esp-bsp.h>
#include <esp_log.h>
#include <lvgl.h>

#include "sidecar_ble.h"
#include "version.h"

/*
 * Four always-visible readouts (identity, link status, power, last received
 * line) on a static background. No buttons, no themes: this screen exists so
 * the device can be debugged with the phone app nowhere in sight, in the
 * spirit of wireless_hid's status panel — draw is cheap, correctness of the
 * BLE path is not allowed to depend on it.
 */

#define TAG "ui"

#define COL_BG 0x000000
#define COL_PANEL 0x14181e
#define COL_TEXT 0xe8eaed
#define COL_MUTED 0x8b929c
#define COL_ACCENT 0xf2c46d

static lv_obj_t *s_title_label;
static lv_obj_t *s_fw_label;
static lv_obj_t *s_status_label;
static lv_obj_t *s_detail_label;
static lv_obj_t *s_battery_label;
static lv_obj_t *s_capture_label;
static lv_obj_t *s_log_label;

static void set_label(lv_obj_t *label, const char *text, lv_color_t color, const lv_font_t *font)
{
    lv_label_set_text(label, text ? text : "");
    lv_obj_set_style_text_color(label, color, 0);
    if (font != NULL) {
        lv_obj_set_style_text_font(label, font, 0);
    }
}

static void on_unpair_long_pressed(lv_event_t *event)
{
    (void)event;
    ESP_LOGW(TAG, "unpair button held");
    sidecar_ble_unpair_all();
}

void ui_init(void)
{
    lv_obj_t *screen = lv_screen_active();
    lv_obj_set_style_bg_color(screen, lv_color_hex(COL_BG), 0);

    s_title_label = lv_label_create(screen);
    lv_obj_set_pos(s_title_label, 16, 12);
    set_label(s_title_label, "LACIA SIDECAR", lv_color_hex(COL_ACCENT), &lv_font_montserrat_18);

    s_fw_label = lv_label_create(screen);
    lv_obj_set_pos(s_fw_label, 16, 38);
    set_label(s_fw_label, "fw " SIDECAR_FW_VERSION, lv_color_hex(COL_MUTED), &lv_font_montserrat_14);

    s_status_label = lv_label_create(screen);
    lv_obj_set_pos(s_status_label, 16, 70);
    set_label(s_status_label, "starting...", lv_color_hex(COL_TEXT), &lv_font_montserrat_16);

    s_detail_label = lv_label_create(screen);
    lv_obj_set_pos(s_detail_label, 16, 96);
    set_label(s_detail_label, "", lv_color_hex(COL_MUTED), &lv_font_montserrat_14);

    s_battery_label = lv_label_create(screen);
    lv_obj_set_pos(s_battery_label, 16, 118);
    set_label(s_battery_label, "power unknown", lv_color_hex(COL_MUTED), &lv_font_montserrat_14);

    s_capture_label = lv_label_create(screen);
    lv_obj_set_pos(s_capture_label, 16, 140);
    set_label(s_capture_label, "rec: starting", lv_color_hex(COL_MUTED), &lv_font_montserrat_14);

    s_log_label = lv_label_create(screen);
    lv_obj_set_pos(s_log_label, 16, 174);
    lv_obj_set_width(s_log_label, 340);
    lv_label_set_long_mode(s_log_label, LV_LABEL_LONG_WRAP);
    set_label(s_log_label, "", lv_color_hex(COL_MUTED), &lv_font_montserrat_14);

    /* Hold to forget every bond: re-pairing with a different phone happens on
     * the board itself, since the old phone may not be at hand. */
    lv_obj_t *unpair = lv_button_create(screen);
    lv_obj_set_pos(unpair, 16, 380);
    lv_obj_set_size(unpair, 336, 44);
    lv_obj_set_style_bg_color(unpair, lv_color_hex(COL_PANEL), 0);
    lv_obj_set_style_radius(unpair, 6, 0);
    lv_obj_add_event_cb(unpair, on_unpair_long_pressed, LV_EVENT_LONG_PRESSED, NULL);
    lv_obj_t *unpair_label = lv_label_create(unpair);
    set_label(unpair_label, "Hold to unpair (forget bonds)", lv_color_hex(COL_TEXT), &lv_font_montserrat_14);
    lv_obj_center(unpair_label);
}

void ui_set_status(const char *text)
{
    if (!bsp_display_lock(1000)) {
        ESP_LOGW(TAG, "display busy; dropped status update");
        return;
    }
    if (s_status_label != NULL) {
        lv_label_set_text(s_status_label, text ? text : "");
    }
    bsp_display_unlock();
}

void ui_set_detail(const char *text)
{
    if (!bsp_display_lock(1000)) {
        ESP_LOGW(TAG, "display busy; dropped detail update");
        return;
    }
    if (s_detail_label != NULL) {
        lv_label_set_text(s_detail_label, text ? text : "");
    }
    bsp_display_unlock();
}

void ui_set_capture(const char *text)
{
    if (!bsp_display_lock(1000)) {
        return; /* the capture line refreshes every second; dropping one is fine */
    }
    if (s_capture_label != NULL) {
        lv_label_set_text(s_capture_label, text ? text : "");
        lv_obj_set_style_text_color(s_capture_label,
                                    lv_color_hex(COL_MUTED), 0);
    }
    bsp_display_unlock();
}

void ui_log_line(const char *line)
{
    if (!bsp_display_lock(1000)) {
        ESP_LOGW(TAG, "display busy; dropped log update");
        return;
    }
    if (s_log_label != NULL) {
        char text[64];
        snprintf(text, sizeof(text), "rx: %s", line ? line : "");
        lv_label_set_text(s_log_label, text);
    }
    bsp_display_unlock();
}

void ui_set_battery(const power_snapshot_t *status)
{
    if (!bsp_display_lock(1000)) {
        ESP_LOGW(TAG, "display busy; dropped battery update");
        return;
    }
    if (s_battery_label != NULL) {
        char text[48];
        if (status == NULL) {
            snprintf(text, sizeof(text), "power gauge unavailable");
        } else if (!status->present) {
            snprintf(text, sizeof(text), "no battery (USB only)%s",
                     status->vbus ? " [USB]" : "");
        } else if (status->percent >= 0) {
            snprintf(text, sizeof(text), "battery %d%%%s", status->percent,
                     status->charging ? " charging" : "");
        } else {
            snprintf(text, sizeof(text), "battery %d mV", status->millivolts);
        }
        lv_label_set_text(s_battery_label, text);
    }
    bsp_display_unlock();
}
