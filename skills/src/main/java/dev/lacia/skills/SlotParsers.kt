package dev.lacia.skills

/**
 * Turns captured slot text into typed values.
 *
 * Pure Kotlin with no Android imports, so it runs in plain JVM unit tests. Every function
 * returns null rather than guessing — a wrong duration is worse than a failed match, because a
 * failed match falls through to the LLM while a wrong duration silently starts a 90-minute timer.
 *
 * Two number systems are handled because the app is bilingual: English words and digits
 * ("five minutes", "90s") and Chinese numerals ("五分钟", "一个小时", "一个半小时").
 */
internal object SlotParsers {

    private val UNITS_MS = mapOf(
        "ms" to 1L,
        "millisecond" to 1L,
        "milliseconds" to 1L,
        "s" to 1_000L,
        "sec" to 1_000L,
        "secs" to 1_000L,
        "second" to 1_000L,
        "seconds" to 1_000L,
        "m" to 60_000L,
        "min" to 60_000L,
        "mins" to 60_000L,
        "minute" to 60_000L,
        "minutes" to 60_000L,
        "h" to 3_600_000L,
        "hr" to 3_600_000L,
        "hrs" to 3_600_000L,
        "hour" to 3_600_000L,
        "hours" to 3_600_000L,
    )

    private val CHINESE_UNITS_MS = mapOf(
        "秒钟" to 1_000L,
        "秒" to 1_000L,
        "分钟" to 60_000L,
        "分" to 60_000L,
        "刻钟" to 900_000L,
        "个小时" to 3_600_000L,
        "小时" to 3_600_000L,
        "钟头" to 3_600_000L,
    )

    private val UNITS = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
        "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13,
        "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19,
    )

    private val TENS = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )

    private val DIGIT_OR_WORD = Regex("(\\d+(?:\\.\\d+)?)\\s*([a-z]+)?")

    private val HALF_OR_ARTICLE = Regex("\\b(half|a|an)\\s+([a-z]+)")

    /**
     * One Chinese quantity: optional number, optional 个, optional 半, then a unit.
     * Unit alternation is longest-first so 分钟 wins over 分 and 个小时 over 小时.
     */
    private val CHINESE_QUANTITY = Regex(
        "(\\d+(?:\\.\\d+)?|[零一二两三四五六七八九十百千]+)?(?:个)?(半)?" +
            "(秒钟|秒|分钟|分|刻钟|个小时|小时|钟头)",
    )

    fun number(raw: String): Double? {
        if (raw.any { it.isCjkChar() }) {
            return chineseNumber(raw)?.toDouble()
        }
        val expanded = expandNumberWords(raw.lowercase().trim())
        return Regex("-?\\d+(?:\\.\\d+)?").find(expanded)?.value?.toDoubleOrNull()
    }

    fun durationMs(raw: String): Long? =
        if (raw.any { it.isCjkChar() }) chineseDurationMs(raw) else englishDurationMs(raw)

    private val UNIT_TOKENS = setOf(
        "s", "sec", "secs", "second", "seconds",
        "m", "min", "mins", "minute", "minutes",
        "h", "hr", "hrs", "hour", "hours",
    )

    private val CHINESE_UNITS = listOf("秒钟", "秒", "分钟", "分", "刻钟", "个小时", "小时", "钟头")

    private val ENGLISH_UNIT_PATTERN = Regex(
        "\\d\\s*(ms|s|m|h|sec|min|hr|hour|minute|second)",
    )

    /**
     * The duration inside an ordinary sentence, if it contains one.
     *
     * The unit check is the important part. [englishDurationMs] treats a bare number as seconds,
     * which is right for a slot that was already known to be a duration and wrong for free text:
     * "remind me at 7" must not become a seven-second timer. With no unit word anywhere, this
     * returns null and the turn falls through instead of arming something nobody asked for.
     */
    fun durationInText(raw: String): Long? {
        val text = raw.lowercase().trim()
        if (text.isEmpty()) return null

        val words = text.split(Regex("\\s+")).map { it.trim('.', ',', '!', '?', ';', ':') }
        val hasEnglishUnit = words.any { it in UNIT_TOKENS } || ENGLISH_UNIT_PATTERN.containsMatchIn(text)
        val hasChineseUnit = CHINESE_UNITS.any { text.contains(it) }
        if (!hasEnglishUnit && !hasChineseUnit) return null

        return durationMs(text)
    }

    private fun englishDurationMs(raw: String): Long? {
        // "half an hour" -> "half hour" so the article/quantity pass below sees one shape.
        val text = raw.lowercase()
            .replace(",", " ")
            .replace(" and ", " ")
            .replace("half a ", "half ")
            .replace("half an ", "half ")
            .replace(Regex("\\s+"), " ")
            .trim()

        var totalMs = 0L
        var found = false

        for (match in DIGIT_OR_WORD.findAll(expandNumberWords(text))) {
            val value = match.groupValues[1].toDoubleOrNull() ?: continue
            val unit = match.groupValues[2].ifBlank { "s" }
            val unitMs = UNITS_MS[unit] ?: continue
            totalMs += (value * unitMs).toLong()
            found = true
        }

        for (match in HALF_OR_ARTICLE.findAll(text)) {
            val unitMs = UNITS_MS[match.groupValues[2]] ?: continue
            val factor = if (match.groupValues[1] == "half") 0.5 else 1.0
            totalMs += (factor * unitMs).toLong()
            found = true
        }

        return totalMs.takeIf { found && it > 0 }
    }

    /**
     * Handles the shapes people actually say: 三十分钟, 十五秒, 两个小时, 半小时, 一个半小时,
     * 1小时30分钟. Anything else returns null and falls through to the LLM.
     */
    private fun chineseDurationMs(raw: String): Long? {
        val text = raw.replace(Regex("\\s+"), "").trim()

        var totalMs = 0L
        var found = false

        for (match in CHINESE_QUANTITY.findAll(text)) {
            val quantity = match.groupValues[1]
            val half = match.groupValues[2] == "半"
            val unit = match.groupValues[3]
            val unitMs = CHINESE_UNITS_MS[unit] ?: continue

            val value: Double = when {
                quantity.isBlank() && half -> 0.5
                quantity.isBlank() -> continue
                else -> chineseNumber(quantity)?.toDouble() ?: continue
            }
            totalMs += ((value + if (half && quantity.isNotBlank()) 0.5 else 0.0) * unitMs).toLong()
            found = true
        }

        return totalMs.takeIf { found && it > 0 }
    }

    /**
     * 十五 -> 15, 三十 -> 30, 两 -> 2, 一百二十 -> 120, "30" -> 30.
     *
     * Only the forms people use for durations. Larger literary numerals return null on purpose:
     * a failed parse falls through to the LLM, which is the right place for that complexity.
     */
    fun chineseNumber(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.all { it.isDigit() }) return trimmed.toIntOrNull()

        var section = 0
        var current = 0
        var sawAny = false

        for (char in trimmed) {
            when (char) {
                '零' -> current = 0
                '一' -> current = 1
                '二', '两' -> current = 2
                '三' -> current = 3
                '四' -> current = 4
                '五' -> current = 5
                '六' -> current = 6
                '七' -> current = 7
                '八' -> current = 8
                '九' -> current = 9
                '十' -> {
                    section += (if (current == 0) 1 else current) * 10
                    current = 0
                }

                '百' -> {
                    section += (if (current == 0) 1 else current) * 100
                    current = 0
                }

                '千' -> {
                    section += (if (current == 0) 1 else current) * 1_000
                    current = 0
                }

                else -> return null
            }
            sawAny = true
        }

        return if (sawAny) section + current else null
    }

    /**
     * "five minutes" -> "5 minutes", "twenty five minutes" -> "25 minutes".
     *
     * Only tens+unit pairs are combined. "one hundred and twenty" is out of scope.
     */
    fun expandNumberWords(input: String): String {
        val tokens = input.split(' ').filter { it.isNotEmpty() }
        val output = ArrayList<String>(tokens.size)
        var index = 0

        while (index < tokens.size) {
            val token = tokens[index]
            val tens = TENS[token]
            if (tens != null && index + 1 < tokens.size) {
                val unit = UNITS[tokens[index + 1]]
                if (unit != null) {
                    output += (tens + unit).toString()
                    index += 2
                    continue
                }
            }
            val single = UNITS[token] ?: TENS[token]
            if (single != null) output += single.toString() else output += token
            index++
        }

        return output.joinToString(" ")
    }

    private fun Char.isCjkChar(): Boolean =
        this in '\u3400'..'\u4DBF' || this in '\u4E00'..'\u9FFF'
}
