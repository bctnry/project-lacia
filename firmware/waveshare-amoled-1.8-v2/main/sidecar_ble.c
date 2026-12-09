#include "sidecar_ble.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>

#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/task.h>

#include <esp_err.h>
#include <esp_log.h>
#include <esp_timer.h>

#include <host/ble_gap.h>
#include <host/ble_hs.h>
#include <host/ble_sm.h>
#include <host/ble_store.h>
#include <host/util/util.h>
#include <nimble/nimble_port.h>
#include <nimble/nimble_port_freertos.h>
#include <services/gap/ble_svc_gap.h>
#include <services/gatt/ble_svc_gatt.h>
#include <store/config/ble_store_config.h>

#include "alert.h"
#include "power.h"
#include "recorder.h"
#include "session_library.h"
#include "ui.h"
#include "version.h"

/*
 * The wire contract lives in ../../contract/peripheral-ble/v1/spec.md and is
 * shared with the Android app. Change both sides together.
 */

#define TAG "lacia_sidecar"
#define DEVICE_NAME "Lacia Sidecar"
#define CONTROL_PREFIX "@@LACIA:"
#define LINE_CAPACITY 256
#define NOTIFY_LINE_CAPACITY 244
#define NOTIFY_QUEUE_DEPTH 4
#define HEARTBEAT_SECONDS 30
/* v1 lines must fit one MTU-247 notify; STATE uses well under half of it. */
#define STATE_LINE_CAPACITY 128

/* What this device can be asked to do (contract v3). The app must never infer
 * this from the kind string; adding a speaker-only sibling means editing this
 * line and nothing else on the phone. */
#define SIDECAR_CAPABILITIES "audio.playback,audio.capture"

/* Reserved TRANSFER frame id for the calibration clip (contract v3); session
 * ids start at 1 and never reach this. */
#define CAL_TRANSFER_ID 0xFFFFFFFFu

/*
 * Service and characteristic UUIDs, minted for Lacia (contract v1). NimBLE's
 * BLE_UUID128_INIT takes the 16 bytes in little-endian order, i.e. the
 * canonical string form reversed.
 *
 *   service  9E450001-EA8F-4821-B79A-D0D6FCAC2BB0
 *   control  9E450002-EA8F-4821-B79A-D0D6FCAC2BB0
 *   state    9E450003-EA8F-4821-B79A-D0D6FCAC2BB0
 *   transfer 9E450004-EA8F-4821-B79A-D0D6FCAC2BB0  (contract v2: session chunks)
 */
static const ble_uuid128_t s_service_uuid =
    BLE_UUID128_INIT(0xb0, 0x2b, 0xac, 0xfc, 0xd6, 0xd0, 0x9a, 0xb7,
                     0x21, 0x48, 0x8f, 0xea, 0x01, 0x00, 0x45, 0x9e);
static const ble_uuid128_t s_control_uuid =
    BLE_UUID128_INIT(0xb0, 0x2b, 0xac, 0xfc, 0xd6, 0xd0, 0x9a, 0xb7,
                     0x21, 0x48, 0x8f, 0xea, 0x02, 0x00, 0x45, 0x9e);
static const ble_uuid128_t s_state_uuid =
    BLE_UUID128_INIT(0xb0, 0x2b, 0xac, 0xfc, 0xd6, 0xd0, 0x9a, 0xb7,
                     0x21, 0x48, 0x8f, 0xea, 0x03, 0x00, 0x45, 0x9e);
static const ble_uuid128_t s_transfer_uuid =
    BLE_UUID128_INIT(0xb0, 0x2b, 0xac, 0xfc, 0xd6, 0xd0, 0x9a, 0xb7,
                     0x21, 0x48, 0x8f, 0xea, 0x04, 0x00, 0x45, 0x9e);

/* Standard 16-bit IDs: Device Information Service and Battery Service. */
static const ble_uuid16_t s_dis_uuid = BLE_UUID16_INIT(0x180a);
static const ble_uuid16_t s_dis_manufacturer_uuid = BLE_UUID16_INIT(0x2a29);
static const ble_uuid16_t s_dis_model_uuid = BLE_UUID16_INIT(0x2a24);
static const ble_uuid16_t s_dis_firmware_uuid = BLE_UUID16_INIT(0x2a26);
static const ble_uuid16_t s_bas_uuid = BLE_UUID16_INIT(0x180f);
static const ble_uuid16_t s_bas_level_uuid = BLE_UUID16_INIT(0x2a19);

static char s_line[LINE_CAPACITY];
static size_t s_line_len;
static char s_peer[32];
static uint16_t s_connection_handle = BLE_HS_CONN_HANDLE_NONE;
static uint16_t s_state_value_handle;
static uint16_t s_transfer_value_handle;
static uint16_t s_battery_value_handle;
static QueueHandle_t s_notify_queue;
static bool s_state_subscribed;
static volatile bool s_transfer_busy;
/* Android caches the GATT table per bond; a firmware update that adds
 * characteristics (contract v2's TRANSFER did) leaves the phone writing to
 * stale handles. One Service Changed indication per connection makes the
 * phone rediscover. */
static bool s_cache_indicated;
/* Bumped on every connection-affecting change so callers can notice a reset
 * without comparing handles (same fence idea BleKeyboardMouse uses). */
static uint32_t s_generation;

/* Declared by NimBLE's config store; its public header omits the prototype. */
void ble_store_config_init(void);

static void format_addr(const uint8_t address[6], char *out, size_t out_size)
{
    snprintf(out, out_size, "%02X:%02X:%02X:%02X:%02X:%02X",
             address[5], address[4], address[3], address[2], address[1], address[0]);
}

static void reset_line(void)
{
    s_line_len = 0;
    s_line[0] = '\0';
}

static bool notify_now(const char *line)
{
    if (s_connection_handle == BLE_HS_CONN_HANDLE_NONE || s_state_value_handle == 0) {
        return false;
    }
    struct os_mbuf *om = ble_hs_mbuf_from_flat(line, strlen(line));
    if (om == NULL) {
        return false;
    }
    int error = ble_gatts_notify_custom(s_connection_handle, s_state_value_handle, om);
    if (error != 0) {
        ESP_LOGW(TAG, "notification failed: %d", error);
        return false;
    }
    return true;
}

static void notify_task(void *argument)
{
    (void)argument;
    line_buf_t line;
    for (;;) {
        if (xQueueReceive(s_notify_queue, &line, portMAX_DELAY) != pdPASS) {
            continue;
        }
        notify_now((const char *)line.bytes);
    }
}

bool sidecar_ble_notify(const char *text)
{
    if (text == NULL || text[0] == '\0' || s_notify_queue == NULL) {
        return false;
    }
    /* Payload on the wire is text plus one '\n'; the queue entry also keeps a
     * NUL because notify_now measures with strlen. All three must fit. */
    const size_t length = strlen(text);
    if (length + 2 > sizeof(line_buf_t)) {
        return false;
    }
    line_buf_t entry;
    memcpy(entry.bytes, text, length);
    entry.bytes[length] = '\n';
    entry.bytes[length + 1] = '\0';
    return xQueueSend(s_notify_queue, &entry, 0) == pdPASS;
}

/* One snapshot string both the heartbeat and the direct replies reuse. */
static void build_state_line(char *out, size_t out_size)
{
    power_snapshot_t power;
    const bool have_power = power_read(&power) == ESP_OK && power.present;

    int battery = -1;
    int charging = -1;
    if (have_power) {
        if (power.percent >= 0 && power.percent <= 100) {
            battery = power.percent;
        }
        charging = power.charging ? 1 : 0;
    }

    const int64_t uptime_ticks = esp_timer_get_time();
    const long long uptime_seconds = (long long)(uptime_ticks / 1000000LL);

    if (battery < 0) {
        if (charging < 0) {
            snprintf(out, out_size, "@@LACIA:STATE:sidecar:?:?:%lld:%s:%s",
                     uptime_seconds, SIDECAR_FW_VERSION, SIDECAR_CAPABILITIES);
        } else {
            snprintf(out, out_size, "@@LACIA:STATE:sidecar:?:%d:%lld:%s:%s",
                     charging, uptime_seconds, SIDECAR_FW_VERSION, SIDECAR_CAPABILITIES);
        }
    } else {
        snprintf(out, out_size, "@@LACIA:STATE:sidecar:%d:%d:%lld:%s:%s",
                 battery, charging, uptime_seconds, SIDECAR_FW_VERSION, SIDECAR_CAPABILITIES);
    }
}

void sidecar_ble_report_state(void)
{
    char line[STATE_LINE_CAPACITY];
    build_state_line(line, sizeof(line));
    if (!sidecar_ble_notify(line)) {
        ESP_LOGD(TAG, "state report dropped (no subscriber or full queue)");
    }
}

static bool notify_wait(const char *line);

/* Contract v3: the input gain the calibration loop adjusts.
 *
 * Sent with the retrying path, not the fire-and-forget one: this reply lands
 * right after a connect, where the notify queue is full of LIST/SESSION/REC
 * lines, and a dropped gain reply would leave the app's slider stuck at a
 * value the device does not hold. */
static void sidecar_ble_report_gain(void)
{
    char line[48];
    snprintf(line, sizeof(line), "@@LACIA:GAIN:%d:%d:%d",
             recorder_gain_db(), recorder_gain_min_db(), recorder_gain_max_db());
    if (!notify_wait(line)) {
        ESP_LOGW(TAG, "GAIN reply dropped");
    }
}

static void calibration_done(uint32_t bytes)
{
    char line[48];
    snprintf(line, sizeof(line), "@@LACIA:CAL:READY:%lu", (unsigned long)bytes);
    /* Same reason as the GAIN reply: this is the one event the app is waiting
     * for, so it goes through the queue with retries. */
    if (!notify_wait(line)) {
        ESP_LOGW(TAG, "CAL:READY dropped");
    }
}

static void start_calibration(void)
{
    if (!recorder_calibration_start(calibration_done)) {
        sidecar_ble_notify("@@LACIA:ERR:busy");
        return;
    }
    if (!notify_wait("@@LACIA:CAL:RECORDING")) {
        ESP_LOGW(TAG, "CAL:RECORDING dropped");
    }
}

/* Contract v2: the capture side of the device, next to the v1 STATE summary. */
void sidecar_ble_report_rec(void)
{
    char line[96];
    snprintf(line, sizeof(line), "@@LACIA:REC:%s:%lu",
             recorder_state_name(), (unsigned long)sessions_free_kb());
    if (!sidecar_ble_notify(line)) {
        ESP_LOGD(TAG, "REC report dropped");
    }
}

/* The notify queue is shallow (4 lines) and drained by a single task; a list
 * longer than that must wait for room instead of truncating, and the phone's
 * sync must never miss SESSION_END. */
static bool notify_wait(const char *line)
{
    for (int attempt = 0; attempt < 500; attempt++) {
        if (sidecar_ble_notify(line)) {
            return true;
        }
        vTaskDelay(pdMS_TO_TICKS(10));
    }
    return false;
}

static void list_task(void *argument)
{
    (void)argument;
    const int count = sessions_count();
    for (int i = 0; i < count; i++) {
        const session_entry_t *entry = sessions_entry(i);
        char line[128];
        snprintf(line, sizeof(line), "@@LACIA:SESSION:%lu:%lld:%lu:%lu:%d",
                 (unsigned long)entry->id, (long long)entry->start_utc,
                 (unsigned long)entry->duration_ms, (unsigned long)entry->bytes,
                 entry->synced ? 1 : 0);
        if (!notify_wait(line)) {
            ESP_LOGW(TAG, "session list truncated at %d (no queue room)", i);
            break;
        }
    }
    char end[48];
    snprintf(end, sizeof(end), "@@LACIA:LIST_END:%d", count);
    if (!notify_wait(end)) {
        ESP_LOGW(TAG, "LIST_END dropped");
    }
    vTaskDelete(NULL);
}

static void start_list(void)
{
    if (xTaskCreate(list_task, "list", 4096, NULL, 3, NULL) != pdPASS) {
        ESP_LOGE(TAG, "could not start the list task");
    }
}

typedef struct {
    uint32_t id;
    uint32_t offset;
    bool calibration;
} transfer_request_t;

static void put_u32(uint8_t *out, uint32_t value)
{
    out[0] = value & 0xFF;
    out[1] = (value >> 8) & 0xFF;
    out[2] = (value >> 16) & 0xFF;
    out[3] = (value >> 24) & 0xFF;
}

/*
 * Streams one session file through TRANSFER, 224 payload bytes per notification.
 * The frame header (id, offset, length) makes the receiver independent of chunk
 * order; the retry loop absorbs NimBLE's buffer exhaustion under load.
 */
static void transfer_task(void *argument)
{
    transfer_request_t *request = (transfer_request_t *)argument;
    char path[96];
    if (request->calibration) {
        recorder_calibration_path(path, sizeof(path));
    } else {
        sessions_path(request->id, path, sizeof(path));
    }
    /* Where the clip ends, for the CAL_END byte count: the contract reports the
     * size that was streamed, not the offset the request started at. */
    uint32_t streamed_to = request->offset;
    FILE *file = fopen(path, "rb");
    if (file == NULL) {
        ESP_LOGW(TAG, "transfer: session %lu missing", (unsigned long)request->id);
    } else if (fseek(file, (long)request->offset, SEEK_SET) != 0) {
        ESP_LOGW(TAG, "transfer: seek to %lu failed", (unsigned long)request->offset);
        fclose(file);
        file = NULL;
    }

    if (file != NULL) {
        uint8_t frame[10 + 224];
        uint32_t offset = request->offset;
        for (;;) {
            const size_t n = fread(frame + 10, 1, 224, file);
            if (n == 0) {
                break;
            }
            put_u32(frame, request->id);
            put_u32(frame + 4, offset);
            frame[8] = n & 0xFF;
            frame[9] = (n >> 8) & 0xFF;

            bool sent = false;
            for (int attempt = 0; attempt < 400 && !sent; attempt++) {
                if (s_connection_handle == BLE_HS_CONN_HANDLE_NONE) {
                    break;
                }
                struct os_mbuf *om = ble_hs_mbuf_from_flat(frame, 10 + n);
                if (om == NULL) {
                    vTaskDelay(pdMS_TO_TICKS(5));
                    continue;
                }
                const int error = ble_gatts_notify_custom(s_connection_handle, s_transfer_value_handle, om);
                if (error == 0) {
                    sent = true;
                } else if (error == BLE_HS_ENOMEM) {
                    vTaskDelay(pdMS_TO_TICKS(5));
                } else {
                    ESP_LOGW(TAG, "transfer notify error %d", error);
                    break;
                }
            }
            if (!sent) {
                ESP_LOGW(TAG, "transfer of %lu aborted at offset %lu",
                         (unsigned long)request->id, (unsigned long)offset);
                break;
            }
            offset += n;
            streamed_to = offset;
            vTaskDelay(pdMS_TO_TICKS(2)); /* let the controller drain */
        }
        fclose(file);
    }

    char end[48];
    if (request->calibration) {
        snprintf(end, sizeof(end), "@@LACIA:CAL_END:%lu", (unsigned long)streamed_to);
    } else {
        snprintf(end, sizeof(end), "@@LACIA:SESSION_END:%lu", (unsigned long)request->id);
    }
    if (!notify_wait(end)) {
        ESP_LOGW(TAG, "transfer end event dropped for %lu", (unsigned long)request->id);
    }
    free(request);
    s_transfer_busy = false;
    vTaskDelete(NULL);
}

static void start_transfer(uint32_t id, uint32_t offset, bool calibration)
{
    if (s_transfer_busy) {
        sidecar_ble_notify("@@LACIA:ERR:busy");
        return;
    }
    if (!calibration && sessions_find(id) == NULL) {
        sidecar_ble_notify("@@LACIA:ERR:no_session");
        return;
    }
    transfer_request_t *request = malloc(sizeof(*request));
    if (request == NULL) {
        sidecar_ble_notify("@@LACIA:ERR:nomem");
        return;
    }
    request->id = id;
    request->offset = offset;
    request->calibration = calibration;
    s_transfer_busy = true;
    if (xTaskCreate(transfer_task, "transfer", 6144, request, 4, NULL) != pdPASS) {
        ESP_LOGE(TAG, "could not start the transfer task");
        s_transfer_busy = false;
        free(request);
    }
}

static void commit_line(void)
{
    if (s_line_len == 0) {
        return;
    }
    s_line[s_line_len] = '\0';
    ESP_LOGI(TAG, "received: %s", s_line);
    ui_log_line(s_line);

    const size_t prefix_length = strlen(CONTROL_PREFIX);
    if (strncmp(s_line, CONTROL_PREFIX, prefix_length) == 0) {
        const char *command = s_line + prefix_length;
        if (strcmp(command, "HELLO") == 0) {
            sidecar_ble_report_state();
        } else if (strcmp(command, "PING") == 0) {
            if (!sidecar_ble_notify("@@LACIA:PONG")) {
                ESP_LOGW(TAG, "could not answer PING");
            }
        } else if (strncmp(command, "TIME:", 5) == 0) {
            /* The recorder needs a real wall clock; the paired app supplies it
             * after every connect (device time does not survive reboot). */
            const unsigned long long parsed = strtoull(command + 5, NULL, 10);
            if (parsed < 1577836800ULL) {
                ESP_LOGW(TAG, "implausible clock ignored: %llu", parsed);
            } else {
                const struct timeval now = {.tv_sec = (time_t)parsed, .tv_usec = 0};
                settimeofday(&now, NULL);
                sidecar_ble_report_state();
            }
        } else if (strcmp(command, "BEEP") == 0) {
            if (!alert_beep()) {
                ESP_LOGW(TAG, "BEEP dropped (busy or no speaker)");
            }
        } else if (strcmp(command, "REC:ON") == 0) {
            recorder_set_enabled(true);
            sidecar_ble_report_rec();
        } else if (strcmp(command, "REC:OFF") == 0) {
            recorder_set_enabled(false);
            sidecar_ble_report_rec();
        } else if (strcmp(command, "LIST") == 0) {
            start_list();
        } else if (strncmp(command, "SESSION_REQ:", 12) == 0) {
            unsigned long id = 0, offset = 0;
            if (sscanf(command + 12, "%lu:%lu", &id, &offset) == 2) {
                start_transfer((uint32_t)id, (uint32_t)offset, false);
            } else {
                ESP_LOGW(TAG, "malformed SESSION_REQ: %s", command);
            }
        } else if (strcmp(command, "GAIN?") == 0) {
            sidecar_ble_report_gain();
        } else if (strncmp(command, "GAIN:", 5) == 0) {
            const int requested = atoi(command + 5);
            if (!recorder_set_gain_db(requested)) {
                sidecar_ble_notify("@@LACIA:ERR:gain");
            } else {
                sidecar_ble_report_gain();
            }
        } else if (strcmp(command, "CAL") == 0) {
            start_calibration();
        } else if (strncmp(command, "CAL_REQ:", 8) == 0) {
            const unsigned long offset = strtoul(command + 8, NULL, 10);
            char path[96];
            recorder_calibration_path(path, sizeof(path));
            FILE *probe = fopen(path, "rb");
            if (probe == NULL) {
                sidecar_ble_notify("@@LACIA:ERR:no_clip");
            } else {
                fclose(probe);
                start_transfer(CAL_TRANSFER_ID, (uint32_t)offset, true);
            }
        } else if (strncmp(command, "DELETE:", 7) == 0) {
            const uint32_t id = (uint32_t)strtoul(command + 7, NULL, 10);
            char line[48];
            if (sessions_delete(id) == ESP_OK) {
                snprintf(line, sizeof(line), "@@LACIA:DELETED:%lu", (unsigned long)id);
            } else {
                snprintf(line, sizeof(line), "@@LACIA:ERR:no_session");
            }
            sidecar_ble_notify(line);
        } else if (strncmp(command, "SYNCED:", 7) == 0) {
            const uint32_t id = (uint32_t)strtoul(command + 7, NULL, 10);
            char line[48];
            if (sessions_mark_synced(id) == ESP_OK) {
                snprintf(line, sizeof(line), "@@LACIA:SYNCED:%lu", (unsigned long)id);
            } else {
                snprintf(line, sizeof(line), "@@LACIA:ERR:no_session");
            }
            sidecar_ble_notify(line);
        } else if (strcmp(command, "UNPAIR") == 0) {
            ESP_LOGW(TAG, "UNPAIR requested over the link; dropping all bonds");
            sidecar_ble_unpair_all();
        } else {
            ESP_LOGW(TAG, "unknown control line: %s", command);
        }
    } else {
        ESP_LOGW(TAG, "dropped line without the control prefix");
    }
    reset_line();
}

static void receive_bytes(const uint8_t *data, size_t length)
{
    for (size_t index = 0; index < length; index++) {
        uint8_t byte = data[index];
        if (byte == '\r') {
            continue;
        }
        if (byte == '\n') {
            commit_line();
            continue;
        }
        if (s_line_len >= sizeof(s_line) - 1) {
            commit_line();
        }
        s_line[s_line_len++] = (char)byte;
    }
}

static int control_access(uint16_t connection_handle, uint16_t attribute_handle,
                          struct ble_gatt_access_ctxt *context, void *argument)
{
    (void)connection_handle;
    (void)attribute_handle;
    (void)argument;

    if (context->op != BLE_GATT_ACCESS_OP_WRITE_CHR) {
        return BLE_ATT_ERR_UNLIKELY;
    }

    uint16_t length = OS_MBUF_PKTLEN(context->om);
    uint8_t chunk[256];
    if (length > sizeof(chunk)) {
        length = sizeof(chunk);
    }
    if (os_mbuf_copydata(context->om, 0, length, chunk) != 0) {
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }

    receive_bytes(chunk, length);
    return 0;
}

/*
 * NimBLE's GATT registration rejects a characteristic with a NULL access
 * callback even when the characteristic is notify-only.
 */
static int state_access(uint16_t connection_handle, uint16_t attribute_handle,
                        struct ble_gatt_access_ctxt *context, void *argument)
{
    (void)connection_handle;
    (void)attribute_handle;
    (void)context;
    (void)argument;
    return BLE_ATT_ERR_UNLIKELY;
}

static int read_string_access(uint16_t connection_handle, uint16_t attribute_handle,
                              struct ble_gatt_access_ctxt *context, void *argument)
{
    (void)connection_handle;
    (void)attribute_handle;
    if (context->op != BLE_GATT_ACCESS_OP_READ_CHR) {
        return BLE_ATT_ERR_UNLIKELY;
    }
    const char *text = (const char *)argument;
    return os_mbuf_append(context->om, text, strlen(text));
}

static int battery_access(uint16_t connection_handle, uint16_t attribute_handle,
                          struct ble_gatt_access_ctxt *context, void *argument)
{
    (void)connection_handle;
    (void)attribute_handle;
    (void)argument;
    if (context->op != BLE_GATT_ACCESS_OP_READ_CHR) {
        return BLE_ATT_ERR_UNLIKELY;
    }
    power_snapshot_t power;
    const bool have_power = power_read(&power) == ESP_OK && power.present &&
                            power.percent >= 0 && power.percent <= 100;
    const uint8_t level = have_power ? (uint8_t)power.percent : 0;
    uint8_t payload = level;
    return os_mbuf_append(context->om, &payload, sizeof(payload));
}

static const struct ble_gatt_svc_def s_gatt_services[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_service_uuid.u,
        .characteristics = (struct ble_gatt_chr_def[]){
            {
                .uuid = &s_control_uuid.u,
                .access_cb = control_access,
                .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP,
            },
            {
                .uuid = &s_state_uuid.u,
                .access_cb = state_access,
                .flags = BLE_GATT_CHR_F_NOTIFY,
                .val_handle = &s_state_value_handle,
            },
            {
                /* Contract v2: binary session chunks for the phone's sync. */
                .uuid = &s_transfer_uuid.u,
                .access_cb = state_access,
                .flags = BLE_GATT_CHR_F_NOTIFY,
                .val_handle = &s_transfer_value_handle,
            },
            {0},
        },
    },
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_dis_uuid.u,
        .characteristics = (struct ble_gatt_chr_def[]){
            {
                .uuid = &s_dis_manufacturer_uuid.u,
                .access_cb = read_string_access,
                .arg = (void *)"Lacia",
                .flags = BLE_GATT_CHR_F_READ,
            },
            {
                .uuid = &s_dis_model_uuid.u,
                .access_cb = read_string_access,
                .arg = (void *)"Sidecar",
                .flags = BLE_GATT_CHR_F_READ,
            },
            {
                .uuid = &s_dis_firmware_uuid.u,
                .access_cb = read_string_access,
                .arg = (void *)SIDECAR_FW_VERSION,
                .flags = BLE_GATT_CHR_F_READ,
            },
            {0},
        },
    },
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_bas_uuid.u,
        .characteristics = (struct ble_gatt_chr_def[]){
            {
                .uuid = &s_bas_level_uuid.u,
                .access_cb = battery_access,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
                .val_handle = &s_battery_value_handle,
            },
            {0},
        },
    },
    {0},
};

static void advertise(void);

static void set_ui_status(const char *status, const char *detail)
{
    ui_set_status(status);
    ui_set_detail(detail);
}

/* Who this board is paired with, on the advertising screen: the point is to
 * know which phone it will reconnect to before it does. */
static void show_bonds(void)
{
    ble_addr_t peers[8];
    int count = 0;
    int error = ble_store_util_bonded_peers(peers, &count, 8);
    if (error != 0 || count <= 0) {
        set_ui_status("Advertising as Lacia Sidecar", "not paired — open Lacia");
        return;
    }
    char address[32];
    format_addr(peers[0].val, address, sizeof(address));
    char detail[64];
    snprintf(detail, sizeof(detail), "paired: %s%s", address,
             count > 1 ? " (+more)" : "");
    set_ui_status("Advertising as Lacia Sidecar", detail);
}

void sidecar_ble_unpair_all(void)
{
    const int cleared = ble_store_clear();
    ESP_LOGW(TAG, "unpair: bonds cleared (%d)", cleared);
    if (s_connection_handle != BLE_HS_CONN_HANDLE_NONE) {
        /* The disconnect event re-advertises; show_bonds() then reports none. */
        ble_gap_terminate(s_connection_handle, BLE_ERR_REM_USER_CONN_TERM);
    } else {
        show_bonds();
    }
}

static int gap_event(struct ble_gap_event *event, void *argument)
{
    (void)argument;

    switch (event->type) {
    case BLE_GAP_EVENT_CONNECT: {
        if (event->connect.status != 0) {
            ESP_LOGW(TAG, "connection failed: %d", event->connect.status);
            advertise();
            return 0;
        }

        struct ble_gap_conn_desc description;
        if (ble_gap_conn_find(event->connect.conn_handle, &description) == 0) {
            format_addr(description.peer_id_addr.val, s_peer, sizeof(s_peer));
        } else {
            snprintf(s_peer, sizeof(s_peer), "unknown");
        }
        s_connection_handle = event->connect.conn_handle;
        s_generation++;
        s_state_subscribed = false;
        s_cache_indicated = false;
        reset_line();
        set_ui_status("Connected", s_peer);
        ESP_LOGI(TAG, "connected: %s", s_peer);
        return 0;
    }
    case BLE_GAP_EVENT_DISCONNECT:
        ESP_LOGI(TAG, "disconnected: %d", event->disconnect.reason);
        s_connection_handle = BLE_HS_CONN_HANDLE_NONE;
        s_state_subscribed = false;
        s_generation++;
        reset_line();
        show_bonds();
        advertise();
        return 0;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        ESP_LOGI(TAG, "advertising complete: %d", event->adv_complete.reason);
        advertise();
        return 0;
    case BLE_GAP_EVENT_MTU:
        ESP_LOGI(TAG, "MTU: %d", event->mtu.value);
        return 0;
    case BLE_GAP_EVENT_SUBSCRIBE:
        if (event->subscribe.attr_handle == s_state_value_handle) {
            s_state_subscribed = event->subscribe.cur_notify != 0;
            s_generation++;
            ESP_LOGI(TAG, "state notifications %s", s_state_subscribed ? "on" : "off");
            if (s_state_subscribed) {
                if (!s_cache_indicated) {
                    /* Invalidate the peer's GATT cache exactly once per connection;
                     * repeating it (on the re-subscribe after rediscovery) would
                     * loop forever. */
                    s_cache_indicated = true;
                    ble_svc_gatt_changed(0x0001, 0xFFFF);
                }
                sidecar_ble_report_state();
                sidecar_ble_report_rec();
            }
        }
        return 0;
    default:
        return 0;
    }
}

static void advertise(void)
{
    struct ble_hs_adv_fields fields = {0};
    fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    fields.uuids128 = &s_service_uuid;
    fields.num_uuids128 = 1;
    fields.uuids128_is_complete = 1;

    int error = ble_gap_adv_set_fields(&fields);
    if (error != 0) {
        ESP_LOGE(TAG, "advertising fields failed: %d", error);
        return;
    }

    struct ble_hs_adv_fields response = {0};
    response.name = (const uint8_t *)DEVICE_NAME;
    response.name_len = strlen(DEVICE_NAME);
    response.name_is_complete = 1;
    error = ble_gap_adv_rsp_set_fields(&response);
    if (error != 0) {
        ESP_LOGE(TAG, "scan response failed: %d", error);
        return;
    }

    struct ble_gap_adv_params params = {0};
    params.conn_mode = BLE_GAP_CONN_MODE_UND;
    params.disc_mode = BLE_GAP_DISC_MODE_GEN;
    params.itvl_min = BLE_GAP_ADV_ITVL_MS(100);
    params.itvl_max = BLE_GAP_ADV_ITVL_MS(150);

    error = ble_gap_adv_start(BLE_OWN_ADDR_PUBLIC, NULL, BLE_HS_FOREVER, &params, gap_event, NULL);
    if (error != 0 && error != BLE_HS_EALREADY) {
        ESP_LOGE(TAG, "advertising start failed: %d", error);
    }
}

static void on_sync(void)
{
    int error = ble_hs_util_ensure_addr(0);
    if (error != 0) {
        ESP_LOGE(TAG, "no usable Bluetooth address: %d", error);
        ui_set_status("Bluetooth address unavailable");
        return;
    }

    set_ui_status("Advertising as Lacia Sidecar", "Open Lacia to connect");
    show_bonds();
    advertise();
}

static void on_reset(int reason)
{
    ESP_LOGE(TAG, "NimBLE reset: %d", reason);
    ui_set_status("Bluetooth reset; restarting");
}

static void host_task(void *argument)
{
    (void)argument;
    nimble_port_run();
    nimble_port_freertos_deinit();
}

static void heartbeat_task(void *argument)
{
    (void)argument;
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(HEARTBEAT_SECONDS * 1000));
        if (s_state_subscribed) {
            sidecar_ble_report_state();
            sidecar_ble_report_rec();
        }
    }
}

bool sidecar_ble_subscribed(void)
{
    return s_state_subscribed;
}

void sidecar_ble_start(void)
{
    /* Capture-state changes are what the phone needs to see immediately. */
    recorder_set_listener(sidecar_ble_report_rec);

    s_notify_queue = xQueueCreate(NOTIFY_QUEUE_DEPTH, sizeof(line_buf_t));
    if (s_notify_queue == NULL) {
        ESP_LOGE(TAG, "could not create notification queue");
    } else if (xTaskCreate(notify_task, "sidecar_notify", 4096, NULL, 3, NULL) != pdPASS) {
        ESP_LOGE(TAG, "could not create notification task");
        vQueueDelete(s_notify_queue);
        s_notify_queue = NULL;
    }

    if (xTaskCreate(heartbeat_task, "sidecar_heartbeat", 3072, NULL, 2, NULL) != pdPASS) {
        ESP_LOGE(TAG, "could not create heartbeat task");
    }

    esp_err_t error = nimble_port_init();
    if (error != ESP_OK) {
        ESP_LOGE(TAG, "NimBLE init failed: %s", esp_err_to_name(error));
        ui_set_status("Bluetooth init failed");
        return;
    }

    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;
    ble_hs_cfg.sm_io_cap = BLE_SM_IO_CAP_NO_IO;
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_mitm = 0;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;

    ble_store_config_init();
    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_svc_gap_device_name_set(DEVICE_NAME);

    int gatt_error = ble_gatts_count_cfg(s_gatt_services);
    if (gatt_error == 0) {
        gatt_error = ble_gatts_add_svcs(s_gatt_services);
    }
    if (gatt_error != 0) {
        ESP_LOGE(TAG, "GATT registration failed: %d", gatt_error);
        ui_set_status("Bluetooth GATT failed");
        return;
    }

    nimble_port_freertos_init(host_task);
}
