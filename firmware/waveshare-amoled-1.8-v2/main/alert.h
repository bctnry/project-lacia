#pragma once

#include <stdbool.h>

/** Speaker codec init; requires bsp_audio_init() to have run (recorder_init does). */
void alert_init(void);

/** Play a short tone (one at a time; later calls are dropped while one plays). */
bool alert_beep(void);
