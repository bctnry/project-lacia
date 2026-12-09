#include "session_library.h"

#include <dirent.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <bsp/esp-bsp.h>
#include <esp_log.h>
#include <esp_vfs_fat.h>
#include <sys/time.h>

#define TAG "sessions"

#define REC_DIR BSP_SD_MOUNT_POINT "/REC"
#define INDEX_PATH REC_DIR "/index.txt"
#define RETENTION_FREE_KB (256U * 1024U)
#define WAV_HEADER_BYTES 44

static session_entry_t s_entries[SESSION_MAX_COUNT];
static int s_count;
static bool s_ready;
static uint32_t s_next_id;

static uint32_t wav_data_bytes_to_duration_ms(uint32_t data_bytes)
{
    /* 16000 samples/s * 2 bytes, mono. */
    return (uint32_t)((uint64_t)data_bytes * 1000ULL / 32000ULL);
}

static void entry_path(const session_entry_t *entry, char *out, size_t out_size)
{
    snprintf(out, out_size, REC_DIR "/r%08lu.wav", (unsigned long)entry->id);
}

void sessions_path(uint32_t id, char *out, size_t out_size)
{
    snprintf(out, out_size, REC_DIR "/r%08lu.wav", (unsigned long)id);
}

void sessions_calibration_path(char *out, size_t out_size)
{
    snprintf(out, out_size, REC_DIR "/cal.wav");
}

static esp_err_t write_index(void)
{
    const char *tmp = INDEX_PATH ".tmp";
    FILE *file = fopen(tmp, "w");
    if (file == NULL) {
        return ESP_FAIL;
    }
    for (int i = 0; i < s_count; i++) {
        const session_entry_t *entry = &s_entries[i];
        fprintf(file, "%lu|%lld|%lu|%lu|%d\n", (unsigned long)entry->id,
                (long long)entry->start_utc, (unsigned long)entry->duration_ms,
                (unsigned long)entry->bytes, entry->synced ? 1 : 0);
    }
    fclose(file);
    /* FAT has no rename-overwrite; remove then rename. A power cut between the
     * two costs a rebuild on next boot, not audio. */
    remove(INDEX_PATH);
    return rename(tmp, INDEX_PATH) == 0 ? ESP_OK : ESP_FAIL;
}

static void sort_entries(void)
{
    for (int i = 1; i < s_count; i++) {
        session_entry_t key = s_entries[i];
        int j = i - 1;
        while (j >= 0 && s_entries[j].id > key.id) {
            s_entries[j + 1] = s_entries[j];
            j--;
        }
        s_entries[j + 1] = key;
    }
}

static void recompute_next_id(void)
{
    s_next_id = s_count > 0 ? s_entries[s_count - 1].id + 1 : 1;
}

/* Reads the WAV header enough to know the data size; falls back to file size. */
static uint32_t wav_duration_ms_of_file(const char *path, long file_size)
{
    FILE *file = fopen(path, "rb");
    if (file == NULL) {
        return 0;
    }
    unsigned char header[WAV_HEADER_BYTES];
    size_t got = fread(header, 1, sizeof(header), file);
    fclose(file);
    if (got < sizeof(header) || memcmp(header, "RIFF", 4) != 0 || memcmp(header + 8, "WAVE", 4) != 0) {
        return file_size > WAV_HEADER_BYTES
                   ? wav_data_bytes_to_duration_ms((uint32_t)(file_size - WAV_HEADER_BYTES))
                   : 0;
    }
    const uint32_t data_bytes = (uint32_t)header[40] | ((uint32_t)header[41] << 8) |
                                ((uint32_t)header[42] << 16) | ((uint32_t)header[43] << 24);
    if (data_bytes == 0) {
        return file_size > WAV_HEADER_BYTES
                   ? wav_data_bytes_to_duration_ms((uint32_t)(file_size - WAV_HEADER_BYTES))
                   : 0;
    }
    return wav_data_bytes_to_duration_ms(data_bytes);
}

static void rebuild_from_directory(void)
{
    s_count = 0;
    DIR *dir = opendir(REC_DIR);
    if (dir == NULL) {
        recompute_next_id();
        return;
    }
    struct dirent *item;
    while ((item = readdir(dir)) != NULL && s_count < SESSION_MAX_COUNT) {
        unsigned long id = 0;
        if (sscanf(item->d_name, "r%08lu.wav", &id) != 1) {
            continue;
        }
        char path[96];
        snprintf(path, sizeof(path), REC_DIR "/%s", item->d_name);
        struct stat info;
        if (stat(path, &info) != 0 || !S_ISREG(info.st_mode)) {
            continue;
        }
        session_entry_t *entry = &s_entries[s_count++];
        entry->id = (uint32_t)id;
        entry->start_utc = (int64_t)info.st_mtime;
        entry->bytes = (uint32_t)info.st_size;
        entry->duration_ms = wav_duration_ms_of_file(path, (long)info.st_size);
        entry->synced = false;
    }
    closedir(dir);
    sort_entries();
    recompute_next_id();
    write_index();
    ESP_LOGI(TAG, "index rebuilt from directory: %d sessions", s_count);
}

static void load_index(void)
{
    FILE *file = fopen(INDEX_PATH, "r");
    if (file == NULL) {
        rebuild_from_directory();
        return;
    }
    s_count = 0;
    char line[160];
    while (fgets(line, sizeof(line), file) != NULL && s_count < SESSION_MAX_COUNT) {
        unsigned long id = 0;
        long long start = 0;
        unsigned long duration = 0, bytes = 0;
        int synced = 0;
        if (sscanf(line, "%lu|%lld|%lu|%lu|%d", &id, &start, &duration, &bytes, &synced) != 5) {
            continue;
        }
        session_entry_t *entry = &s_entries[s_count++];
        entry->id = (uint32_t)id;
        entry->start_utc = start;
        entry->duration_ms = (uint32_t)duration;
        entry->bytes = (uint32_t)bytes;
        entry->synced = synced != 0;
    }
    fclose(file);
    if (s_count == 0) {
        /* An empty or corrupt index with files present must not hide audio. */
        rebuild_from_directory();
        return;
    }
    sort_entries();
    recompute_next_id();
}

esp_err_t sessions_init(void)
{
    esp_err_t error = bsp_sdcard_mount();
    if (error != ESP_OK) {
        ESP_LOGE(TAG, "SD mount failed (%s); recording disabled", esp_err_to_name(error));
        s_ready = false;
        return error;
    }
    struct stat info;
    if (stat(REC_DIR, &info) != 0) {
        if (mkdir(REC_DIR, 0777) != 0) {
            ESP_LOGE(TAG, "cannot create " REC_DIR "; recording disabled");
            s_ready = false;
            return ESP_FAIL;
        }
    }
    load_index();
    s_ready = true;
    ESP_LOGI(TAG, "storage ready: %d sessions, %lu KiB free of %lu KiB",
             s_count, (unsigned long)sessions_free_kb(), (unsigned long)sessions_total_kb());
    return ESP_OK;
}

bool sessions_storage_ready(void)
{
    return s_ready;
}

uint32_t sessions_next_id(void)
{
    return s_next_id;
}

int sessions_count(void)
{
    return s_count;
}

const session_entry_t *sessions_entry(int index)
{
    return index >= 0 && index < s_count ? &s_entries[index] : NULL;
}

const session_entry_t *sessions_find(uint32_t id)
{
    for (int i = 0; i < s_count; i++) {
        if (s_entries[i].id == id) {
            return &s_entries[i];
        }
    }
    return NULL;
}

esp_err_t sessions_register(uint32_t id, int64_t start_utc, uint32_t duration_ms, uint32_t bytes)
{
    if (!s_ready || s_count >= SESSION_MAX_COUNT) {
        return ESP_ERR_NO_MEM;
    }
    session_entry_t *entry = &s_entries[s_count++];
    entry->id = id;
    entry->start_utc = start_utc;
    entry->duration_ms = duration_ms;
    entry->bytes = bytes;
    entry->synced = false;
    sort_entries();
    if (id >= s_next_id) {
        s_next_id = id + 1;
    }
    write_index();
    return ESP_OK;
}

esp_err_t sessions_mark_synced(uint32_t id)
{
    for (int i = 0; i < s_count; i++) {
        if (s_entries[i].id == id) {
            s_entries[i].synced = true;
            write_index();
            return ESP_OK;
        }
    }
    return ESP_ERR_NOT_FOUND;
}

esp_err_t sessions_delete(uint32_t id)
{
    for (int i = 0; i < s_count; i++) {
        if (s_entries[i].id != id) {
            continue;
        }
        char path[96];
        entry_path(&s_entries[i], path, sizeof(path));
        remove(path);
        for (int j = i; j < s_count - 1; j++) {
            s_entries[j] = s_entries[j + 1];
        }
        s_count--;
        write_index();
        return ESP_OK;
    }
    return ESP_ERR_NOT_FOUND;
}

static void storage_sizes_kb(uint32_t *free_kb, uint32_t *total_kb)
{
    uint64_t total_bytes = 0;
    uint64_t free_bytes = 0;
    if (esp_vfs_fat_info(BSP_SD_MOUNT_POINT, &total_bytes, &free_bytes) != ESP_OK) {
        if (free_kb != NULL) *free_kb = 0;
        if (total_kb != NULL) *total_kb = 0;
        return;
    }
    if (free_kb != NULL) *free_kb = (uint32_t)(free_bytes / 1024ULL);
    if (total_kb != NULL) *total_kb = (uint32_t)(total_bytes / 1024ULL);
}

uint32_t sessions_free_kb(void)
{
    uint32_t free_kb = 0;
    storage_sizes_kb(&free_kb, NULL);
    return free_kb;
}

uint32_t sessions_total_kb(void)
{
    uint32_t total_kb = 0;
    storage_sizes_kb(NULL, &total_kb);
    return total_kb;
}

static int index_of_oldest(bool synced_only)
{
    int best = -1;
    for (int i = 0; i < s_count; i++) {
        if (synced_only && !s_entries[i].synced) {
            continue;
        }
        if (best < 0 || s_entries[i].id < s_entries[best].id) {
            best = i;
        }
    }
    return best;
}

void sessions_retention_check(void)
{
    if (!s_ready) {
        return;
    }
    while (sessions_free_kb() < RETENTION_FREE_KB && s_count > 0) {
        int index = index_of_oldest(true);
        const bool evicting_unsynced = index < 0;
        if (evicting_unsynced) {
            index = index_of_oldest(false);
        }
        if (index < 0) {
            return;
        }
        const session_entry_t victim = s_entries[index];
        ESP_LOGW(TAG, "evicting session %lu (%lu ms, %lu bytes)%s",
                 (unsigned long)victim.id, (unsigned long)victim.duration_ms,
                 (unsigned long)victim.bytes, evicting_unsynced ? " — UNSYNCED, data lost" : "");
        sessions_delete(victim.id);
        if (evicting_unsynced) {
            /* The calibration clip is a scratch file; it goes before the user's
             * last unsynced audio does. */
            char calibration[96];
            sessions_calibration_path(calibration, sizeof(calibration));
            remove(calibration);
        }
    }
}
