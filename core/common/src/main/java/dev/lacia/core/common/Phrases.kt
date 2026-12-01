package dev.lacia.core.common

/**
 * What the assistant says, in the language the user just used.
 *
 * Speech has no place to put a locale switcher, and a Chinese question answered in English is
 * worse than useless. So the language follows the utterance: [forText] decides once per turn and
 * every reply for that turn comes from the same [Phrases].
 *
 * Everything user-facing goes through here. If you find yourself typing a quoted sentence in a
 * skill or an engine, it belongs in this file instead.
 */
interface Phrases {

    val languageTag: String

    /** "Timer set for 5 minutes." / "好的，计时五分钟。" */
    fun timerSet(duration: String): String

    fun timerDone(duration: String): String

    fun clockTime(time: String): String

    fun clockDate(date: String): String

    /** "Opening Discord." / "正在打开Discord。" */
    fun openingApp(app: String): String

    /** "I could not find an app called Discord." / "找不到叫Discord的应用。" */
    fun appNotFound(app: String): String

    /** "Let me control the phone to ...? Say yes to continue." */
    fun confirmPhoneControl(request: String): String

    /** "I heard \"chrom\". Did you mean Chrome?" */
    fun didYouMean(heard: String, candidates: String): String

    /** "I could not find an app called X. Which app did you mean?" */
    fun whichApp(heard: String): String

    /** "Yes?" / "在，什么事？" — the answer to the wake phrase, before anything is heard. */
    fun wakeAck(): String

    /** "Okay, working on it." / "好的，这就来。" — spoken before a long task begins. */
    fun workingOnIt(): String

    /** "Still on it; a few more steps." / "还在做，还有几步。" — the long-task progress notice. */
    fun stillWorking(): String

    /** "That didn't work; trying another way." / "没成功，换个办法再试。" */
    fun tryingAnotherWay(): String

    fun cancelled(): String

    /** Used when neither the grammar nor an LLM could handle the request. */
    fun unhandled(): String

    /** [reason] is a short cause, not a sentence fragment the caller has to conjugate. */
    fun failed(reason: String): String

    fun nothingHeard(): String

    /**
     * Spoken when the voice does not match the one enrolled on this phone.
     *
     * The sentence has to say what happened without sounding like a malfunction: the assistant
     * worked, it declined.
     */
    fun voiceNotRecognised(): String

    fun noMicrophone(cause: String): String

    /** Human form of a duration, e.g. "5 minutes" / "五分钟". */
    fun durationText(durationMs: Long): String

    companion object {
        val english: Phrases = EnglishPhrases
        val chinese: Phrases = ChinesePhrases

        fun forText(text: String): Phrases = if (containsCjk(text)) chinese else english

        fun containsCjk(text: String): Boolean = text.any { it.isCjk() }
    }
}

internal fun Char.isCjk(): Boolean =
    this in '\u3400'..'\u4DBF' || this in '\u4E00'..'\u9FFF' || this in '\uF900'..'\uFAFF'

internal object EnglishPhrases : Phrases {
    override val languageTag: String = "en"

    override fun timerSet(duration: String) = "Timer set for $duration."
    override fun timerDone(duration: String) = "Your $duration timer is done."
    override fun clockTime(time: String) = "It's $time."
    override fun clockDate(date: String) = "It's $date."
    override fun openingApp(app: String) = "Opening $app."
    override fun appNotFound(app: String) = "I could not find an app called $app."
    override fun wakeAck() = "Yes?"
    override fun workingOnIt() = "Okay, working on it."
    override fun stillWorking() = "Still on it; a few more steps."
    override fun tryingAnotherWay() = "That didn't work; trying another way."
    override fun confirmPhoneControl(request: String) = "Let me control the phone to $request. Say yes to continue."
    override fun didYouMean(heard: String, candidates: String) = "I heard \"$heard\". Did you mean $candidates?"
    override fun whichApp(heard: String) = "I could not find an app called $heard. Which app did you mean?"
    override fun cancelled() = "Okay, cancelled."
    override fun unhandled() = "I cannot do that yet."
    override fun failed(reason: String) = "Sorry, $reason."
    override fun nothingHeard() = "I did not hear anything."
    override fun voiceNotRecognised() =
        "That does not sound like the voice enrolled on this phone, so I will not act on it."
    override fun noMicrophone(cause: String) = "The microphone failed: $cause"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        return when {
            hours > 0 && minutes > 0 -> "${plural(hours, "hour")} ${plural(minutes, "minute")}"
            hours > 0 -> plural(hours, "hour")
            totalMinutes > 0 && seconds > 0 -> "${plural(totalMinutes, "minute")} ${plural(seconds, "second")}"
            totalMinutes > 0 -> plural(totalMinutes, "minute")
            else -> plural(seconds.coerceAtLeast(1), "second")
        }
    }

    private fun plural(value: Long, unit: String) = if (value == 1L) "$value $unit" else "$value ${unit}s"
}

internal object ChinesePhrases : Phrases {
    override val languageTag: String = "zh"

    override fun timerSet(duration: String) = "好的，计时$duration。"
    override fun timerDone(duration: String) = "${duration}的计时结束了。"
    override fun clockTime(time: String) = "现在是$time。"
    override fun clockDate(date: String) = "今天是$date。"
    override fun openingApp(app: String) = "正在打开${app}。"
    override fun appNotFound(app: String) = "找不到叫${app}的应用。"
    override fun wakeAck() = "在，什么事？"
    override fun workingOnIt() = "好的，这就来。"
    override fun stillWorking() = "还在做，还有几步。"
    override fun tryingAnotherWay() = "没成功，换个办法再试。"
    override fun confirmPhoneControl(request: String) = "要我操作手机${request}吗？说“是”继续。"
    override fun didYouMean(heard: String, candidates: String) = "我听到的是“$heard”，你是指${candidates}吗？"
    override fun whichApp(heard: String) = "找不到叫${heard}的应用。你是指哪个应用？"
    override fun cancelled() = "好的，已取消。"
    override fun unhandled() = "这个我还不会。"
    override fun failed(reason: String) = "抱歉，$reason。"
    override fun nothingHeard() = "我没有听到声音。"
    override fun voiceNotRecognised() = "这个声音和这台手机上录入的不一样，我不会照做。"
    override fun noMicrophone(cause: String) = "麦克风出错了：$cause"

    override fun durationText(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        val seconds = (durationMs % 60_000) / 1_000

        // Digits rather than 汉字 numerals: both are read correctly by TTS, and digits cannot be
        // misparsed by a human skimming the debug screen.
        return when {
            hours > 0 && minutes > 0 -> "${hours}小时${minutes}分钟"
            hours > 0 -> "${hours}小时"
            totalMinutes > 0 && seconds > 0 -> "${totalMinutes}分钟${seconds}秒"
            totalMinutes > 0 -> "${totalMinutes}分钟"
            else -> "${seconds.coerceAtLeast(1)}秒"
        }
    }
}
