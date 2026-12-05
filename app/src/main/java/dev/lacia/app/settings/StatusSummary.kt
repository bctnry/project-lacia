package dev.lacia.app.settings

import android.content.Context
import dev.lacia.app.LaciaApplication
import dev.lacia.app.voice.AssistSetup
import dev.lacia.app.wake.WakeWordSettings

/**
 * The four-line state readout shown on the home screen and the settings hub.
 *
 * Both screens want the same facts and both must show them freshly — the state moves whenever a
 * sub-screen commits a change — so the building lives here instead of in either activity.
 */
object StatusSummary {

    fun summary(context: Context): String {
        val application = context.applicationContext as LaciaApplication
        val wake = WakeWordSettings(context)

        return buildString {
            append("model:     ").append(application.llm.status.lineSequence().firstOrNull().orEmpty())
            append("\nwake:      ").append(
                if (wake.enabled) "on — “${wake.phraseForDisplay()}”" else "off",
            )
            append("\nspeech:    ").append(application.speechStatus)
            append("\nassistant: ").append(
                if (AssistSetup.isDefaultAssistant(context)) "yes" else "no",
            )
        }
    }
}
