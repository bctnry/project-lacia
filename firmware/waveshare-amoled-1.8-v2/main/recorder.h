#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/*
 * Automatic voice memo (contract v2): watches the microphone, records speech
 * sessions with a 2 s pre-roll, writes them to the SD card as WAV, and lets the
 * phone collect and acknowledge them. Silence costs no storage.
 */

typedef enum {
    RECORDER_OFF = 0,      /* disabled by the phone (REC:OFF) or no storage */
    RECORDER_LISTENING = 1,
    RECORDER_RECORDING = 2,
    RECORDER_FAULT = 3,
} recorder_state_t;

/** Initializes I2S + microphone and starts the capture task. Safe to call once. */
void recorder_init(void);

recorder_state_t recorder_state(void);
const char *recorder_state_name(void);

/** REC:ON / REC:OFF from the phone. */
void recorder_set_enabled(bool enabled);

/** Session being recorded right now, or 0. */
uint32_t recorder_current_session(void);

/** Called whenever state or session id changes, so the BLE layer can emit a REC event. */
void recorder_set_listener(void (*listener)(void));

/* ---- input gain (contract v3) ---------------------------------------- */

/**
 * Total input gain in dB: analog PGA plus digital, split internally. Persisted
 * in NVS and applied on every boot, so calibration survives a power cycle.
 */
int recorder_gain_db(void);
int recorder_gain_min_db(void);
int recorder_gain_max_db(void);
/** False (and nothing changes) when db is outside the reported range. */
bool recorder_set_gain_db(int db);

/**
 * Re-applies the current gain to the codec. recorder_init() can only do this
 * while it owns the codec; the speaker's own open() runs later and may land on
 * the same ES8311, so the final word belongs to whoever calls this last.
 */
void recorder_apply_gain(void);

/* ---- calibration clip (contract v3) ---------------------------------- */

#define RECORDER_CAL_SECONDS 5

/**
 * Records a fixed-length clip into REC/cal.wav, independent of the session
 * library, then calls done(bytes) from the capture task. Returns false when a
 * clip or a session is already being written or storage is unavailable.
 */
bool recorder_calibration_start(void (*done)(uint32_t bytes));

/** Absolute path of the clip the last calibration wrote. */
void recorder_calibration_path(char *out, size_t out_size);
