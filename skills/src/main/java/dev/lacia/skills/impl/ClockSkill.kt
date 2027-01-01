package dev.lacia.skills.impl

import dev.lacia.skills.Args
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The clock, as one tool that answers time and date together.
 *
 * History, because it explains the shape: this was once two tools ("time" and "date"), split
 * after a single "clock" tool answered "what's the date today" with "It's 11:11 pm" — a tool
 * call carries no sentence, so the skill guessed which question was asked. The split moved the
 * guess to the model choosing between two near-identical tools, and content questions
 * ("what events do I have next week") then drifted to the date tool and got the phone's clock
 * as an answer.
 *
 * The resolution is a single tool that answers *both* unconditionally: no guessing is possible,
 * the answer is always useful, and the description carries the one restriction that matters —
 * it is not for questions about events, tasks or meetings. Questions like that go to the phone
 * agent, which can look at the screen (the router guards this; see [Router] content-noun checks
 * and the tool-call redirect).
 *
 * The date format follows the reply language, not the device locale. A Mandarin question gets a
 * Chinese date even when the phone is set to English, which is the whole point of [SkillContext.phrases].
 */
class ClockSkill(private val kind: Kind) : Skill {

    enum class Kind { TIME, DATE, DATETIME }

    override val name: String = when (kind) {
        Kind.TIME -> "time"
        Kind.DATE -> "date"
        Kind.DATETIME -> "datetime"
    }

    override val patterns: List<UtterancePattern> = when (kind) {
        Kind.DATETIME -> TIME_PATTERNS + DATE_PATTERNS
        Kind.TIME -> TIME_PATTERNS
        Kind.DATE -> DATE_PATTERNS
    }

    private companion object {
        /** One list per question, shared by the merged and the single-question tool. */
        val TIME_PATTERNS = listOf(
            UtterancePattern("what time is it"),
            UtterancePattern("what time is it now"),
            UtterancePattern("what s the time"),
            UtterancePattern("what is the time"),
            UtterancePattern("what is the time now"),
            UtterancePattern("what is the current time"),
            UtterancePattern("what s the current time"),
            UtterancePattern("tell me the time"),
            UtterancePattern("can you tell me the time"),
            UtterancePattern("tell me what time it is"),
            UtterancePattern("现在几点"),
            UtterancePattern("现在几点了"),
            UtterancePattern("现在是几点"),
            UtterancePattern("现在是几点钟"),
            UtterancePattern("现在几点钟"),
            UtterancePattern("几点了"),
            UtterancePattern("几点钟了"),
            UtterancePattern("现在时间"),
            UtterancePattern("现在是什么时间"),
            UtterancePattern("现在是什么时间了"),
            UtterancePattern("现在什么时间"),
            UtterancePattern("现在是什么时候"),
            UtterancePattern("现在是什么时候了"),
            UtterancePattern("现在几点几分"),
            UtterancePattern("现在多少点"),
            UtterancePattern("请问现在几点"),
            UtterancePattern("告诉我现在的时间"),
            UtterancePattern("现在的时间"),
        )
        val DATE_PATTERNS = listOf(
            UtterancePattern("what day is it"),
            UtterancePattern("what day is it today"),
            UtterancePattern("what day is today"),
            UtterancePattern("what s the day today"),
            UtterancePattern("what day of the week is it"),
            UtterancePattern("what s today s date"),
            UtterancePattern("what is today s date"),
            UtterancePattern("what is the date"),
            UtterancePattern("what s the date"),
            UtterancePattern("what s the date today"),
            UtterancePattern("what is the date today"),
            UtterancePattern("what date is it"),
            UtterancePattern("what date is it today"),
            UtterancePattern("today s date"),
            UtterancePattern("tell me today s date"),
            UtterancePattern("今天几号"),
            UtterancePattern("今天几号了"),
            UtterancePattern("今天是几号"),
            UtterancePattern("今天是几号了"),
            UtterancePattern("今天日期"),
            UtterancePattern("今天是什么日期"),
            UtterancePattern("今天几月几号"),
            UtterancePattern("今天几月几日"),
            UtterancePattern("今天是几月几号"),
            UtterancePattern("今天星期几"),
            UtterancePattern("今天星期几了"),
            UtterancePattern("今天是星期几"),
            UtterancePattern("今天周几"),
            UtterancePattern("今天是周几"),
        )
    }

    override val schema: ToolSchema = ToolSchema(
        description = when (kind) {
            Kind.DATETIME ->
                "Answer what the current time is and what today's date is, in one sentence. Use " +
                    "only when the question is about the current time or today's date. Never use " +
                    "it for questions about calendar events, tasks, meetings or stored app " +
                    "content: those need the phone agent."
            Kind.TIME ->
                "Report the current time of day. Use for questions about the clock, such as " +
                    "'what time is it'. Not for calendar dates."
            Kind.DATE ->
                "Report today's calendar date: day, month, year and weekday. Use for questions " +
                    "such as 'what is the date today' or 'what day is it'. Not for the time of day."
        },
        parameters = emptyList(),
    )

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        val locale = localeForReply(ctx.phrases.languageTag)
        return when (kind) {
            Kind.DATETIME -> {
                val date = LocalDate.now().format(
                    DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale),
                )
                val timeText = if (ctx.phrases.languageTag.startsWith("zh")) {
                    chineseTime(LocalTime.now())
                } else {
                    englishTime(LocalTime.now())
                }
                SkillResult.Spoken(
                    if (ctx.phrases.languageTag.startsWith("zh")) "今天是${date}，${timeText}。"
                    else "It's ${date}, and the time is ${timeText}.",
                )
            }

            Kind.DATE -> {
                val formatted = LocalDate.now().format(
                    DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale),
                )
                SkillResult.Spoken(ctx.phrases.clockDate(formatted))
            }

            Kind.TIME -> {
                // Never hand a colon to a speech engine. The one on this phone reads "3:36 am"
                // as "three colon thirty-six am", so the time is spelled out instead.
                val text = if (ctx.phrases.languageTag.startsWith("zh")) {
                    chineseTime(LocalTime.now())
                } else {
                    englishTime(LocalTime.now())
                }
                SkillResult.Spoken(ctx.phrases.clockTime(text))
            }
        }
    }

    internal fun englishTime(time: LocalTime): String {
        val hour = when (val wrapped = time.hour % 12) {
            0 -> 12
            else -> wrapped
        }
        val minute = time.minute
        val spokenMinutes = when {
            minute == 0 -> ""
            minute < 10 -> " oh ${numberWords(minute)}"
            else -> " ${numberWords(minute)}"
        }
        val suffix = if (time.hour < 12) "am" else "pm"
        return "${numberWords(hour)}$spokenMinutes $suffix"
    }

    internal fun chineseTime(time: LocalTime): String {
        val period = if (time.hour < 12) "上午" else "下午"
        val hour = when (val wrapped = time.hour % 12) {
            0 -> 12
            else -> wrapped
        }
        val minute = time.minute.toString().padStart(2, '0')
        return "$period${hour}点${minute}分"
    }

    private fun numberWords(value: Int): String {
        val units = listOf(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
            "seventeen", "eighteen", "nineteen",
        )
        val tens = listOf("", "", "twenty", "thirty", "forty", "fifty")
        return when {
            value < 20 -> units[value]
            value % 10 == 0 -> tens[value / 10]
            else -> "${tens[value / 10]} ${units[value % 10]}"
        }
    }

    private fun localeForReply(languageTag: String): Locale =
        if (languageTag.startsWith("zh")) Locale.SIMPLIFIED_CHINESE else Locale.getDefault()
}
