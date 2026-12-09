#pragma once

#include <stdbool.h>
#include <stdint.h>

#include <esp_err.h>

#define SESSION_MAX_COUNT 256

typedef struct {
    uint32_t id;
    /** Seconds since epoch; 0 when the device clock was never set. */
    int64_t start_utc;
    uint32_t duration_ms;
    uint32_t bytes;
    /** Set only when the phone acknowledges with SYNCED:<id>. */
    bool synced;
} session_entry_t;

/** Mount the SD card and load (or rebuild) the session index. Degrades to "no
 *  storage" when no card is present; recording is disabled then. */
esp_err_t sessions_init(void);

bool sessions_storage_ready(void);

/** Monotonic id for the next session (max existing + 1). */
uint32_t sessions_next_id(void);

int sessions_count(void);
const session_entry_t *sessions_entry(int index);
const session_entry_t *sessions_find(uint32_t id);

esp_err_t sessions_register(uint32_t id, int64_t start_utc, uint32_t duration_ms, uint32_t bytes);
esp_err_t sessions_mark_synced(uint32_t id);
esp_err_t sessions_delete(uint32_t id);

uint32_t sessions_free_kb(void);
uint32_t sessions_total_kb(void);

/** Evict oldest synced sessions first when free space is nearly gone. */
void sessions_retention_check(void);

/** Absolute path for a session's wav file. */
void sessions_path(uint32_t id, char *out, size_t out_size);

/** Absolute path of the calibration clip (contract v3): REC/cal.wav, not indexed. */
void sessions_calibration_path(char *out, size_t out_size);
