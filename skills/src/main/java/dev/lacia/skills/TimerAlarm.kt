package dev.lacia.skills

/**
 * Puts a countdown outside the app process.
 *
 * A coroutine is the wrong home for a timer: force-stopping the app, a crash, or the system
 * reclaiming memory all take the coroutine with it, and the phone stays silent at the moment the
 * user was promised a sound. The implementation lives in the app module on top of
 * [android.app.AlarmManager]; this interface keeps the skill free of Android imports so it can be
 * tested on the JVM.
 */
interface TimerAlarm {

    /** Fires once, after [durationMs], and speaks [announcement] when it does. */
    fun schedule(durationMs: Long, announcement: String)

    /** Cancels the pending countdown, if there is one. */
    fun cancel()
}
