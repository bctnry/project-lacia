package dev.lacia.server

/**
 * The interim per-step prompt, ported line for line from core/router's
 * PhoneUseSkill.buildPrompt. Phase 1 deletes this file with the system prompt.
 */
internal const val HISTORY_LINES = 10

internal fun buildPrompt(
    goal: String,
    original: String?,
    today: String,
    installed: String,
    browsers: String,
    screen: String,
    history: String,
    notes: String,
    unchanged: Boolean,
    screenshotAttached: Boolean,
    planBlock: String = "",
): String = buildString {
    append("Goal: ").append(goal).append('\n')
    if (planBlock.isNotEmpty()) append(planBlock).append('\n')
    append("Today is ").append(today)
        .append(" (this device's clock; list entries saying Today, Yesterday or a weekday name are relative to it).\n")
    if (original != null && original != goal) {
        append("The user said, in full: ").append(original).append('\n')
    }
    if (installed.isNotEmpty() && history.isEmpty()) {
        // Long, and it cannot change mid-task: sending it every step costs tokens and latency
        // for nothing.
        append("\nInstalled apps: ").append(installed).append('\n')
    }
    if (browsers.isNotEmpty() && history.isEmpty()) {
        append("Apps that can open web pages here: ").append(browsers).append('\n')
    }
    if (history.isNotEmpty()) {
        // The last few attempts are what matters; the whole transcript costs tokens and
        // latency on every step of a long task.
        val recent = history.trimEnd().lines().takeLast(HISTORY_LINES).joinToString("\n")
        append("\nWhat has been tried:\n").append(recent).append('\n')
    }
    if (notes.isNotBlank()) {
        append("\nYour notes:\n").append(notes.trimEnd()).append('\n')
    }
    if (unchanged) {
        append("\nThe screen has not changed since your last action.\n")
    }
    append("\nCurrent screen:\n").append(screen)
    append("\nReply with one JSON action and nothing else.")
    if (screenshotAttached) {
        append(
            "\nA screenshot of this screen is attached. The listing's coordinates are exact;" +
                " use the picture for what the listing cannot describe (images, empty" +
                " canvases, layout), not to invent new coordinates.",
        )
    }
}
