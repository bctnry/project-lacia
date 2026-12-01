package dev.lacia.skills.impl

import dev.lacia.skills.AppNameMatcher
import dev.lacia.skills.Args
import dev.lacia.skills.PhoneController
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern

/**
 * "Open Discord."
 *
 * Launching an installed app is one lookup and one intent; sending it through a language model
 * made a two-second command take eight and end in a question instead of an app.
 *
 * The name is matched against the apps actually installed, not against a list written here: the
 * recogniser says `chrom` for Chrome and `the Bibleible` for Bible, so the comparison is fuzzy and
 * the decision is explicit. A confident match launches, a plausible one is confirmed by voice, and
 * no match asks which app was meant. A wrong app is worse than a question.
 *
 * Launching does not need the accessibility service — only tapping *inside* another app does.
 */
class OpenAppSkill(private val phone: PhoneController) : Skill {

    override val name: String = "open_app"

    override val patterns: List<UtterancePattern> = listOf(
        // "start" and "run" are deliberately absent: they are verbs of operation ("run the
        // stopwatch"), not naming an app, and the phone agent is what acts on a screen. Opening
        // the Clock app is half of that request.
        UtterancePattern("open {app:text}"),
        UtterancePattern("launch {app:text}"),
        UtterancePattern("打开{app:text}"),
        UtterancePattern("启动{app:text}"),
        UtterancePattern("运行{app:text}"),
    )

    // Exact "open X" is handled by the grammar; the model should reach for `phone_use`, which can
    // keep going after the app is open.
    override val exposeToLlm: Boolean = false

    override val schema: ToolSchema = ToolSchema(
        description = "Open an installed app by its display name, for example Discord or Maps.",
        parameters = listOf(
            "app" to ToolParameter(type = "string", description = "The app's name as shown on the phone."),
        ),
    )

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        val heard = args.text("app")?.trim()?.removePrefix("the ")?.trim().orEmpty()

        // "open the camera and take a photo" matches this template, with the whole second clause
        // inside the app slot. Half-doing it is worse than handing the turn to the phone agent.
        if (looksCompound(heard)) return SkillResult.NotMine

        if (heard.isEmpty()) {
            return SkillResult.Ask(ctx.phrases.whichApp(args.utterance)) { answer ->
                resolve(answer, ctx, mayAsk = false)
            }
        }
        return resolve(heard, ctx, mayAsk = true)
    }

    /** What to do with the name as heard, before any speaking happens. */
    internal sealed interface Decision {
        data class Launch(val match: AppNameMatcher.Match) : Decision
        data class Confirm(val match: AppNameMatcher.Match, val alternatives: List<String>) : Decision
        data object Unknown : Decision
    }

    internal fun decide(heard: String): Decision {
        val ranked = AppNameMatcher.rank(heard, phone.installedApps())
        val top = ranked.firstOrNull() ?: return Decision.Unknown
        if (top.score < AppNameMatcher.ASK_SCORE) return Decision.Unknown
        if (top.score >= AppNameMatcher.CONFIDENT_SCORE) return Decision.Launch(top)
        // Only offer a second name when it is genuinely close; otherwise the question becomes
        // "KOReader or IKEA", which is noise. Two packages can also share a label (KOReader ships
        // a Play and an F-Droid build), so labels are de-duplicated.
        val alternatives = ranked
            .filter { it.score >= top.score - 0.08 }
            .map { it.candidate.label }
            .distinct()
            .take(2)
        return Decision.Confirm(top, alternatives)
    }

    private fun resolve(heard: String, ctx: SkillContext, mayAsk: Boolean): SkillResult {
        return when (val decision = decide(heard)) {
            is Decision.Launch -> launch(decision.match, ctx)

            is Decision.Confirm -> {
                if (!mayAsk) {
                    launch(decision.match, ctx)
                } else {
                    val choices = decision.alternatives.joinToString(" or ")
                    SkillResult.Ask(ctx.phrases.didYouMean(heard, choices)) { answer ->
                        if (isAffirmative(answer)) {
                            launch(decision.match, ctx)
                        } else {
                            resolve(answer, ctx, mayAsk = false)
                        }
                    }
                }
            }

            Decision.Unknown -> {
                // "打开备忘录，新建一条笔记" is not a request to open an app called "备忘录 新建
                // 一条笔记": the grammar matched the opening verb and swallowed the rest. If what
                // was captured is a sentence rather than a name, hand the whole thing back to the
                // router so the phone agent can carry it out, instead of asking which app was
                // meant.
                if (mayAsk && looksLikeSentence(heard)) return SkillResult.NotMine

                if (mayAsk) {
                    SkillResult.Ask(ctx.phrases.whichApp(heard)) { answer ->
                        resolve(answer, ctx, mayAsk = false)
                    }
                } else {
                    SkillResult.Failed(ctx.phrases.appNotFound(heard))
                }
            }
        }
    }

    private fun launch(match: AppNameMatcher.Match, ctx: SkillContext): SkillResult =
        if (phone.launch(match.candidate.packageName)) {
            SkillResult.Spoken(ctx.phrases.openingApp(match.candidate.label))
        } else {
            SkillResult.Failed(ctx.phrases.appNotFound(match.candidate.label))
        }

    private fun looksCompound(heard: String): Boolean {
        val lower = " ${heard.lowercase()} "
        return COMPOUND.any { it in lower } || heard.split(' ').size > 4 ||
            looksLikeSentence(heard)
    }

    /**
     * True when the captured text is a request rather than a name.
     *
     * The recogniser writes no punctuation, so a compound sentence arrives as one string: "备忘录
     * 新建一条笔记 内容写 明天买牛奶". An app label is short; anything with a second verb in it, or
     * more than two words and no confident match, is the user asking for work to be done.
     */
    private fun looksLikeSentence(heard: String): Boolean {
        if (heard.split(' ').size > 2) return true
        return REQUEST_WORDS.any { it in heard }
    }

    private val REQUEST_WORDS = listOf(
        "新建", "创建", "添加", "写", "发送", "搜索", "查找", "播放", "设置", "修改",
        "删除", "查看", "然后", "并且", "帮我", "一下", "里面", "内容",
    )

    private fun isAffirmative(answer: String): Boolean =
        answer.split(' ').firstOrNull() in AFFIRMATIVE || AFFIRMATIVE.any { answer.startsWith("$it ") }

    private companion object {
        val COMPOUND = listOf(" then ", " and ", " and then ", "然后", "再", "接着")

        val AFFIRMATIVE = setOf(
            "yes", "yeah", "yep", "yup", "ok", "okay", "sure", "correct",
            "是", "是的", "对", "对的", "嗯", "好", "好的",
        )
    }
}
