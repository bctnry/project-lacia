#include "recorder.h"

#include <math.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <sys/time.h>

#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include <bsp/esp-bsp.h>
#include <driver/i2s_std.h>
#include <esp_codec_dev.h>
#include <esp_heap_caps.h>
#include <nvs.h>
#include <esp_log.h>

#include "session_library.h"
#include "ui.h"

#define TAG "recorder"

#define SAMPLE_RATE 16000
#define FRAME_SAMPLES 320            /* 20 ms */
#define FRAME_BYTES (FRAME_SAMPLES * 2)
#define PRE_ROLL_FRAMES 100          /* 2 s of pre-roll */
#define TRIGGER_FRAMES 3             /* 60 ms of sound to open a session */
#define MIN_SESSION_FRAMES 40        /* 800 ms: shorter blips are discarded */
#define HANGOVER_FRAMES 175          /* 3.5 s: bridges conversational pauses */
#define MAX_SESSION_FRAMES (60 * 20 * 50) /* 20 min cap; a continuing sound starts the next session */
#define TRIGGER_MARGIN_DB 8.0f
#define END_MARGIN_DB 4.0f           /* easier to stay in a session than to open one */
#define TRIGGER_FLOOR_DB -54.0f      /* wrist-distance speech is quiet; never more sensitive */
#define END_FLOOR_DB -58.0f
#define TRIGGER_CEILING_DB -20.0f
#define FLOOR_INIT_DB -60.0f
#define FLOOR_MIN_DB -75.0f
#define FLOOR_MAX_DB -30.0f
#define FLOOR_RISE_RATE 0.0002f      /* ~100 s to climb: noise creeps in slowly */
#define FLOOR_FALL_RATE 0.02f        /* ~1 s to drop: quiet is recognised at once */

/* ---- input gain (contract v3) ------------------------------------------
 *
 * The board's analog microphone reaches the codec very quietly: at the codec's
 * default PGA, conversation at wrist distance landed at -45..-55 dBFS RMS,
 * where a phone voice memo sits near -20. Gain is therefore a runtime value
 * the app can tune during calibration, not a constant:
 *
 *   total dB  =  analog PGA  +  digital multiply
 *
 * The analog half is the one that helps: it sits before the ADC, so it lifts
 * the signal without lifting the quantization floor. The codec only offers 6 dB
 * steps up to MAX_ANALOG_GAIN_DB, so the split rounds the analog part down to a
 * step and puts the remainder into the digital multiplier. That gives the app
 * 1 dB control while keeping as much of the gain analog as the chip allows.
 *
 * The value lives in NVS under "mic_gain" and is applied on every boot.
 *
 * Gate constants below are written in the *acoustic* scale of
 * REFERENCE_GAIN_DB, which is unity gain: the tuning table was measured on a
 * unit whose 30 dB PGA write was being reset to 0 dB by the speaker codec's
 * open(), so its speech landed at -45..-55 dBFS and its room at -60..-72.
 * Every level the gate measures is lifted by s_gate_offset_db, so gate_db()
 * lifts the absolute dBFS clamps to match. Relative margins (8 dB / 4 dB) are
 * ratios and need no adjustment: calibrating the microphone changes how loud
 * the file is, never how loud a room has to be to open a session.
 *
 * The default is deliberately not the loudest the chain can go. Measured on
 * hardware, unity gain leaves a quiet room at about -70 dBFS and speech at
 * -45..-55; +30 dB puts speech at -15..-25 with room noise still far below the
 * gate, and the calibration screen exists for the units that need the rest.
 */
#define DEFAULT_GAIN_DB 30
#define REFERENCE_GAIN_DB 0.0f
#define MIN_GAIN_DB 0
#define MAX_GAIN_DB 60
#define MAX_ANALOG_GAIN_DB 42
#define ANALOG_GAIN_STEP_DB 6

#define WARMUP_FRAMES 25             /* 0.5 s for the codec to settle */
#define WRITE_BATCH_SAMPLES 3200     /* 200 ms per fwrite */
#define WAV_HEADER_BYTES 44

static recorder_state_t s_state = RECORDER_OFF;
static volatile bool s_enabled = true;
static volatile uint32_t s_current_id;
static esp_codec_dev_handle_t s_mic;

static int16_t *s_pre_roll;          /* PRE_ROLL_FRAMES * FRAME_SAMPLES, PSRAM */
static int s_pre_roll_head;
static int s_pre_roll_fill;

static int16_t *s_batch;             /* WRITE_BATCH_SAMPLES staging, PSRAM */
static int s_batch_fill;

static FILE *s_file;
static uint32_t s_session_id;
static int64_t s_session_start_utc;
static uint32_t s_session_frames;
static uint32_t s_session_data_bytes;

static int s_gain_db = DEFAULT_GAIN_DB;
static float s_software_gain = 1.0f;
/** How far s_gain_db sits above the acoustic scale of the gate table. */
static float s_gate_offset_db = 0.0f;

static bool s_cal_request;
static FILE *s_cal_file;
static uint32_t s_cal_frames_left;
static uint32_t s_cal_bytes;
static void (*s_cal_done)(uint32_t bytes);

static float s_floor_db = FLOOR_INIT_DB;
static float s_last_level_db = FLOOR_INIT_DB;
static int s_above_run;
static int s_below_run;
static uint32_t s_frames_seen;

static void (*s_listener)(void);

static float gate_db(float acoustic);
static float acoustic_db(float measured_db);

static void notify_listener(void)
{
    if (s_listener != NULL) {
        s_listener();
    }
}

static void set_state(recorder_state_t state)
{
    if (s_state != state) {
        s_state = state;
        notify_listener();
    }
}

void recorder_set_listener(void (*listener)(void))
{
    s_listener = listener;
}

recorder_state_t recorder_state(void)
{
    return s_state;
}

const char *recorder_state_name(void)
{
    switch (s_state) {
    case RECORDER_LISTENING: return "listening";
    case RECORDER_RECORDING: return "recording";
    case RECORDER_FAULT: return "fault";
    default: return "off";
    }
}

uint32_t recorder_current_session(void)
{
    return s_current_id;
}

void recorder_set_enabled(bool enabled)
{
    s_enabled = enabled;
    if (!enabled && s_state == RECORDER_LISTENING) {
        set_state(RECORDER_OFF);
    }
    if (enabled && s_state == RECORDER_OFF && sessions_storage_ready()) {
        set_state(RECORDER_LISTENING);
    }
    /* An open session is always finished by the capture task, even while
     * disabled — a truncated WAV is worse than a slightly late stop. */
}

/* ---------------------------------------------------------------- WAV ---- */

static void wav_header(uint8_t header[WAV_HEADER_BYTES], uint32_t data_bytes)
{
    const uint32_t riff = 36 + data_bytes;
    memcpy(header, "RIFF", 4);
    header[4] = riff & 0xFF; header[5] = (riff >> 8) & 0xFF;
    header[6] = (riff >> 16) & 0xFF; header[7] = (riff >> 24) & 0xFF;
    memcpy(header + 8, "WAVEfmt ", 8);
    header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0; /* fmt size */
    header[20] = 1; header[21] = 0;                                  /* PCM */
    header[22] = 1; header[23] = 0;                                  /* mono */
    header[24] = SAMPLE_RATE & 0xFF; header[25] = (SAMPLE_RATE >> 8) & 0xFF;
    header[26] = (SAMPLE_RATE >> 16) & 0xFF; header[27] = (SAMPLE_RATE >> 24) & 0xFF;
    const uint32_t byte_rate = SAMPLE_RATE * 2;
    header[28] = byte_rate & 0xFF; header[29] = (byte_rate >> 8) & 0xFF;
    header[30] = (byte_rate >> 16) & 0xFF; header[31] = (byte_rate >> 24) & 0xFF;
    header[32] = 2; header[33] = 0;                                  /* block align */
    header[34] = 16; header[35] = 0;                                 /* bits */
    memcpy(header + 36, "data", 4);
    header[40] = data_bytes & 0xFF; header[41] = (data_bytes >> 8) & 0xFF;
    header[42] = (data_bytes >> 16) & 0xFF; header[43] = (data_bytes >> 24) & 0xFF;
}

static void patch_header(void)
{
    uint8_t header[WAV_HEADER_BYTES];
    wav_header(header, s_session_data_bytes);
    fseek(s_file, 0, SEEK_SET);
    fwrite(header, 1, sizeof(header), s_file);
    fflush(s_file);
    fseek(s_file, 0, SEEK_END);
}

/* -------------------------------------------------------- calibration ---- */

/* One fixed-length clip, written straight to REC/cal.wav. It bypasses the gate
 * on purpose: calibration is the user saying "record now". */
static bool calibration_open(void)
{
    if (!sessions_storage_ready()) {
        return false;
    }
    char path[96];
    sessions_calibration_path(path, sizeof(path));
    s_cal_file = fopen(path, "wb");
    if (s_cal_file == NULL) {
        ESP_LOGE(TAG, "cannot create %s", path);
        return false;
    }
    setvbuf(s_cal_file, NULL, _IOFBF, 4096);
    const uint8_t zero_header[WAV_HEADER_BYTES] = {0};
    fwrite(zero_header, 1, sizeof(zero_header), s_cal_file);
    s_cal_frames_left = RECORDER_CAL_SECONDS * 50; /* 20 ms frames */
    s_cal_bytes = 0;
    ESP_LOGI(TAG, "calibration clip started (%d s)", RECORDER_CAL_SECONDS);
    return true;
}

static void calibration_close(bool complete)
{
    if (s_cal_file == NULL) {
        return;
    }
    uint8_t header[WAV_HEADER_BYTES];
    wav_header(header, s_cal_bytes);
    fseek(s_cal_file, 0, SEEK_SET);
    fwrite(header, 1, sizeof(header), s_cal_file);
    fflush(s_cal_file);
    fclose(s_cal_file);
    s_cal_file = NULL;
    if (complete) {
        ESP_LOGI(TAG, "calibration clip done (%lu bytes)", (unsigned long)s_cal_bytes);
        if (s_cal_done != NULL) {
            s_cal_done(s_cal_bytes);
        }
    } else {
        char path[96];
        sessions_calibration_path(path, sizeof(path));
        remove(path);
    }
    s_cal_done = NULL;
}

static void calibration_consume(int16_t *frame)
{
    if (fwrite(frame, 1, FRAME_BYTES, s_cal_file) != FRAME_BYTES) {
        ESP_LOGE(TAG, "calibration write failed; clip discarded");
        calibration_close(false);
        return;
    }
    s_cal_bytes += FRAME_BYTES;
    if (--s_cal_frames_left == 0) {
        calibration_close(true);
    }
}

bool recorder_calibration_start(void (*done)(uint32_t bytes))
{
    if (s_cal_file != NULL || s_cal_request || !sessions_storage_ready()) {
        return false;
    }
    if (s_state == RECORDER_FAULT) {
        return false;
    }
    s_cal_done = done;
    s_cal_request = true;
    return true;
}

void recorder_calibration_path(char *out, size_t out_size)
{
    sessions_calibration_path(out, out_size);
}

/* ------------------------------------------------------------ sessions ---- */

static void flush_batch(void)
{
    if (s_batch_fill == 0 || s_file == NULL) {
        return;
    }
    const size_t written = fwrite(s_batch, sizeof(int16_t), s_batch_fill, s_file);
    if (written != (size_t)s_batch_fill) {
        ESP_LOGE(TAG, "SD write failed; ending session %lu",
                 (unsigned long)s_session_id);
        s_below_run = HANGOVER_FRAMES;
    }
    s_session_data_bytes += written * sizeof(int16_t);
    s_batch_fill = 0;
}

static void append_pcm(const int16_t *samples, int count)
{
    while (count > 0) {
        int room = WRITE_BATCH_SAMPLES - s_batch_fill;
        int take = count < room ? count : room;
        memcpy(s_batch + s_batch_fill, samples, (size_t)take * sizeof(int16_t));
        s_batch_fill += take;
        samples += take;
        count -= take;
        if (s_batch_fill == WRITE_BATCH_SAMPLES) {
            flush_batch();
        }
    }
}

static bool session_open(void)
{
    if (!sessions_storage_ready()) {
        return false;
    }
    s_session_id = sessions_next_id();
    char path[96];
    sessions_path(s_session_id, path, sizeof(path));
    s_file = fopen(path, "wb");
    if (s_file == NULL) {
        ESP_LOGE(TAG, "cannot create %s", path);
        return false;
    }
    const uint8_t zero_header[WAV_HEADER_BYTES] = {0};
    fwrite(zero_header, 1, sizeof(zero_header), s_file);
    const time_t now = time(NULL);
    s_session_start_utc = now > 1577836800 ? (int64_t)now : 0;
    s_session_frames = 0;
    s_session_data_bytes = 0;
    s_batch_fill = 0;

    /* The pre-roll ring, oldest first: speech that began before the trigger. */
    for (int i = 0; i < s_pre_roll_fill; i++) {
        const int index = (s_pre_roll_head - s_pre_roll_fill + i + PRE_ROLL_FRAMES) % PRE_ROLL_FRAMES;
        append_pcm(s_pre_roll + index * FRAME_SAMPLES, FRAME_SAMPLES);
        s_session_frames++;
    }

    s_current_id = s_session_id;
    set_state(RECORDER_RECORDING);
    ESP_LOGI(TAG, "recording session %lu (pre-roll %d ms)",
             (unsigned long)s_session_id, s_pre_roll_fill * 20);
    return true;
}

static void session_finish(void)
{
    if (s_file == NULL) {
        return;
    }
    flush_batch();
    patch_header();
    fclose(s_file);
    s_file = NULL;

    const bool long_enough = s_session_frames >= MIN_SESSION_FRAMES;
    if (long_enough) {
        const uint32_t duration_ms = s_session_frames * 20;
        sessions_register(s_session_id, s_session_start_utc, duration_ms, s_session_data_bytes);
        ESP_LOGI(TAG, "session %lu closed: %lu ms, %lu bytes",
                 (unsigned long)s_session_id, (unsigned long)duration_ms,
                 (unsigned long)s_session_data_bytes);
        sessions_retention_check();
    } else {
        char path[96];
        sessions_path(s_session_id, path, sizeof(path));
        remove(path);
        ESP_LOGI(TAG, "session %lu discarded (%lu ms < minimum)",
                 (unsigned long)s_session_id, (unsigned long)(s_session_frames * 20));
    }
    s_current_id = 0;
    set_state(RECORDER_LISTENING);
}

/* ----------------------------------------------------------------- gate --- */

static float frame_level_db(const int16_t *frame)
{
    int64_t sum = 0;
    for (int i = 0; i < FRAME_SAMPLES; i++) {
        sum += (int32_t)frame[i] * (int32_t)frame[i];
    }
    const float mean_square = (float)sum / FRAME_SAMPLES;
    const float rms = sqrtf(mean_square);
    return 20.0f * log10f(rms / 32768.0f + 1e-9f);
}

static float trigger_threshold_db(void)
{
    float threshold = s_floor_db + TRIGGER_MARGIN_DB;
    if (threshold < gate_db(TRIGGER_FLOOR_DB)) threshold = gate_db(TRIGGER_FLOOR_DB);
    if (threshold > gate_db(TRIGGER_CEILING_DB)) threshold = gate_db(TRIGGER_CEILING_DB);
    return threshold;
}

/* Hysteresis: once a session is open, quiet dips only count toward the
 * hangover when they fall below this (lower) threshold. */
static float end_threshold_db(void)
{
    float threshold = s_floor_db + END_MARGIN_DB;
    if (threshold < gate_db(END_FLOOR_DB)) threshold = gate_db(END_FLOOR_DB);
    if (threshold > gate_db(TRIGGER_CEILING_DB)) threshold = gate_db(TRIGGER_CEILING_DB);
    return threshold;
}

/* Asymmetric floor tracking: drop quickly to quiet, climb slowly toward noise,
 * so a passing rustle cannot lift the trigger threshold for minutes. */
static void update_floor(float level_db)
{
    const float rate = level_db < s_floor_db ? FLOOR_FALL_RATE : FLOOR_RISE_RATE;
    float floor = s_floor_db + (level_db - s_floor_db) * rate;
    if (floor < gate_db(FLOOR_MIN_DB)) floor = gate_db(FLOOR_MIN_DB);
    if (floor > gate_db(FLOOR_MAX_DB)) floor = gate_db(FLOOR_MAX_DB);
    s_floor_db = floor;
}

/* ------------------------------------------------------------- gain ---- */

/* Splits the total gain into an analog step and a digital remainder, then
 * pushes the analog part into the codec. Called at boot and on every GAIN. */
static void gain_apply_split(void)
{
    int analog = (s_gain_db / ANALOG_GAIN_STEP_DB) * ANALOG_GAIN_STEP_DB;
    if (analog > MAX_ANALOG_GAIN_DB) analog = MAX_ANALOG_GAIN_DB;
    const int digital = s_gain_db - analog;
    s_software_gain = powf(10.0f, (float)digital / 20.0f);
    s_gate_offset_db = (float)s_gain_db - REFERENCE_GAIN_DB;
    if (s_mic != NULL) {
        /* The return value matters: the driver refuses to write while the codec
         * is closed, and a silent no-op here would make calibration a lie. */
        const int error = esp_codec_dev_set_in_gain(s_mic, (float)analog);
        if (error != ESP_CODEC_DEV_OK) {
            ESP_LOGE(TAG, "codec refused analog gain %d dB (error %d)", analog, error);
        }
    }
    ESP_LOGI(TAG, "input gain %d dB (analog %d dB, digital %d dB)",
             s_gain_db, analog, digital);
}

static int gain_load(void)
{
    nvs_handle_t handle;
    int32_t value = DEFAULT_GAIN_DB;
    if (nvs_open("lacia", NVS_READONLY, &handle) == ESP_OK) {
        if (nvs_get_i32(handle, "mic_gain", &value) != ESP_OK) {
            value = DEFAULT_GAIN_DB;
        }
        nvs_close(handle);
    }
    if (value < MIN_GAIN_DB || value > MAX_GAIN_DB) {
        value = DEFAULT_GAIN_DB;
    }
    return (int)value;
}

static void gain_store(int db)
{
    nvs_handle_t handle;
    if (nvs_open("lacia", NVS_READWRITE, &handle) != ESP_OK) {
        ESP_LOGW(TAG, "cannot open NVS to save gain");
        return;
    }
    if (nvs_set_i32(handle, "mic_gain", db) == ESP_OK) {
        nvs_commit(handle);
    }
    nvs_close(handle);
}

int recorder_gain_db(void)
{
    return s_gain_db;
}

int recorder_gain_min_db(void)
{
    return MIN_GAIN_DB;
}

int recorder_gain_max_db(void)
{
    return MAX_GAIN_DB;
}

void recorder_apply_gain(void)
{
    gain_apply_split();
}

bool recorder_set_gain_db(int db)
{
    if (db < MIN_GAIN_DB || db > MAX_GAIN_DB) {
        return false;
    }
    if (db == s_gain_db) {
        return true;
    }
    s_gain_db = db;
    gain_apply_split();
    gain_store(db);
    return true;
}

/* Scales a captured frame in place, clamping instead of wrapping. The gate,
 * the pre-roll and the WAV all see the same boosted samples. */
static void apply_software_gain(int16_t *frame)
{
    if (s_software_gain == 1.0f) {
        return;
    }
    for (int i = 0; i < FRAME_SAMPLES; i++) {
        int32_t sample = (int32_t)lrintf(frame[i] * s_software_gain);
        if (sample > 32767) sample = 32767;
        if (sample < -32768) sample = -32768;
        frame[i] = (int16_t)sample;
    }
}

/** An acoustic-scale constant, lifted into the measured scale. */
static float gate_db(float acoustic)
{
    return acoustic + s_gate_offset_db;
}

/** A measured level expressed back in the acoustic scale of the tuning table. */
static float acoustic_db(float measured_db)
{
    return measured_db - s_gate_offset_db;
}

static void push_pre_roll(const int16_t *frame)
{
    memcpy(s_pre_roll + s_pre_roll_head * FRAME_SAMPLES, frame, FRAME_BYTES);
    s_pre_roll_head = (s_pre_roll_head + 1) % PRE_ROLL_FRAMES;
    if (s_pre_roll_fill < PRE_ROLL_FRAMES) {
        s_pre_roll_fill++;
    }
}

static void handle_frame(int16_t *frame)
{
    push_pre_roll(frame);

    const float level_db = frame_level_db(frame);
    s_last_level_db = level_db;
    s_frames_seen++;
    const float threshold_db = trigger_threshold_db();
    const bool loud = level_db > threshold_db;

    if (s_frames_seen <= WARMUP_FRAMES) {
        return;
    }

    if (s_state == RECORDER_RECORDING) {
        append_pcm(frame, FRAME_SAMPLES);
        s_session_frames++;
        /* The floor is frozen while a session is open: adapting it here would
         * let the end threshold climb over a soft speaker. */
        if (level_db > end_threshold_db()) {
            s_below_run = 0;
        } else if (++s_below_run >= HANGOVER_FRAMES) {
            session_finish();
            return;
        }
        if (s_session_frames >= MAX_SESSION_FRAMES) {
            ESP_LOGW(TAG, "session %lu hit the %d minute cap",
                     (unsigned long)s_session_id, 20);
            session_finish();
        }
        return;
    }

    if (s_state != RECORDER_LISTENING) {
        return;
    }
    if (loud) {
        if (++s_above_run >= TRIGGER_FRAMES) {
            s_above_run = 0;
            s_below_run = 0;
            /* A failed open (card hiccup) is not fatal: stay listening and try
             * again at the next trigger. Only init failures park the fault state. */
            session_open();
        }
    } else {
        s_above_run = 0;
        update_floor(level_db);
    }
}

static void capture_task(void *argument)
{
    (void)argument;
    int16_t *frame = heap_caps_malloc(FRAME_BYTES, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (frame == NULL) {
        frame = heap_caps_malloc(FRAME_BYTES, MALLOC_CAP_8BIT);
    }
    if (frame == NULL) {
        ESP_LOGE(TAG, "no frame buffer");
        set_state(RECORDER_FAULT);
        vTaskDelete(NULL);
        return;
    }

    uint32_t last_ui_tick = 0;
    int stalls = 0;
    while (true) {
        if (!s_enabled || !sessions_storage_ready()) {
            /* Never abandon an open WAV: finish it first, then idle. */
            if (s_state == RECORDER_RECORDING) {
                session_finish();
            } else if (s_state == RECORDER_LISTENING) {
                set_state(RECORDER_OFF);
            }
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        /* esp_codec_dev_read returns a STATUS (0 = OK) and blocks until the
         * requested length is available; the bytes are in `frame`, not the
         * return value. */
        const int status = esp_codec_dev_read(s_mic, frame, FRAME_BYTES);
        if (status != ESP_CODEC_DEV_OK) {
            if (++stalls > 20) {
                ESP_LOGW(TAG, "microphone read failed (status=%d)", status);
                stalls = 0;
                vTaskDelay(pdMS_TO_TICKS(200));
            }
            vTaskDelay(pdMS_TO_TICKS(5));
            continue;
        }
        stalls = 0;
        apply_software_gain(frame);
        if (s_cal_request) {
            /* A session that was open when the user pressed "record" is closed
             * first: the clip must contain only what follows the request. */
            if (s_state == RECORDER_RECORDING) {
                session_finish();
            }
            s_cal_request = false;
            if (!calibration_open()) {
                ESP_LOGE(TAG, "calibration clip could not start");
            }
        }
        if (s_cal_file != NULL) {
            calibration_consume(frame);
        } else {
            handle_frame(frame);
        }

        /* Once a second, put the capture state on the panel; every fifth
         * second it also lands on the serial log for gate tuning. */
        if (s_frames_seen - last_ui_tick >= 50) {
            last_ui_tick = s_frames_seen;
            char text[48];
            if (s_cal_file != NULL) {
                const uint32_t done = RECORDER_CAL_SECONDS * 50 - s_cal_frames_left;
                snprintf(text, sizeof(text), "cal: recording (%lu.%01lu s)",
                         (unsigned long)(done / 50), (unsigned long)((done % 50) * 2 / 10));
            } else if (s_state == RECORDER_RECORDING) {
                snprintf(text, sizeof(text), "REC session %lu (%lu s)",
                         (unsigned long)s_current_id,
                         (unsigned long)(s_session_frames / 50));
            } else if (s_state == RECORDER_LISTENING) {
                snprintf(text, sizeof(text), "rec: listening (floor %.0f dB)",
                         acoustic_db(s_floor_db));
            } else {
                snprintf(text, sizeof(text), "rec: %s", recorder_state_name());
            }
            ui_set_capture(text);
            if (last_ui_tick % 250 < 50) {
                /* Logged in the acoustic scale so the numbers still match the
                 * tuning table, whatever the gain knobs are set to. */
                ESP_LOGI(TAG, "gate: level %.1f dB (raw %.1f dBFS) floor %.1f dB threshold %.1f dB state %s",
                         acoustic_db(s_last_level_db), s_last_level_db,
                         acoustic_db(s_floor_db), acoustic_db(trigger_threshold_db()),
                         recorder_state_name());
            }
        }
    }
}

void recorder_init(void)
{
    i2s_std_config_t config = {
        .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(SAMPLE_RATE),
        .slot_cfg = I2S_STD_PHILIP_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO),
        .gpio_cfg = {
            .mclk = BSP_I2S_MCLK,
            .bclk = BSP_I2S_SCLK,
            .ws = BSP_I2S_LCLK,
            .dout = BSP_I2S_DOUT,
            .din = BSP_I2S_DSIN,
            .invert_flags = {
                .mclk_inv = false,
                .bclk_inv = false,
                .ws_inv = false,
            },
        },
    };
    esp_err_t error = bsp_audio_init(&config);
    if (error != ESP_OK) {
        ESP_LOGE(TAG, "I2S init failed: %s", esp_err_to_name(error));
        set_state(RECORDER_FAULT);
        return;
    }

    s_mic = bsp_audio_codec_microphone_init();
    if (s_mic == NULL) {
        ESP_LOGE(TAG, "microphone codec init failed");
        set_state(RECORDER_FAULT);
        return;
    }
    esp_codec_dev_sample_info_t format = {
        .bits_per_sample = 16,
        .channel = 1,
        .sample_rate = SAMPLE_RATE,
    };
    if (esp_codec_dev_open(s_mic, &format) != ESP_OK) {
        ESP_LOGE(TAG, "microphone open failed");
        set_state(RECORDER_FAULT);
        return;
    }
    /* The calibrated gain, or the default the first unit shipped with. */
    s_gain_db = gain_load();
    gain_apply_split();

    /* The gate's dBFS constants live in the reference scale; the floor tracker
     * starts where that scale would have started. */
    s_floor_db = gate_db(FLOOR_INIT_DB);
    s_last_level_db = s_floor_db;

    s_pre_roll = heap_caps_malloc(PRE_ROLL_FRAMES * FRAME_BYTES, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    s_batch = heap_caps_malloc(WRITE_BATCH_SAMPLES * sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (s_pre_roll == NULL || s_batch == NULL) {
        ESP_LOGE(TAG, "no capture buffers");
        set_state(RECORDER_FAULT);
        return;
    }

    /* Without a card there is nowhere to put audio; say so instead of pretending. */
    set_state(sessions_storage_ready() ? RECORDER_LISTENING : RECORDER_OFF);
    if (xTaskCreate(capture_task, "recorder", 6144, NULL, 5, NULL) != pdPASS) {
        ESP_LOGE(TAG, "could not start the capture task");
        set_state(RECORDER_FAULT);
    }
}
