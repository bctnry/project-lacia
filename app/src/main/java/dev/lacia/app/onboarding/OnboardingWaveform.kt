package dev.lacia.app.onboarding

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/**
 * The "wave form so that the user knows the app is listening" of the prototype (setup 3 and 4).
 *
 * Idle it is the flat bar of the prototype; with `active` set it runs a slow synthetic amplitude
 * pattern, one frame per animation tick. It is deliberately not a real level meter: nothing here
 * reads the microphone — the detector already has the audio, and duplicating a capture to drive a
 * decoration would be the one thing this HAL will not grant twice.
 */
class OnboardingWaveform @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Bars rise only while the phone really listens; the prototype keeps the line otherwise. */
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            removeCallbacks(frame)
            if (value && isAttachedToWindow && windowVisibility == VISIBLE) post(frame)
            postInvalidateOnAnimation()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(dev.lacia.app.R.color.onb_text_primary)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.BUTT
    }

    private val frame = object : Runnable {
        override fun run() {
            if (!active || windowVisibility != VISIBLE || !isAttachedToWindow) return
            postInvalidateOnAnimation()
            postDelayed(this, FRAME_MS)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) post(frame)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && active) post(frame)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val midY = height / 2f
        if (!active) {
            // The resting state the prototype draws: one quiet bar.
            canvas.drawLine(0f, midY, width.toFloat(), midY, paint)
            return
        }
        val time = SystemClock.uptimeMillis() / 1000f * SPEED
        val step = width / (BARS - 1f)
        val reach = height * 0.42f
        for (index in 0 until BARS) {
            val x = index * step
            // Two overlapping waves of different speed make the bar field breathe instead of
            // marching in a fixed pattern.
            val slow = abs(sin(time + index * SPREAD))
            val fast = abs(sin(time * 1.8f + index * 1.6f))
            val amp = (0.25f + 0.75f * (slow * 0.6f + fast * 0.4f)) * reach
            canvas.drawLine(x, midY - amp, x, midY + amp, paint)
        }
    }

    companion object {
        const val BARS = 48
        const val SPEED = 3f
        const val SPREAD = 0.4f
        const val FRAME_MS = 33L
    }
}
