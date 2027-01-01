package dev.lacia.skills

/**
 * A sentence template with typed slots, matched against normalised utterances.
 *
 * Templates look like `set a timer for {duration:duration}`. Slot names and template text are
 * normalised to lowercase, so a slot named `durationMs` in your head is `duration` in the
 * template.
 *
 * Slot types decide how the captured text becomes an argument:
 *
 * - `number`   — digits or spoken numbers ("five", "twenty five") -> Double
 * - `duration` — "5 minutes", "1h30m", "half an hour" -> Long milliseconds
 * - `text`     — everything captured, untouched -> String
 *
 * A slot that fails to parse makes the whole match fail rather than producing a half-filled
 * argument set. Half-filled arguments are how "set a timer for apples" ends up starting a
 * 0-second timer.
 *
 * Order matters: [SkillRegistry] tries patterns in declaration order, so put narrow patterns
 * above broad ones.
 */
class UtterancePattern(val template: String) {

    data class Slot(val name: String, val type: SlotType)

    val slots: List<Slot>
    private val regex: Regex

    init {
        val normalised = normaliseTemplate(template)
        val compiledSlots = ArrayList<Slot>()
        val regexBuilder = StringBuilder("^")
        var cursor = 0

        while (cursor < normalised.length) {
            val char = normalised[cursor]
            if (char == '{') {
                val close = normalised.indexOf('}', cursor)
                require(close > cursor) { "Unclosed slot in pattern '$template'" }
                val body = normalised.substring(cursor + 1, close)
                require(body.isNotBlank()) { "Empty slot in pattern '$template'" }

                val name = body.substringBefore(':').trim()
                val typeName = body.substringAfter(':', "text").trim()
                val type = runCatching { SlotType.valueOf(typeName.uppercase()) }
                    .getOrElse { error("Unknown slot type '$typeName' in pattern '$template'") }

                compiledSlots += Slot(name, type)

                // A trailing slot is greedy so "set a timer for 1 hour 30 minutes" captures the
                // whole tail; a mid-sentence slot is lazy so it stops at the next literal.
                val isTrailing = normalised.substring(close + 1).isBlank()
                regexBuilder.append(if (isTrailing) "(.+)" else "(.+?)")
                cursor = close + 1
            } else {
                if (char in REGEX_SPECIAL) regexBuilder.append('\\')
                regexBuilder.append(char)
                cursor++
            }
        }

        regexBuilder.append('$')
        slots = compiledSlots
        regex = Regex(regexBuilder.toString())
    }

    /** Returns null when the utterance does not fit this template exactly. */
    fun match(utterance: String): Args? {
        val normalised = normalise(utterance)
        val match = regex.matchEntire(normalised) ?: return null

        val values = LinkedHashMap<String, Any?>()
        slots.forEachIndexed { index, slot ->
            val raw = match.groupValues[index + 1].trim()
            val parsed: Any = when (slot.type) {
                SlotType.TEXT -> raw
                SlotType.NUMBER -> SlotParsers.number(raw) ?: return null
                SlotType.DURATION -> SlotParsers.durationMs(raw) ?: return null
            }
            values[slot.name] = parsed
        }
        return Args(values, normalised)
    }

    override fun toString(): String = template

    companion object {
        private const val REGEX_SPECIAL = ".^$+?()[]|\\"

        /**
         * Punctuation and symbols only. Letters and numbers of any script survive, which is what
         * makes Chinese work: `设置一个五分钟的计时器` must not be stripped down to spaces by an
         * ASCII-only character class.
         */
        private val NOISE = Regex("[^\\p{L}\\p{N}{}: ]")

        /**
         * Spaces the recogniser puts between Han characters ("现在 是什么 时间") are not
         * word boundaries in the templates; drop them so both sides compare equal.
         */
        private val CJK_SPACES = Regex("(?<=\\p{IsHan}) (?=\\p{IsHan})")

        /** Spoken fillers at the start of a Chinese sentence: "请问现在几点", "嗯，几点了". */
        private val LEADING_FILLER = Regex("^(?:请问一下|请问|嗯+|呃+|哦+|噢+)+")

        /** Sentence-final particles after a Han character: "现在是什么时间啊". */
        private val TRAILING_PARTICLE = Regex("(?<=\\p{IsHan})[吗呢啊呀吧啦咯嘛哦哈喔噢]+$")

        /**
         * Lowercase, strip punctuation, collapse whitespace.
         *
         * Applied to both templates and utterances so that "What's the time?" and
         * "what's the time" are the same string. The apostrophe becomes a space, which is why
         * templates should be written the way the normaliser will see them.
         */
        fun normalise(input: String): String =
            dev.lacia.core.common.HanText.toSimplified(input)
                .lowercase()
                .replace(NOISE, " ")
                .replace(Regex("\\s+"), " ")
                .replace(CJK_SPACES, "")
                .replace(LEADING_FILLER, "")
                .replace(TRAILING_PARTICLE, "")
                .trim()

        /** Same as [normalise] but keeps slot braces and colons intact. */
        internal fun normaliseTemplate(input: String): String = normalise(input)

        fun matches(utterance: String, template: String): Boolean =
            normalise(utterance) == normalise(template)
    }
}

enum class SlotType { TEXT, NUMBER, DURATION }
