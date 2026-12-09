#include "alert.h"

#include <math.h>
#include <string.h>

#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

#include <bsp/esp-bsp.h>
#include <esp_codec_dev.h>
#include <esp_log.h>

#define TAG "alert"

#define SAMPLE_RATE 16000
#define TONE_HZ 440
#define TONE_MS 900
#define CHUNK_SAMPLES 320

static esp_codec_dev_handle_t s_speaker;
static volatile bool s_busy;

static void beep_task(void *argument)
{
    (void)argument;
    ESP_LOGI(TAG, "beep start");
    int16_t chunk[CHUNK_SAMPLES];
    const int total = SAMPLE_RATE * TONE_MS / 1000;
    const int fade = SAMPLE_RATE / 50; /* 20 ms fade in/out */
    for (int done = 0; done < total; done += CHUNK_SAMPLES) {
        for (int i = 0; i < CHUNK_SAMPLES; i++) {
            const int n = done + i;
            float gain = 1.0f;
            if (n < fade) {
                gain = (float)n / fade;
            } else if (n > total - fade) {
                gain = (float)(total - n) / fade;
            }
            chunk[i] = (int16_t)(sinf(2.0f * (float)M_PI * TONE_HZ * n / SAMPLE_RATE) * 8000.0f * gain);
        }
        esp_codec_dev_write(s_speaker, chunk, sizeof(chunk));
    }
    ESP_LOGI(TAG, "beep done");
    s_busy = false;
    vTaskDelete(NULL);
}

bool alert_beep(void)
{
    if (s_speaker == NULL || s_busy) {
        return false;
    }
    s_busy = true;
    if (xTaskCreate(beep_task, "beep", 3072, NULL, 4, NULL) != pdPASS) {
        s_busy = false;
        return false;
    }
    return true;
}

void alert_init(void)
{
    s_speaker = bsp_audio_codec_speaker_init();
    if (s_speaker == NULL) {
        ESP_LOGW(TAG, "speaker unavailable; BEEP will be silent");
        return;
    }
    esp_codec_dev_sample_info_t format = {
        .bits_per_sample = 16,
        .channel = 1,
        .sample_rate = SAMPLE_RATE,
    };
    esp_err_t error = esp_codec_dev_open(s_speaker, &format);
    if (error != ESP_OK) {
        ESP_LOGW(TAG, "speaker open failed: %s", esp_err_to_name(error));
        s_speaker = NULL;
        return;
    }
    esp_codec_dev_set_out_vol(s_speaker, 90);
}
