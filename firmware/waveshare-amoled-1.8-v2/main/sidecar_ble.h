#pragma once

#include <stdbool.h>
#include <stdint.h>

/** One queued notification: a full "@@LACIA:...\\n" line, contract-capped at
 *  244 payload bytes so it always fits one MTU-247 ATT notification. */
#define SIDECAR_NOTIFY_LINE_CAPACITY 244
typedef struct {
    uint8_t bytes[SIDECAR_NOTIFY_LINE_CAPACITY];
} line_buf_t;

/**
 * The BLE surface this firmware exposes, defined jointly with the app by
 * ../../contract/peripheral-ble/v1/spec.md. Everything the app can see is a
 * newline-framed "@@LACIA:" line: the app writes control lines to the CONTROL
 * characteristic, the device notifies state lines through STATE.
 */
void sidecar_ble_start(void);

/** Queue a state line for the connected peer. Drops the line (returns false)
 *  when there is no peer subscribed, or when the notify queue is full — the
 *  state refreshes at the next heartbeat or power poll. */
bool sidecar_ble_notify(const char *line);

/** Re-emit the STATE summary (used after a wall-clock update). */
void sidecar_ble_report_state(void);

/** Contract v2: emit the REC line (capture state + free SD space). */
void sidecar_ble_report_rec(void);

/** Forget every bonded peer and drop the current link (used to pair a new phone).
 *  Also reachable on the panel (hold the Unpair button) and as @@LACIA:UNPAIR. */
void sidecar_ble_unpair_all(void);

/** True when a peer holds the device-side CCCD open. */
bool sidecar_ble_subscribed(void);
