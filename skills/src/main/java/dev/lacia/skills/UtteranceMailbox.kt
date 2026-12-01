package dev.lacia.skills

/**
 * What the user said to a task that was already working.
 *
 * A phone task runs inside one turn, and for the whole turn the microphone belongs to the task.
 * When the user speaks anyway — "book this one", "make it below 300" — the words have somewhere
 * to go: the engine's ambient listener filters them the way every utterance is filtered (noise,
 * voice gate) and writes them here; the long skill drains at its work boundaries and folds each
 * line into its next prompt. A task that ignores its user mid-flight is the exact silence this
 * product exists to avoid.
 *
 * Drained lines are never re-delivered: the newest user sentence wins, and old instructions
 * dropping out of the prompt is a feature, not data loss. The capacity bounds how much speech
 * a chatty room can queue up while the work is head-down in one step.
 */
class UtteranceMailbox(private val capacity: Int = 12) {

    private val lines = ArrayDeque<String>()

    /** Queues one line. Blank lines are dropped; lines past [capacity] push the oldest out. */
    fun put(raw: String) {
        val line = raw.trim().take(200)
        if (line.isEmpty()) return
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > capacity) lines.removeFirst()
        }
    }

    /** Everything spoken since the last drain, oldest first; the mailbox is left empty. */
    fun drain(): List<String> = synchronized(lines) {
        val out = lines.toList()
        lines.clear()
        out
    }
}
