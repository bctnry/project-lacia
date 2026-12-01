package dev.lacia.skills

/**
 * The list of things the assistant can do, indexed two ways: by utterance (fast path) and by
 * name (LLM tool calls).
 *
 * Order of the input list is the order of precedence. Put narrow skills first: a "play" pattern
 * on the music skill will happily swallow "play a timer"? It will not, but a broad
 * `{text:text}` catch-all will, so do not write one.
 */
class SkillRegistry(
    val skills: List<Skill>,
) {

    data class FastMatch(
        val skill: Skill,
        val args: Args,
        val pattern: UtterancePattern,
    )

    /** Returns the first pattern that matches, or null so the caller can escalate to the LLM. */
    fun fastMatch(utterance: String): FastMatch? {
        for (skill in skills) {
            for (pattern in skill.patterns) {
                val args = pattern.match(utterance) ?: continue
                return FastMatch(skill, args, pattern)
            }
        }
        return null
    }

    fun byName(name: String): Skill? = skills.firstOrNull { it.name == name }

    /** Name/schema pairs for the model, excluding skills that opt out of the tool list. */
    fun toolSchemas(): List<Pair<String, ToolSchema>> =
        skills.filter { it.exposeToLlm }.map { it.name to it.schema }

    /** Every utterance template, for the debug screen and for manual regression checks. */
    fun describe(): String = buildString {
        skills.forEach { skill ->
            append(skill.name).append(": ")
            append(skill.patterns.joinToString(", ") { it.template })
            append('\n')
        }
    }
}
