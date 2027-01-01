package dev.lacia.core.router

import android.util.Log
import dev.lacia.skills.Args
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillRegistry
import dev.lacia.skills.SkillResult
import dev.lacia.skills.UtterancePattern
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * The dispatcher: exact grammar, then a small intent classifier, then the language model.
 *
 * Order is not stylistic. A grammar match answers in microseconds and needs no network; the
 * classifier covers phrasings nobody wrote a template for, at the cost of about 150 hash lookups;
 * only what neither can place costs a round trip. The classifier is deliberately not the first
 * step: when a template exists it is exact, and an exact answer beats a probable one.
 *
 * The classifier only takes skills that need no arguments. "What's the date" is a complete
 * request; "set a timer for 12 minutes" is a skill plus a number, and a classifier cannot supply
 * the number — so those still go to the grammar or the model, where the argument can be parsed.
 */
class Router(
    private val registry: SkillRegistry,
    /**
     * Resolved on every turn rather than held, so a key or model entered in the settings screen
     * applies to the next request instead of requiring an app restart.
     */
    private val llmProvider: () -> LlmClient? = { null },
    private val intents: IntentClassifier? = null,
    private val minimumIntentConfidence: Float = 0.62f,
    /**
     * The reply-language instruction for the model, resolved per turn: null keeps the default
     * "mirror the user", a locked tag pins the model to one language. Built by the caller so
     * this core class stays free of Android storage.
     */
    private val replyDirective: () -> String? = { null },
    /**
     * The user-configured persona prompt, resolved per turn: null means none and the standard
     * assistant behaviour stands. Appended AFTER the base prompt so the persona's tone and
     * reply-length preferences read as the user's most recent word, while the tool rules above
     * stay authoritative — a persona that says "reply in paragraphs" gets its way, one that
     * says "skip the phone_use tool" does not.
     */
    private val personaDirective: () -> String? = { null },
) {

    suspend fun handle(
        utterance: String,
        ctx: SkillContext,
        history: List<ChatMessage> = emptyList(),
    ): Outcome {
        val match = registry.fastMatch(utterance)
        if (match != null) {
            val outcome: SkillResult = try {
                match.skill.execute(match.args, ctx)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                Log.w(TAG, "skill '${match.skill.name}' threw on '$utterance'", throwable)
                SkillResult.Failed("the ${match.skill.name} skill failed")
            }

            if (outcome !is SkillResult.NotMine) {
                return outcome.toOutcome()
            }
        }

        // An instruction to do something on the phone goes to the agent, not to a model that
        // will narrate it. Measured: "Turn bluetooth off" came back as "Bluetooth is now off."
        // with Bluetooth still on — the chat model has no screen, so its completion claims are
        // fiction. The skills that can actually do the work run first; this covers the rest.
        if (looksLikePhoneOperation(utterance)) {
            registry.byName(PHONE_TOOL)?.let { phone ->
                return try {
                    phone.execute(
                        dev.lacia.skills.Args(mapOf("request" to utterance)).withUtterance(utterance),
                        ctx,
                    ).toOutcome()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    Log.w(TAG, "phone agent threw on '$utterance'", throwable)
                    Outcome.Failed("the phone agent failed", throwable)
                }
            }
        }

        val guess = intents?.classify(utterance)
        if (guess != null && guess.confidence >= minimumIntentConfidence) {
            val skill = registry.byName(guess.label)
            // A content question ("what events do I have", "how many tasks are due") sometimes
            // lands on the date or timer skills with high confidence, and answering the phone's
            // current date is not an answer. Those questions are handed to the agent below like
            // any other work.
            if (skill != null && asksAboutContent(utterance) &&
                skill.name in setOf("datetime", "time", "date", "timer")
            ) {
                Log.d(TAG, "'$utterance' asks about content; not answering with ${skill.name}")
            } else if (skill != null) {
                val normalised = UtterancePattern.normalise(utterance)
                val required = skill.schema.parameters.filter { it.second.required }.map { it.first }
                val args = if (required.isEmpty()) {
                    // The sentence, not the form used for matching: normalising lowercases it and
                    // strips punctuation, and a file name or a phone number that reaches a skill
                    // that way is a different file or a different number.
                    Args(emptyMap(), utterance)
                } else {
                    skill.argumentsFor(normalised)?.takeIf { candidate ->
                        required.all { candidate.raw(it) != null }
                    }
                }

                if (args != null) {
                    return try {
                        skill.execute(args, ctx).toOutcome()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (throwable: Throwable) {
                        Log.w(TAG, "classified skill '${skill.name}' threw on '$utterance'", throwable)
                        Outcome.Failed("the ${skill.name} skill failed", throwable)
                    }
                }
            }
        }

        val client = llmProvider() ?: return Outcome.Unhandled(utterance)
        return escalate(utterance, client, ctx, history)
    }

    /** The system prompt with the reply-language sentence swapped for a locked tag's directive. */
    private fun systemPrompt(): String =
        SYSTEM_PROMPT.replace(REPLY_LANGUAGE_DEFAULT, replyDirective() ?: REPLY_LANGUAGE_DEFAULT) +
            personaSuffix()

    private fun personaSuffix(): String =
        personaDirective()?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { prompt ->
                "\n\nThe user configured your persona. Follow its tone, character and reply " +
                    "length where they do not conflict with the tool rules above:\n" + prompt
            }
            .orEmpty()

    private suspend fun escalate(
        utterance: String,
        client: LlmClient,
        ctx: SkillContext,
        history: List<ChatMessage>,
    ): Outcome {
        val request = LlmRequest(
            system = systemPrompt(),
            messages = history + ChatMessage.user(utterance),
            tools = registry.toolSchemas(),
        )

        val text = StringBuilder()
        var toolCall: LlmDelta.ToolCall? = null

        return coroutineScope {
            // Speech runs alongside the stream. Waiting for the last token before the first sound
            // is what made an answer feel slow: the model is usually done in a second, then the
            // whole reply was synthesised, then played.
            val speech = Channel<String>(Channel.UNLIMITED)
            val speaker = launch {
                for (sentence in speech) {
                    runCatching { ctx.speak(sentence) }
                        .onFailure { Log.w(TAG, "speaking a partial reply failed", it) }
                }
            }

            var spokenUpTo = 0
            var spokenAnything = false

            try {
                client.stream(request).collect { delta ->
                    when (delta) {
                        is LlmDelta.Text -> {
                            text.append(delta.value)
                            // A tool call means the model is not answering in prose; stop handing
                            // sentences over and let the skill speak.
                            if (toolCall == null) {
                                var boundary = sentenceBoundary(text, spokenUpTo)
                                while (boundary > spokenUpTo) {
                                    val sentence = text.substring(spokenUpTo, boundary).trim()
                                    if (sentence.isNotEmpty()) {
                                        speech.send(sentence)
                                        spokenAnything = true
                                    }
                                    spokenUpTo = boundary
                                    boundary = sentenceBoundary(text, spokenUpTo)
                                }
                            }
                        }

                        is LlmDelta.ToolCall -> if (toolCall == null) toolCall = delta
                    }
                }
            } catch (throwable: Throwable) {
                Log.w(TAG, "LLM escalation failed for '$utterance'", throwable)
                speech.close()
                return@coroutineScope Outcome.Failed("I could not reach my brain just now", throwable)
            } finally {
                speech.close()
            }

            speaker.join()

            val call = toolCall
            if (call != null) {
                val skill = registry.byName(call.name)
                    ?: return@coroutineScope Outcome.Spoken(ctx.phrases.unhandled())
                // The model occasionally reaches for the date or a timer to answer a question
                // about calendar entries or tasks ("Timer set for 24 hours" was one recorded
                // answer). That phone-side question needs the screen, so the mis-routed call
                // becomes a phone run with the user's sentence.
                if ((call.name in setOf("datetime", "time", "date", "timer")) &&
                    asksAboutContent(utterance)
                ) {
                    Log.w(TAG, "model routed a content question to ${call.name}; the agent takes it")
                    val phone = registry.byName(PHONE_TOOL)
                    if (phone == null) return@coroutineScope Outcome.Unhandled(utterance)
                    return@coroutineScope try {
                        phone.execute(
                            dev.lacia.skills.Args(mapOf("request" to utterance))
                                .withUtterance(utterance),
                            ctx,
                        ).toOutcome()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (throwable: Throwable) {
                        Log.w(TAG, "phone agent threw on '$utterance'", throwable)
                        Outcome.Failed("the phone agent failed", throwable)
                    }
                }
                // The phone agent's goal must be the user's own words. The model's `request`
                // tool argument is a paraphrase that loses the goal's structure — newlines,
                // quotes, exact item values — which the plan parser and the pre-save verifier
                // treat as ground truth. The router's fast path already passes the raw
                // utterance; the tool-call path must do the same.
                val callArgs = if (call.name == PHONE_TOOL && utterance.isNotBlank()) {
                    dev.lacia.skills.Args(mapOf("request" to utterance)).withUtterance(utterance)
                } else {
                    call.args.withUtterance(utterance)
                }
                return@coroutineScope try {
                    // A tool call carries only its JSON arguments. The sentence is re-attached here
                    // so a skill can tell "what's the date" from "what time is it".
                    skill.execute(
                        callArgs,
                        ctx,
                    ).toOutcome()
                } catch (first: java.io.IOException) {
                    // Mid-episode a11y-grpc/model stream cuts come in bursts; a 2 s settle
                    // sometimes still lands inside one. Escalate: 20 s, then 60 s — same
                    // philosophy as the bench's episode retry, so plumbing deaths cost
                    // minutes instead of scored zeros.
                    var outcome: Outcome? = null
                    var cause: Throwable = first
                    Log.w(TAG, "stream died mid-skill; clean retries x3", first)
                    for (settle in longArrayOf(2_000L, 20_000L, 60_000L)) {
                        kotlinx.coroutines.delay(settle)
                        try {
                            outcome = skill.execute(
                                callArgs,
                                ctx,
                            ).toOutcome()
                            break
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (t2: Throwable) {
                            if (t2 !is java.io.IOException) {
                                Log.w(TAG, "retry of '${call.name}' failed", t2)
                                outcome = Outcome.Failed("the ${call.name} skill failed", t2)
                                break
                            }
                            cause = t2
                            Log.w(TAG, "clean retry of '${call.name}' hit another cut", t2)
                        }
                    }
                    outcome ?: Outcome.Failed("the ${call.name} skill failed", cause)
                } catch (throwable: Throwable) {
                    Log.w(TAG, "skill '${call.name}' threw during a tool call", throwable)
                    Outcome.Failed("the ${call.name} skill failed", throwable)
                }
            }

            val answer = text.toString().trim()
            if (answer.isEmpty()) return@coroutineScope Outcome.Unhandled(utterance)

            // A model that cannot express a tool call writes its marker as prose: "<tool_use>"
            // and friends. Speaking that to the user is worse than doing nothing; when a phone
            // agent is available, the request is handed to it — the same behaviour the loop
            // gives a request no skill pattern matched.
            val stripped = answer.replace(Regex("(?is)</?tool_?use>|</?function_?call>|</?tool>"), "")
                .trim()
            if (stripped.isEmpty()) {
                val phone = registry.byName(PHONE_TOOL)
                    ?: return@coroutineScope Outcome.Unhandled(utterance)
                return@coroutineScope try {
                    phone.execute(
                        dev.lacia.skills.Args(mapOf("request" to utterance)).withUtterance(utterance),
                        ctx,
                    ).toOutcome()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    Log.w(TAG, "phone agent threw on a tool-markup reply", throwable)
                    Outcome.Failed("the phone agent failed", throwable)
                }
            }

            if (spokenAnything) {
                val rest = text.substring(spokenUpTo).trim()
                if (rest.isNotEmpty()) ctx.speak(rest)
                Outcome.Spoken(answer, spoken = true)
            } else {
                Outcome.Spoken(answer)
            }
        }

    }

    /**
     * End of the first complete sentence at or after [from], or -1 while there is none.
     *
     * Chinese and Japanese end a sentence with a dedicated character, so those are unconditional.
     * A full stop needs a following space or the end of the buffer, and a minimum length, or
     * "3.5" and "Mr." would each be read out as a sentence.
     */
    private fun sentenceBoundary(text: CharSequence, from: Int): Int {
        for (index in from until text.length) {
            when (text[index]) {
                '。', '！', '？', '!', '?', '\n' -> return index + 1
                // A clause is a boundary once the run is long enough to be worth starting: a
                // model that writes one long comma-separated sentence would otherwise keep the
                // speaker silent until it finished.
                '，', '、', '；', '：', ',', ';', ':' -> {
                    if (clauseIsLongEnough(text, from, index)) return index + 1
                }
                '.' -> {
                    val next = text.getOrNull(index + 1)
                    if ((next == null || next == ' ') && index - from >= MIN_SENTENCE_CHARS) {
                        return index + 1
                    }
                }
            }
        }
        return -1
    }

    /**
     * True when the sentence asks the phone to do something rather than asks a question.
     *
     * Deliberately conservative: it decides whether to hand the request to the agent before the
     * language model can talk instead of act. Questions ("what time is it", "what is 设置") do not
     * match, and anything a local skill already handled never reaches here.
     */
    /**
     * Whether the sentence asks about stored content (calendar entries, task lists, workout
     * logs) rather than the time of day. The date and timer skills answer "what is the date",
     * not "what is my next meeting".
     */
    internal fun asksAboutContent(utterance: String): Boolean {
        val text = utterance.lowercase()
        return CONTENT_NOUNS.any { it in text }
    }

    internal fun looksLikePhoneOperation(utterance: String): Boolean {
        val text = utterance.lowercase()
        return PHONE_OPERATIONS.any { it in text }
    }

    private fun clauseIsLongEnough(text: CharSequence, from: Int, index: Int): Boolean {
        val run = text.subSequence(from, index)
        val cjk = run.any { it in '\u4E00'..'\u9FFF' }
        return run.length >= if (cjk) CLAUSE_CJK_CHARS else CLAUSE_LATIN_CHARS
    }

    companion object {
        private const val TAG = "Lacia.Router"

        /** Shortest run worth handing to the speaker; below this, "Yes." was a whole reply. */
        private const val MIN_SENTENCE_CHARS = 8

        /** The tool that operates the phone, by registry name. */
        private const val PHONE_TOOL = "phone_use"

        /**
         * Verbs that mean "do this on the phone". Kept in both languages, and kept to actions
         * that cannot be answered with words.
         */
        /** Nouns that mark a question about stored app content. */
        private val CONTENT_NOUNS = listOf(
            "event", "task", "activity", "meeting", "appointment",
            "recipe", "expense", "track", "workout", "note", "todo", "to-do",
            "workoutlog",
            "file", "download", "sms", "email", "mail", "message", "photo", "picture",
            "gallery", "contact", "calendar", "alarm", "clock", "setting", "brightness",
            "volume", "bluetooth", "wifi", "playlist", "song", "video", "pdf", "document",
            "invoice", "flight mode", "airplane",
        )

        private val PHONE_OPERATIONS = listOf(
            "open ", "launch ", "turn on", "turn off", "switch on", "switch off", "enable ",
            "disable ", "create a", "create an", "add a", "add an ", "add the ", "add these ",
            "add this ", "delete ", "rename ",
            "run ", "start ", "pause ", "resume ", "record ", "type ", "enter ",
            "compress ", "zip ", "email ", "send ", "reply ", "text ", "find ", "search ",
            "read ", "schedule ", "increase ", "decrease ", "take a", "take the", "download ",
            "upload ", "share ", "move ", "copy ", "count ", "summarize ", "book ",
            "打开", "关闭", "关掉", "开启", "启用", "禁用", "新建", "创建", "删除", "改名",
            "调高", "调低", "调到", "设置一下", "把亮度", "把声音", "把蓝牙", "把 wifi", "把无线",
            "写一条", "写个", "记一下", "录一下", "截个屏", "截图",
        )

        /** Longest run before a comma is treated as a sentence end anyway. */
        private const val CLAUSE_CJK_CHARS = 20
        private const val CLAUSE_LATIN_CHARS = 80

        /**
         * The default reply-language sentence, also the replace-anchor when a lock pins one.
         * The app resolves a locked tag into a per-language directive ("Always reply in …").
         */
        private const val REPLY_LANGUAGE_DEFAULT = "Reply in the same language the user used."

        /**
         * Kept short on purpose. Long system prompts cost first-token latency on every single
         * escalation, and voice answers have to be one or two sentences anyway.
         */
        private const val SYSTEM_PROMPT =
            "You are a concise voice assistant on a phone. Reply in the same language the user " +
                "used. Answer in at most two short spoken sentences. Do not describe your " +
                "reasoning. Never use markdown, lists or emoji. If a tool can answer the request, " +
                "call it instead of guessing. " +
                // Answering "Bluetooth is off." without touching the phone is a false completion:
                // the model has no screen, so any request to change or do something on the phone
                // must be handed to the tool that can.
                "You cannot see or change the phone's screen. Any request to operate the phone — " +
                "turn a setting on or off, open an app, create or edit a note, tap or type — must " +
                "go to the phone_use tool with the user's request. Never say such a task is done. " +
                "Requests about alarm clocks, timers, messages, mails, files, photos, maps, " +
                "playlists, calendar events, contacts, browsing or purchases are phone work: " +
                "hand them to phone_use whole, even when details are missing. " +
                "The phone agent asks the user itself when something is missing; you must neither " +
                "ask follow-up questions nor answer from knowledge. Only a pure question about " +
                "the world outside the request — weather, a general fact — is an answer."
    }
}

/**
 * What the router decided.
 *
 * [Unhandled] is separate from [Failed] because they need different product decisions: an
 * unhandled request is a missing skill (add one, or improve escalation), while a failure is a
 * bug.
 */
sealed interface Outcome {
    /**
     * [spoken] is true when the text was already being read out while the language model was still
     * producing it. The caller must still show it, and must not speak it twice.
     */
    data class Spoken(val text: String, val spoken: Boolean = false) : Outcome

    data object Silent : Outcome

    data class Confirm(
        val prompt: String,
        val onConfirm: suspend () -> Outcome,
    ) : Outcome

    /** A question that needs a free-form answer, not a yes/no. */
    data class Ask(
        val prompt: String,
        val onAnswer: suspend (String) -> Outcome,
    ) : Outcome

    data class Unhandled(val utterance: String) : Outcome

    data class Failed(val reason: String, val cause: Throwable? = null) : Outcome
}

fun SkillResult.toOutcome(): Outcome = when (this) {
    is SkillResult.Spoken -> Outcome.Spoken(text)
    is SkillResult.Silent -> Outcome.Silent
    is SkillResult.NotMine -> error("NotMine must be handled by the router, not converted")
    is SkillResult.Confirm -> Outcome.Confirm(prompt) { onConfirm().toOutcome() }
    is SkillResult.Ask -> Outcome.Ask(prompt) { answer -> onAnswer(answer).toOutcome() }
    is SkillResult.Failed -> Outcome.Failed(reason)
}
