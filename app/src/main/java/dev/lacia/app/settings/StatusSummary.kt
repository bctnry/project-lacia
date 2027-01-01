package dev.lacia.app.settings

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import dev.lacia.app.LaciaApplication
import dev.lacia.app.R
import dev.lacia.app.voice.AssistSetup
import dev.lacia.app.wake.WakeWordSettings

/**
 * The state readout shown on the home screen and the settings hub.
 *
 * Both screens want the same facts and both must show them freshly — the state moves whenever a
 * sub-screen commits a change — so the building lives here instead of in either activity.
 */
object StatusSummary {

    /** Plain text: what diagnostics and logs expect. */
    fun summary(context: Context): String = lines(context).joinToString("\n") { "${it.first}: ${it.second}" }

    /** The same four facts with the label set in the muted colour and the value in ink. */
    fun styled(context: Context): CharSequence {
        val builder = SpannableStringBuilder()
        val muted = context.getColor(R.color.onb_signal_light)
        lines(context).forEachIndexed { index, (label, value) ->
            if (index > 0) builder.append("\n")
            val shown = label.uppercase()
            val start = builder.length
            builder.append(shown)
            builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(
                ForegroundColorSpan(muted),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            builder.append(": ").append(value)
        }
        return builder
    }

    private fun lines(context: Context): List<Pair<String, String>> {
        val application = context.applicationContext as LaciaApplication
        val wake = WakeWordSettings(context)

        return listOf(
            "model" to application.llm.status.lineSequence().firstOrNull().orEmpty(),
            "wake" to if (wake.enabled) "on — “${wake.phraseForDisplay()}”" else "off",
            "speech" to application.speechStatus,
            "assistant" to if (AssistSetup.isDefaultAssistant(context)) "yes" else "no",
        )
    }
}
