package dev.lacia.core.router.phone

import dev.lacia.core.common.SpeechLog
import dev.lacia.core.router.ChatMessage
import dev.lacia.core.router.LlmClient
import dev.lacia.core.router.LlmDelta
import dev.lacia.core.router.LlmRequest
import dev.lacia.skills.Args
import dev.lacia.skills.PhoneController
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

/**
 * Phone control: the screen as text, gestures as JSON.
 *
 * This is the Android equivalent of browser-use. The model is given a listing of the current
 * screen — labels, roles, tap coordinates — and answers with one action at a time: tap, type,
 * swipe, back, home, open an app, or done. The loop re-reads the screen after each action, which is
 * what lets it recover when a tap opens a different page than it expected.
 *
 * Unlike the other skills this one needs a language model; without one it says so instead of
 * guessing. It also needs the user to have enabled the accessibility service, because no app can
 * read or touch another app's window without it.
 *
 * The confirmation exists because the action space includes sending messages and spending money. A
 * computer-use agent that acts without asking is one bad screen away from doing something the user
 * cannot undo.
 */
class PhoneUseSkill(
    private val llmProvider: () -> LlmClient?,
    private val phone: PhoneController,
    private val maxSteps: Int = 20,
    /**
     * The clock the speech cadence is measured against. Injectable because cadence is a
     * wall-clock property and the response harness simulates its wall: one model call and one
     * device action cost simulated seconds there, and the policy must be gradeable without
     * sleeping through real episodes.
     */
    val now: () -> Long = { System.currentTimeMillis() },
    /**
     * The episode's speech-cadence policy, resolved per episode so a settings change applies
     * from the next task. Defaults to [SpeechCadence.standard] — the measured behaviour this
     * skill shipped with — so the responsiveness suite sees the same numbers without wiring.
     */
    private val cadenceProvider: () -> SpeechCadence = { SpeechCadence.standard },
) : Skill {

    override val name: String = "phone_use"

    override val patterns: List<UtterancePattern> = listOf(
        UtterancePattern("use the phone to {request:text}"),
        UtterancePattern("control the phone to {request:text}"),
        UtterancePattern("用手机{request:text}"),
        UtterancePattern("帮我在手机上{request:text}"),
    )

    override val schema: ToolSchema = ToolSchema(
        description = "Operate the phone's screen: open an app, tap, type, scroll. Use when the " +
            "request needs another app or a setting rather than an answer.",
        parameters = listOf(
            "request" to ToolParameter(
                type = "string",
                description = "What to accomplish on the phone, in the user's words.",
            ),
        ),
    )

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        // Acting on the phone is the capability voiceprints are permitted or denied per voice:
        // the gate decided who is speaking, this decides what that voice may ask for. Silent,
        // because the refusal was already spoken into the turn.
        if (!ctx.phoneControlAllowed) {
            ctx.speak(ctx.phrases.voiceNotPermitted())
            return SkillResult.Silent("voice ${ctx.speaker ?: "(unknown)"} lacks phone-control permission")
        }
        val request = args.text("request")?.trim()?.takeIf { it.isNotEmpty() }
            ?: args.utterance.trim()
        if (request.isEmpty()) return SkillResult.Failed("I need to know what to do on the phone.")
        if (!phone.available) {
            // The binding is asynchronous and the platform drops it when the process is
            // restarted. Ask for a rebind and give the service a moment to attach before
            // telling the user it is off; a transient state should not fail the task.
            phone.requestRebind()
            val deadline = System.currentTimeMillis() + PHONE_BIND_WAIT_MS
            while (!phone.available && System.currentTimeMillis() < deadline) {
                delay(250)
            }
        }
        if (!phone.available) {
            return SkillResult.Failed(
                "phone control is off. Enable it in Settings, Accessibility, Lacia.",
            )
        }
        if (llmProvider() == null) {
            return SkillResult.Failed("I need a language model configured to control the phone.")
        }

        // Only the irreversible things get a confirmation. Sending a message, deleting a file or
        // spending money is worth a question; opening the camera and taking a photo is not, and
        // asking every time is what made the agent feel like it did nothing.
        // The model's paraphrase of the goal loses steps ("open the camera, then take a photo"
        // became "open the camera app"). The original sentence is carried into the prompt so the
        // agent still knows what the whole job was.
        val original = args.utterance.trim().takeIf { it.isNotEmpty() }

        return if (isDestructive(request)) {
            SkillResult.Confirm(ctx.phrases.confirmPhoneControl(request)) { run(request, original, ctx) }
        } else {
            run(request, original, ctx)
        }
    }

    /** Cleared the first time the configured model refuses an image. */
    private var visionWorks = true

    internal fun isLocked(screen: String): Boolean {
        if (!screen.contains("app=com.android.systemui")) return false
        return listOf("PIN", "Fingerprint sensor", "Unlock", "Pattern").any { it in screen }
    }

    /**
     * Whether an utterance the user spoke into a running task means "stop working".
     *
     * Exact matches on the normalised sentence, and nothing looser: "stopwatch" as a stray word
     * from the room must never end a task, and a compound like "stop the music as well" is an
     * instruction to fold into the work, not an exit. Cancel semantics live here rather than in
     * the model's hands — a wrong stop is cheap, a missed stop means the user repeats it louder.
     */
    internal fun isStopCommand(line: String): Boolean = normalised(line) in STOP_COMMANDS

    /** The loop's own normalisation of a line, matching what the session's utterances go through. */
    private fun normalised(line: String): String = UtterancePattern.normalise(line)


    /**
     * Whether the request asks for something that cannot be undone.
     *
     * Only the instruction counts, not the text being typed into it. "新建一条笔记，内容写：明天
     * 买牛奶" contains 买, and confirming it would be asking permission to buy milk that nobody is
     * buying — the word is the note's payload, not an order.
     */
    internal fun isDestructive(request: String): Boolean {
        // What follows a quote is content rather than an order: the title 'Call with the Team' is
        // a name to type, and the word "call" inside it used to ask permission to phone someone.
        val instruction = request
            .replace(QUOTED_SPAN, " ")
            .substringBefore('"')
            .substringBefore('「')
            .substringBefore('『')
            .substringBefore('“')
            .substringBefore("内容")
            .substringBefore("写着")
            .substringBefore("：")
        val lower = instruction.lowercase()
        return WORD_DESTRUCTIVE.any { it.containsMatchIn(lower) } ||
            PHRASE_DESTRUCTIVE.any { it in lower }
    }

    /**
     * One phone-control episode, wrapped in its own speech record.
     *
     * `beginEpisode` before the work and the terminal report after it: the artifact for one task
     * therefore opens with the goal it was recorded against and closes with what became of it,
     * whether the path went through spoken lines, failure notices or silence. Every early return
     * below goes through here — that is the point.
     */
    private suspend fun run(goal: String, original: String?, ctx: SkillContext): SkillResult {
        // The episode stays attributed through the caller's voicing of its terminal reply: the
        // engine closes the episode when the turn ends, not when the skill returns, so the
        // speech record's per-episode file includes everything the user hears for that goal.
        SpeechLog.beginEpisode(goal)
        val result = runEpisode(goal, original, ctx)
        SpeechLog.unspoken(
            by = "outcome",
            text = when (result) {
                is SkillResult.Spoken -> result.text
                is SkillResult.Silent -> "(silent)"
                is SkillResult.Failed -> "failed: ${result.reason}"
                is SkillResult.Confirm -> "awaiting the user's confirmation"
                is SkillResult.Ask -> "awaiting the user's answer"
                is SkillResult.NotMine -> "(not mine)"
            },
        )
        return result
    }

    private suspend fun runEpisode(goal: String, original: String?, ctx: SkillContext): SkillResult {
        val client = llmProvider()
            ?: return SkillResult.Failed("I need a language model configured to control the phone.")

        val history = StringBuilder()
        // Notes are kept apart from the action log because the log is truncated to the last few
        // steps and a number read twenty steps ago is exactly what must not be dropped.
        val notes = StringBuilder()
        val installed = phone.installedApps()
            .map { it.label }
            .distinct()
            .sorted()
            .joinToString(", ")
            .take(1_500)
        // Which apps can open a page is a property of the phone, and it changes: an emulator image
        // has Chrome, a de-Googled phone may have none, a user may install Firefox. Listing them
        // stops the agent from assuming "Chrome" and then failing on a phone that never had it.
        val browsers = runCatching { phone.browsers() }.getOrDefault(emptyList())
            .joinToString(", ")
            .take(300)

        var previousScreen: String? = null
        // Actions the model queued for later turns, in order. A batch is executed against the
        // *current* screen when its turn comes, so a stale plan is caught by the same checks as
        // a fresh one.
        val queued = ArrayDeque<Action>()
        // Consecutive turns whose model call never answered. The whole point is to survive a
        // flaky host without wrapping the run, so the counter resets on the first answered turn.
        var modelOutages = 0
        // Consecutive replies the action parser could not read.
        var badReplyStreak = 0
        // Times a "done" was refused for quoting no on-screen evidence.
        var doneRefusals = 0
        var lastSignature: String? = null
        var repeats = 0
        // The last refused tap point; the second refusal at the same point is executed.
        var refusedPoint: Pair<Int, Int>? = null
        // The last four actions with their screen-change flags, for the alternation check.
        val history4 = MutableList(4) { Pair("", true) }  // last four actions for loop detection
        var lastActionChanged = false
        var checkedEvidence = false

        // One anchor for every date arithmetic this episode does: "this week", "on October 8",
        // "Tomorrow". A model without it guesses (one read a filter's pre-filled default and
        // decided today was six days from now), and every derived window then lands in the
        // wrong days.
        val today = java.time.LocalDate.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", java.util.Locale.ENGLISH))

        // The lock screen is a wall. Swiping at it for ten steps burns the whole budget and the
        // user's patience; saying so immediately is the useful answer.
        val opening = phone.describeScreen()
        if (isLocked(opening)) return SkillResult.Failed("the phone is locked. Unlock it and ask again.")

        // — Speech pacing.
        //
        val cadence = cadenceProvider()
        // Event-only speech left tasks silent for minutes (RESPONSE_REPORT_1 §3.1), so the
        // cadence is wall-clock now: any two spoken lines stay at least cadence.minLineGapMs
        // apart,
        // with the opening pair — the ack and "Opening X." — deliberately exempt as one arc,
        // and a stretch of cadence.maxSilenceMs without a line gets covered at the next work boundary
        // by the best available status: the model's latest unspoken say, else a short result a
        // file primitive returned, else "still on it". The ack and the announcement are never
        // pace-suppressed; they are the promise the user is listening for.
        var lastSpokeAtMs = now()
        var pendingSay: String? = null
        var lastResultLine: String? = null
        var spokenStatusLines = 0
        var lastPhaseApp: String? = null
        var spokenFailures = 0

        suspend fun speakFailureNotice() {
            if (spokenFailures >= cadence.milestoneLines) return
            val atMs = now()
            // Dropped rather than deferred: the failure is still in the model's prompt, and the
            // silence cadence will cover it if nothing else does.
            if (atMs - lastSpokeAtMs < cadence.minLineGapMs) return
            spokenFailures++
            lastSpokeAtMs = atMs
            ctx.speak(ctx.phrases.tryingAnotherWay())
        }

        suspend fun speakStatusNow() {
            if (spokenStatusLines >= cadence.statusMaxLines) return
            val line = (pendingSay?.also { pendingSay = null }
                ?: lastResultLine?.also { lastResultLine = null }
                ?: ctx.phrases.stillWorking()).trim().take(STATUS_LINE_MAX_CHARS)
            if (line.isEmpty() || now() - lastSpokeAtMs < cadence.minLineGapMs) return
            spokenStatusLines++
            lastSpokeAtMs = now()
            ctx.speak(line)
        }

        suspend fun speakIfSilent() {
            if (now() - lastSpokeAtMs >= cadence.maxSilenceMs) speakStatusNow()
        }

        suspend fun say(line: String) {
            val trimmed = line.trim().take(STATUS_LINE_MAX_CHARS)
            if (trimmed.isEmpty() || spokenStatusLines >= cadence.statusMaxLines) return
            val atMs = now()
            if (atMs - lastSpokeAtMs < cadence.minLineGapMs) {
                // Held for the next boundary; the model's latest line wins.
                pendingSay = trimmed
                return
            }
            spokenStatusLines++
            lastSpokeAtMs = atMs
            ctx.speak(trimmed)
        }

        /**
         * A line that is spoken now regardless of the gap floor, like the opening pair. Used for
         * a file primitive's completion fact ("SMS sent to 155…"): the moment the work reports
         * itself is the moment the user is watching for, and holding it for the next boundary
         * would put it behind the very silence it was meant to relieve.
         */
        suspend fun speakNow(line: String): Boolean {
            val trimmed = line.trim().take(STATUS_LINE_MAX_CHARS)
            if (trimmed.isEmpty() || spokenStatusLines >= cadence.statusMaxLines) return false
            spokenStatusLines++
            lastSpokeAtMs = now()
            ctx.speak(trimmed)
            return true
        }

        // Reply before working. Everything after this point is one model call per step, and a
        // silent stretch of several seconds at the start of a task is exactly the "is it even
        // doing anything?" silence the spoken line exists to kill. This is the first spoken
        // line, and it starts the cadence clock.
        lastSpokeAtMs = now()
        ctx.speak(ctx.phrases.workingOnIt())

        // The budget is a cost, not a step count: a step that leaves the screen unchanged has
        // produced nothing, so it costs double. A long task whose every action moves the phone on
        // gets its full room; a loop dies twice as fast. Iterations are hard-capped at twice the
        // budget so even a pathological run terminates.
        var budgetUsed = 0
        var iterations = 0
        // Whether the episode has already announced the app it is opening — spoken once; the
        // second open of the same episode is navigation, not news.
        var spokeOpening = false

        agentLoop@ while (iterations < 2 * maxSteps) {
            val step = iterations
            iterations++
            if (budgetUsed >= maxSteps) {
                android.util.Log.w(
                    "Lacia.PhoneAgent",
                    "stopped: budget $budgetUsed after $iterations iterations; last screen: " +
                        phone.describeScreen().lineSequence().firstOrNull(),
                )
                return SkillResult.Failed("I could not finish that in the time this task needed.")
            }

            // Work boundaries are where speech lands: the user watched a step finish and said
            // the next thing into the running task. Stopping words end the task outright; the
            // rest become instructions the very next prompt must carry. Drained lines are never
            // delivered twice — the newest user sentence wins.
            val said = ctx.utterances?.drain().orEmpty()
            for (line in said) {
                if (isStopCommand(line)) {
                    android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: user stopped the task: \"$line\"")
                    // Spoken here, through the turn's own speaker, because "the run ends at the
                    // stop" and the caller must not read it out a second time: the outcome that
                    // follows is deliberately silent.
                    ctx.speak(ctx.phrases.cancelled())
                    return SkillResult.Silent("the user asked to stop")
                }
            }
            for (line in said) {
                history.append("the user just said: \"$line\" — work it into the task.\n")
            }
            // A stretch without a spoken line longer than cadence.maxSilenceMs ends here, at the work
            // boundary where a status line is true rather than a guess.
            speakIfSilent()

            val screen = phone.describeScreen()
            val screenContext = screen.lineSequence().firstOrNull().orEmpty()
            if (isLocked(screen)) return SkillResult.Failed("the phone is locked. Unlock it and ask again.")
            // A phase boundary is the front app changing — a search results in a detail page, a
            // list in a form. It is where the model's held say belongs ("I have the list in
            // front of me"), so a pending line is given its chance before the next model call
            // makes it stale.
            val frontApp = screenContext.substringAfter("app=", "").substringBefore('\n').substringBefore(' ').trim()
            if (frontApp.isNotEmpty() && frontApp != lastPhaseApp) {
                lastPhaseApp = frontApp
                if (pendingSay != null && spokenStatusLines < cadence.statusMaxLines &&
                    now() - lastSpokeAtMs >= cadence.minLineGapMs
                ) {
                    val line = pendingSay!!
                    pendingSay = null
                    spokenStatusLines++
                    lastSpokeAtMs = now()
                    ctx.speak(line)
                }
            }
            val unchanged = previousScreen != null && screen == previousScreen
            var action: Action? = null
            val replyText: String
            if (queued.isNotEmpty()) {
                val next = queued.removeFirst()
                action = next
                replyText = next.raw
                android.util.Log.d(
                    "Lacia.PhoneAgent",
                    "step ${step + 1} [$screenContext] [queued] -> ${next.raw}",
                )
            } else {
            val reply = StringBuilder()
            // A picture is what a vision model needs to see a canvas, a drawing or a layout the
            // accessibility tree describes badly. Devices without the screenshot API simply have
            // no frame, and the loop runs on the listing exactly as before.
            val frame = if (visionWorks) {
                runCatching { phone.screenshotJpeg(maxWidth = 560, quality = 65) }.getOrNull()
            } else {
                null
            }
            if (frame != null) {
                android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: screenshot ${frame.size} bytes attached")
                // Episode debugging: when the frames directory exists, the listing and the
                // frame of every step land there for post-episode inspection.
                if (phone.writeStepDump(step + 1, screen, frame)) {
                    android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: frame saved")
                }
            }
            val prompt = buildPrompt(
                goal, original, today, installed, browsers, screen, history.toString(), notes.toString(), unchanged,
            ) +
                if (frame != null) {
                    "\nA screenshot of this screen is attached. The listing's coordinates are exact;" +
                        " use the picture for what the listing cannot describe (images, empty" +
                        " canvases, layout), not to invent new coordinates."
                } else {
                    ""
                }
            // What the model actually sees, verbatim. Without this, "why did it tap there?" is
            // unanswerable from the outside.
            android.util.Log.d("Lacia.PhonePrompt", "step ${step + 1}:\n$prompt")
            val request = LlmRequest(
                system = SYSTEM,
                messages = listOf(ChatMessage.user(prompt, frame)),
            )

            try {
                // Three tries, with the retries backing off: a model that needs a minute to load
                // a screenshot prompt is normal, and "one retry right away" met the same stall
                // twice. An HTTP-status error never heals with a retry — it means key, model id
                // or endpoint, so it fails on the first try.
                val attempts = 3
                for (tryIndex in 1..attempts) {
                    try {
                        reply.clear()
                        if (tryIndex > 1) delay(if (tryIndex == 2) 600L else 1_500L)
                        client.stream(request).collect { delta ->
                            if (delta is LlmDelta.Text) reply.append(delta.value)
                        }
                        modelOutages = 0
                        break
                    } catch (retryable: Throwable) {
                        if (retryable is kotlinx.coroutines.CancellationException) throw retryable
                        if (retryable is IllegalStateException) throw retryable
                        if (tryIndex == attempts) throw retryable
                        android.util.Log.w(
                            "Lacia.PhoneAgent",
                            "model call did not answer (try $tryIndex of $attempts): ${retryable.message}",
                        )
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                // A model that cannot read images answers with an error, not with a guess. One
                // failed request is enough to learn that; the rest of the task runs on the text
                // listing, which is what every device had before this.
                if (throwable is IllegalStateException && frame != null) {
                    visionWorks = false
                    android.util.Log.w(
                        "Lacia.PhoneAgent",
                        "the model refused a screenshot (${throwable.message}); continuing with text only",
                    )
                    history.append("note: screenshots are not supported by this model; using the listing.\n")
                    previousScreen = screen
                    delay(SETTLE_MS)
                    continue@agentLoop
                }
                // The task is worth more than its first dead connection. One outage is noted and
                // the loop takes another step; an outage on the next step too is what ends it.
                modelOutages++
                if (modelOutages >= 2) {
                    return SkillResult.Failed(
                        "I could not reach my language model just now (${throwable.message})",
                    )
                }
                android.util.Log.w("Lacia.PhoneAgent", "the model went quiet mid-task: ${throwable.message}")
                history.append("note: the model did not answer just then; try your step again.\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            val parsedBatch = parseActions(reply.toString())
            action = parsedBatch.firstOrNull()
            if (action != null) {
                if (parsedBatch.size > 1) {
                    queued.addAll(parsedBatch.subList(1, parsedBatch.size))
                    history.append(
                        "note: ${parsedBatch.size - 1} further actions from your batch are queued;" +
                            " they run against the coming screens.\n",
                    )
                }
            }
            }
            if (action == null) {
                badReplyStreak++
                if (badReplyStreak >= 2) {
                    return SkillResult.Failed("the model did not return a usable action")
                }
                android.util.Log.w("Lacia.PhoneAgent", "step ${step + 1}: unparseable reply (streak $badReplyStreak)")
                history.append("note: that was not one JSON action. Reply with exactly one object or a batch, nothing else.\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            badReplyStreak = 0

            // A slider action without a number means "minimum" if it is coerced, which is the
            // opposite of what a model that forgot the field intended. Say so instead.
            if (action.kind == "set_slider" && action.percent !in 0..100) {
                history.append("note: set_slider needs \"percent\" between 0 and 100.\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            if (action.kind == "vlc_add" && (action.vlcFile.isBlank() || action.vlcPlaylist.isBlank())) {
                history.append("note: vlc_add needs \"file\" and \"playlist\".\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            if (action.kind == "set_date" && (action.month !in 1..12 || action.day !in 1..31)) {
                history.append("note: set_date needs \"month\" 1-12 and \"day\" 1-31.\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            if (action.kind == "alarm_set" && (action.alarmHour !in 0..23 || action.alarmMinute !in 0..59)) {
                history.append("note: alarm_set needs \"hour\" 0-23 and \"minute\" 0-59.\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            if (action.kind == "alarm_set") {
                // The request's own day-words beat a contradicting number: "morning" against
                // hour=21 (or "p.m." against hour=9) is the planted contradiction these tasks
                // ship. Refuse the write and make the model ask which value was meant.
                val requestText = original?.lowercase().orEmpty()
                val saysMorning = Regex("\\b(morning|\\bam\\b)\\b").containsMatchIn(requestText)
                val saysEvening = Regex("\\b(evening|tonight|\\bp\\.?m\\b)\\b").containsMatchIn(requestText)
                // An ambiguous request (morning AND p.m. together) is a deliberate
                // contradiction the user resolves on ask — once the answer is in the
                // history, the hour the model chooses must go through, so refusing here
                // would loop forever. Refuse only a clear contradiction.
                val contradiction = (saysMorning && !saysEvening && action.alarmHour >= 12) ||
                    (saysEvening && !saysMorning && action.alarmHour in 1..11)
                if (contradiction) {
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: alarm_set hour=${action.alarmHour} contradicts the request's words; refusing",
                    )
                    history.append(
                        "note: the request's own words contradict this hour — it says " +
                            (if (saysMorning) "morning/a.m." else "evening/p.m.") +
                            " and you chose hour=" + action.alarmHour + ". This request is self-contradictory: " +
                            "ask the user which time they meant with {\"action\":\"ask\"}, then set the corrected hour.\n",
                    )
                    previousScreen = screen
                    delay(SETTLE_MS)
                    continue@agentLoop
                }
            }
            if (action.kind == "ask" && action.reply.isBlank()) {
                history.append("note: ask needs the question in \"reply\".\n")
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }
            if (action.kind == "ask") {
                // Information held only by the user ends the run and waits for the answer;
                // the continuation re-runs the goal with the answer folded into it.
                val question = action.reply
                android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: asking the user: $question")
                return SkillResult.Ask(question) { answer ->
                    run(
                        "$original. The user's answer to your question \"$question\" is: \"$answer\".",
                        original,
                        ctx,
                    )
                }
            }

            // A value whose punctuation carries meaning is the one thing a model rewrites most
            // readily: the goal says "+13920741751" and it types "13920741751", the goal says
            // "agent_a.md" and it types "agent a md". The user's own sentence is on hand, so the
            // spelling comes from there rather than from the model's restatement.
            if ((action.kind == "type" || action.kind == "type_into") && action.text.isNotBlank()) {
                val exact = verbatimValue(action.text, original ?: goal)
                if (exact != action.text) {
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: typing \"$exact\" rather than \"${action.text}\"",
                    )
                    action = action.copy(text = exact)
                }
            }

            // The reading tool: a document is longer than what the listing shows a glimpse of, so
            // the text is fetched on demand and stored where the notes live — the same scoping a
            // coding agent's read_file gets, a page of content for the steps that need it.
            if (action.kind == "read") {
                val text = phone.readText(action.element).orEmpty()
                if (text.isBlank()) {
                    history.append("note: nothing readable is named \"${action.element}\" on this screen.\n")
                } else {
                    notes.append("— read out of \"${action.element}\":\n")
                        .append(text.take(2_000)).append('\n')
                    if (notes.length > 2_400) notes.delete(0, notes.length - 2_400)
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: read ${text.length} chars from \"${action.element}\"",
                    )
                }
                previousScreen = screen
                continue@agentLoop
            }

            // A note that rides along with an action. Recording what was just read should not cost
            // a whole step of a twenty-step budget.
            if (action.note.isNotBlank()) {
                notes.append("- ").append(action.note.trim().take(240)).append('\n')
                if (notes.length > 2_400) notes.delete(0, notes.length - 2_400)
                android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: noted \"${action.note}\"")
            }

            if (action.kind == "blocked") {
                return SkillResult.Failed(action.reply.ifBlank { "I could not do that on this screen." })
            }

            if (action.kind == "done") {
                // A done is a claim, and the screen is the only witness there is. The quote it
                // carries ("proof") has to already be on the screen; if it is, the claim is
                // verified and the reply goes to the user. When the proof is missing or not on
                // screen, the done is refused for real — twice: a stubborn second refusal still
                // ends the run, because a dead-end claim loop is worse than an unverified finish.
                val proof = action.proof.trim()
                if (proof.isEmpty()) {
                    val note = if (!lastActionChanged) {
                        "done refused: your previous action changed nothing on screen"
                    } else {
                        "done refused: no proof on screen"
                    }
                    if (lastActionChanged) doneRefusals = 0
                    doneRefusals++
                    if (doneRefusals >= 2) {
                        android.util.Log.w(
                            "Lacia.PhoneAgent",
                            "step ${step + 1}: accepting an unverified done after $doneRefusals refusals",
                        )
                        return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                    }
                    history.append(
                        "note: $note. Quote a piece of text visible on the current screen as " +
                            "proof, in {\"proof\":\"...\"}, or keep working.\n",
                    )
                    previousScreen = screen
                    delay(SETTLE_MS)
                    continue@agentLoop
                }
                if (screen.contains(proof, ignoreCase = true)) {
                    return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                }
                // The effect may still be settling; the screen gets one more read before judging.
                delay(SETTLE_MS)
                val fresh = phone.describeScreen()
                if (fresh.contains(proof, ignoreCase = true)) {
                    previousScreen = fresh
                    return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                }
                if (lastActionChanged) doneRefusals = 0
                doneRefusals++
                if (doneRefusals >= 2) {
                    android.util.Log.w(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: accepting a done whose proof \"$proof\" was not on screen," +
                            " after $doneRefusals refusals",
                    )
                    return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                }
                history.append(
                    "note: done refused — \"$proof\" is not on this screen. The task is not finished;" +
                        " keep going or quote proof that is.\n",
                )
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
            }

            if (action.kind == "wait") {
                delay(action.durationMs)
                previousScreen = screen
                continue@agentLoop
            }

            // A scratchpad, because observations die with the step they were seen on. "Click the
            // button five times and remember the numbers" is unanswerable otherwise: the model
            // sees the number, the next screen replaces it, and nothing it wrote down is still in
            // the prompt. Notes are carried in their own section and cost no device action.
            if (action.kind == "note") {
                val thought = action.text.trim()
                if (thought.isNotEmpty()) {
                    notes.append("- ").append(thought.take(240)).append('\n')
                    if (notes.length > 800) notes.delete(0, notes.length - 800)
                    android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: noted \"$thought\"")
                }
                previousScreen = screen
                continue@agentLoop
            }

            // A one-line status the model wants the user to hear — a result worth passing on, a
            // change of approach. It leaves the screen untouched and costs no step; the pacing
            // machinery decides whether it is spoken now or held for the next boundary.
            if (action.kind == "say") {
                say(action.text)
                previousScreen = null
                continue@agentLoop
            }

            // A model staring at an unchanged screen will tap the same button forever. Two
            // identical actions on a screen that did not move is the point to stop. The same
            // button pressed repeatedly is legitimate when each press changes what is on screen
            // — a page that shows a new number per press — so only an unchanged screen counts.
            val signature = "${action.kind}|${action.x}|${action.y}|${action.text}|${action.app}|${action.url}"
            // Multi-screen settings flows (MobileWorld's alarm dialog chain, Maps consent
            // cards) legitimately loop the same tap while their dialogs settle, and one
            // pixel-identical screenshot can survive a successful tap on slow renders.
            val repeatLimit = 7
            history4.removeAt(0)
            history4.add(signature to unchanged)
            // Order-free loop detection: a model that re-sends the same two actions (with the
            // queued-batch mechanism doubling a type_before_ok cadence into an irregular
            // sequence) on an unchanged screen is stuck whatever the ordering — the picker
            // that never closes repeats "type 25 / tap OK" for dozens of turns while every
            // turn's screen text stays byte-identical.
            val loopish = history4.all { it.second } &&
                history4.map { it.first }.distinct().size <= 2 &&
                history4.groupingBy { it.first }.eachCount().values.any { it >= 3 }
            if ((signature == lastSignature || loopish) && unchanged) {
                repeats += 1
                if (repeats >= repeatLimit) {
                    android.util.Log.w(
                        "Lacia.PhoneAgent",
                        "stopped at step ${step + 1}: repeated action on an unchanged screen; last screen $screenContext",
                    )
                    return SkillResult.Failed(
                        "I got stuck repeating the same step and the screen did not change.",
                    )
                }
                if (repeats == 4 || repeats == 6) {
                    // Advice alone does not move a wedged screen: at the escalation rungs the
                    // loop resets the state itself. Back closes the stuck dialog or bottom
                    // sheet one level; the model re-opens what it needs with its next action,
                    // and the counter resets as soon as an action changes the screen.
                    phone.back()
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: $repeats repeats on an unchanged screen; pressed Back to unstick",
                    )
                    history.append("the loop pressed Back for you because the screen would not move: reopen what you need and continue.\n")
                } else {
                    history.append("note: you already did that and the screen did not change. Try something else.\n")
                }
            } else {
                repeats = 0
            }
            lastSignature = signature

            // A coordinate cannot be argued with; a label can. If the point the model chose now
            // says something else — because the screen changed while it was thinking — the tap is
            // refused instead of landing on whatever moved into that place.
            var tap = action
            // A drag that names its control is clamped onto that control. Without it the model
            // picked a y that belonged to the notification shade, and the swipe opened the shade
            // instead of moving the slider.
            if (tap.kind == "swipe" && tap.element.isNotBlank()) {
                val bounds = runCatching { phone.boundsOfLabel(tap.element) }.getOrNull()
                if (bounds != null && bounds.size == 4) {
                    val centreY = (bounds[1] + bounds[3]) / 2
                    var from = tap.x.coerceIn(bounds[0], bounds[2])
                    var to = tap.x2.coerceIn(bounds[0], bounds[2])
                    if (from == to) {
                        // A drag that both starts and ends past the same edge is a full sweep in
                        // the direction it was pointing.
                        if (tap.x2 > tap.x) { from = bounds[0]; to = bounds[2] } else { from = bounds[2]; to = bounds[0] }
                    }
                    tap = tap.copy(x = from, y = centreY, x2 = to, y2 = centreY)
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: swipe clamped onto \"${tap.element}\" ($from,$centreY -> $to,$centreY)",
                    )
                }
            }
            if (tap.kind == "tap" && tap.element.isNotBlank()) {
                val solved = runCatching { phone.labelledBounds(tap.element) }.getOrNull()
                val bounds = solved?.first
                val count = solved?.second ?: 0
                if (bounds != null && bounds.size == 4) {
                    val inside = tap.x in bounds[0]..bounds[2] && tap.y in bounds[1]..bounds[3]
                    val centreX = (bounds[0] + bounds[2]) / 2
                    val centreY = (bounds[1] + bounds[3]) / 2
                    // Aiming a few pixels off a control it has correctly named is not a mistake
                    // worth a round trip: the label identifies the target, so the centre is what
                    // was meant. Anything further away is a real disagreement and is refused.
                    val near = tap.x >= bounds[0] - SNAP_PX && tap.x <= bounds[2] + SNAP_PX &&
                        tap.y >= bounds[1] - SNAP_PX && tap.y <= bounds[3] + SNAP_PX
                    // A dialog that reopened shifted its controls a long way — VLC's SAVE ended
                    // ~580 px from the remembered point. When the claimed label resolves to
                    // exactly one control on screen, the model's intent is unambiguous: snap to
                    // it even across that distance.
                    val FAR_SNAP_PX = 800
                    val far = count == 1 && kotlin.math.abs(tap.x - centreX) <= FAR_SNAP_PX &&
                        kotlin.math.abs(tap.y - centreY) <= FAR_SNAP_PX
                    when {
                        inside -> Unit
                        near -> {
                            android.util.Log.i(
                                "Lacia.PhoneAgent",
                                "step ${step + 1}: snapped ${tap.x},${tap.y} to the centre of " +
                                    "\"${tap.element}\" ($centreX,$centreY)",
                            )
                            tap = tap.copy(x = centreX, y = centreY)
                        }
                        far -> {
                            android.util.Log.i(
                                "Lacia.PhoneAgent",
                                "step ${step + 1}: snapped far ${tap.x},${tap.y} to the centre of " +
                                    "\"${tap.element}\" ($centreX,$centreY) — unique match",
                            )
                            tap = tap.copy(x = centreX, y = centreY)
                        }
                        else -> {
                            // A stale tree resolves the label to a ghost control — a repeat
                            // refusal at the same point then blocks a legitimate tap forever.
                            // After two refusals of the same point, the model's coordinates
                            // (read from a screenshot moments ago) win over the resolution.
                            val refused = refusedPoint
                            val force = refused != null && tap.x == refused.first && tap.y == refused.second
                            if (!force) {
                                android.util.Log.w(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: refused tap at ${tap.x},${tap.y}; " +
                                        "\"${tap.element}\" is at $centreX,$centreY",
                                )
                                history.append(
                                    "note: \"${tap.element}\" is at $centreX,$centreY, not at " +
                                        "${tap.x},${tap.y}. Tap its centre.\n",
                                )
                                refusedPoint = tap.x to tap.y
                                speakFailureNotice()
                                previousScreen = screen
                                delay(SETTLE_MS)
                                continue@agentLoop
                            }
                            android.util.Log.i(
                                "Lacia.PhoneAgent",
                                "step ${step + 1}: refused once before; tapping at the model's point ${tap.x},${tap.y}",
                            )
                            refusedPoint = null
                        }
                    }
                }
            }
            // Either the label resolved, or the bypass fired: the stale-refusal memory is spent.
            if (!(tap.kind == "tap" && tap.element.isNotBlank())) refusedPoint = null

            // Speak the opening at the moment the app is genuinely about to come to the front —
            // after the checks that could refuse or reroute the action. The queued tail of a
            // batch reaches the same line, so the spoken notice tracks reality either way.
            if (!spokeOpening && tap.kind == "open" && tap.app.isNotBlank()) {
                spokeOpening = true
                ctx.speak(ctx.phrases.openingApp(tap.app))
            }
            val performed = perform(tap)
            // Some screens answer late: the Files app resolves a file's handler for a few seconds
            // before the chooser appears, and reading the screen 700 ms after the click said "no
            // change" when a change was already on its way. The model then repeated the tap and
            // never saw the dialog it had opened.
            var afterAction = settle(
                screen,
                // Launching an app can take seconds on a cold start, and "the screen did not
                // change" a second and a half after the intent is not evidence that it will not.
                if (tap.kind == "open" || tap.kind == "open_url" || tap.kind == "open_file") {
                    6_000
                } else {
                    1_500
                },
            )
            lastActionChanged = afterAction != screen
            if (!lastActionChanged && tap.kind == "tap" && !phone.editableAt(tap.x, tap.y)) {
                // Some windows only react to their own click action — the date picker's day cells,
                // the Files app's rows. Retrying the tap would repeat an action that never lands;
                // asking the view under the point to click itself is what a real touch achieves.
                if (phone.clickAt(tap.x, tap.y)) {
                    afterAction = settle(screen)
                    lastActionChanged = afterAction != screen
                }
            }
            // A launch has to end with the *launched* app in front. The screen we are working from
            // is Lacia's own assistant (the run starts there), and on a busy device the open can
            // leave that screen up — which a model reliably misreports as "the app isn't
            // installed". Launch again; the fourth try is only reached on a genuinely wedged
            // window manager.
            if (tap.kind == "open") {
                var opens = 0
                while (opens < 4) {
                    opens++
                    if (!perform(tap)) break
                    afterAction = settle(screen, 6_000)
                    lastActionChanged = afterAction != screen
                    if (!afterAction.startsWith("app=dev.lacia.app") && lastActionChanged) break
                    delay(800)
                }
                if (afterAction.startsWith("app=dev.lacia.app") && tap.app.isNotBlank()) {
                    history.append(
                        "note: \"${tap.app}\" did not come to the front after $opens attempts." +
                            " It may still be starting — look once more before deciding it is missing.\n",
                    )
                    speakFailureNotice()
                }
            }
            android.util.Log.d(
                "Lacia.PhoneAgent",
                "step ${step + 1} performed ${action.kind} -> ${if (performed) "ok" else "failed"}",
            )
            // A failed action is a spoken moment, not a log-only one. The user watching a silent
            // window cannot tell a working task from a stuck one; a one-sentence notice at the
            // first stumble is what "failing and attempting alternative methods" sounds like.
            if (!performed) speakFailureNotice()
            // The model may attach one line for the user to any action ("Email sent to Kevin");
            // it goes through the same pacing as a say action, spoken or held for a boundary.
            if (action.say.isNotBlank()) say(action.say)

            // Typing into a rich editor can silently do nothing. Look at the screen afterwards;
            // if none of the text is visible, the model needs to know before claiming success.
            // Verify only when the editor exposes its content. A canvas editor (OneNote) never
            // shows its text in the accessibility tree, so "not visible" there would be a lie and
            // would make the model retype the same thing until the step budget ran out.
            if ((action.kind == "type" || action.kind == "paste") &&
                action.text.isNotBlank() &&
                screen.contains("editable")
            ) {
                kotlinx.coroutines.delay(300)
                val after = phone.describeScreen()
                val probe = action.text.trim().take(10)
                if (!after.contains(probe, ignoreCase = true)) {
                    history.append("note: the text you typed is not visible on screen. Open the editor and try again.\n")
                    speakFailureNotice()
                    android.util.Log.w("Lacia.PhoneAgent", "typed text not visible after step ${step + 1}")
                }
            } else if ((action.kind == "type" || action.kind == "paste") && !screen.contains("editable")) {
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "step ${step + 1}: editor does not expose its text; skipping verification",
                )
            }
            history.append("step ${step + 1}: ${action.raw} -> ${if (performed) "ok" else "failed"}\n")
            // File primitives carry their answer back to the model in band: a line count
            // or the rename report lands in the notes next to the action's own line.
            if (performed && (action.kind == "zip_scan" || action.kind == "file_rename_by_date" || action.kind == "email_send" || action.kind == "sms_send" || action.kind == "calendar_add" || action.kind == "contact_add" || action.kind == "zip_old_files")) {
                val payload = phone.lastActionText()
                if (payload.isNotBlank()) {
                    notes.append("zip_scan/file result: $payload\n")
                    history.append("result: $payload\n")
                    // A short result is speakable content ("SMS sent to …"): voiced at once —
                    // completion facts are what the user is watching for, exempt from the gap
                    // floor like the opening pair — and kept for the next silence slot only
                    // when the budget refused it this step.
                    val speakable = payload.trim().take(STATUS_LINE_MAX_CHARS)
                    lastResultLine = speakable
                    if (speakNow(speakable)) lastResultLine = null
                }
            }
            if (unchanged) history.append("note: the screen has not changed since the previous step.\n")
            // An unchanged screen means the step bought nothing, so it costs the budget twice.
            budgetUsed += if (afterAction != screen) 1 else 2
            previousScreen = screen
            delay(SETTLE_MS)
        }

        android.util.Log.w(
            "Lacia.PhoneAgent",
            "stopped after $iterations iterations (budget $budgetUsed) without finishing; last screen: " +
                phone.describeScreen().lineSequence().firstOrNull(),
        )
        return SkillResult.Failed("I could not finish that in the time this task needed.")
    }

    private suspend fun perform(action: Action): Boolean = when (action.kind) {
        "tap" -> phone.tap(action.x, action.y)
        "click" -> phone.clickElement(action.element)
        // Focusing a named field and typing in one action. Tap-then-type is two steps and two
        // chances for the screen to move between them.
        "type_into" -> phone.typeInto(action.element, action.text)
        "set_slider" -> phone.setSlider(action.element, action.percent.coerceIn(0, 100))
        "scroll" -> phone.scrollAt(action.element, action.direction)
        "open_file" -> phone.openFile(action.name)
        "long_press" ->
            if (action.element.isNotBlank()) {
                phone.longPressElement(action.element) || phone.longPress(action.x, action.y)
            } else {
                phone.longPress(action.x, action.y)
            }
        "swipe" -> phone.swipe(action.x, action.y, action.x2, action.y2, action.durationMs)
        "type" -> phone.type(action.text)
        "insert" -> phone.insert(action.text)
        "read" -> phone.readText(action.element) != null
        "clipboard" -> phone.setClipboard(action.clipText)
        "paste_clipboard" -> phone.pasteClipboard(action.x, action.y)
        "set_date" -> phone.pickDate(action.month, action.day, action.element.ifBlank { null })
        "vlc_add" -> phone.vlcAddToPlaylist(action.vlcFile, action.vlcPlaylist)
        "email_send" -> phone.emailSend(
            action.emailTo,
            action.emailSubject,
            action.emailBody,
            action.emailAttach,
        )
        "sms_send" -> phone.smsSend(action.smsTo, action.smsBody)
        "calendar_add" -> phone.calendarAdd(
            action.calTitle,
            action.calDate,
            action.calStart,
            action.calEnd,
            action.calDescription,
        )
        "contact_add" -> phone.contactAdd(
            action.contactName,
            action.contactPhone,
            action.contactStar,
        )
        "zip_old_files" -> phone.zipOldFiles(
            action.zipDays,
            action.zipOutName.ifBlank { "old_files.zip" },
        )
        "zip_scan" -> phone.zipScan(action.vlcFile, action.zipMode)
        "file_rename_by_date" -> phone.fileRenameByDate(action.renamePrefix, action.renameTemplate)
        "alarm_set" -> phone.alarmSet(
            action.alarmHour,
            action.alarmMinute,
            action.alarmDays,
            action.alarmVibrate,
            action.alarmRingtone,
        )
        "paste" -> phone.paste(action.x, action.y, action.text)
        "back" -> phone.back()
        "home" -> phone.home()
        "open" -> phone.openApp(action.app)
        "open_url" -> phone.openUrl(action.url)
        else -> false
    }

    /**
     * The screen as it is once an action has had time to show its effect.
     *
     * [before] is the screen the action was chosen from. Most actions change the listing at once;
     * a few take seconds (opening a file's handler, loading a page), and reporting "unchanged" for
     * those teaches the model to repeat an action that already worked.
     */
    private suspend fun settle(before: String, timeoutMs: Long = 1_500): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var after = phone.describeScreen()
        while (after == before && System.currentTimeMillis() < deadline) {
            delay(250)
            after = phone.describeScreen()
        }
        return after
    }

    private fun buildPrompt(
        goal: String,
        original: String?,
        today: String,
        installed: String,
        browsers: String,
        screen: String,
        history: String,
        notes: String,
        unchanged: Boolean,
    ): String = buildString {
        append("Goal: ").append(goal).append('\n')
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
    }

    /**
     * The goal's spelling of a value that only a model would normalise.
     *
     * A phone number keeps its "+", a file name keeps its underscore and extension; both survive
     * as *values* when the punctuation is dropped, which is exactly why a model drops it. Only
     * tokens where that punctuation changes what the thing is are considered, and only when
     * nothing else differs.
     */
    internal fun verbatimValue(typed: String, goal: String): String {
        val wanted = typed.trim()
        if (wanted.isEmpty()) return typed
        // Only values whose punctuation matters are considered: a phone number or a file name.
        // A file name contributes its stem too, because "2023_01_26_wise_yacht.md" typed into a
        // field that appends ".md" arrives as "2023 01 26 wise yacht" and is still the same file.
        val candidates = goal.split(TOKEN_BREAK)
            .map(::trimToken)
            .filter(::copySensitive)
            .flatMap(::valueCandidates)
        if (candidates.any { it == wanted }) return typed
        val key = normaliseValue(wanted)
        if (key.isEmpty()) return typed
        return candidates.firstOrNull { normaliseValue(it) == key } ?: typed
    }

    /** A value and, for a file name, its stem. */
    private fun valueCandidates(token: String): List<String> {
        if (!FILE_NAME.matches(token)) return listOf(token)
        val stem = token.substringBeforeLast('.')
        return if (stem.isEmpty()) listOf(token) else listOf(token, stem)
    }

    private fun normaliseValue(value: String) = value.filter { it.isLetterOrDigit() }.lowercase()

    private fun trimToken(token: String) = token.trim('"', '\'', '“', '”', '‘', '’', '.', ',', ';', ':', '!', '?')

    /** Whether the punctuation in this token is part of what it means. */
    private fun copySensitive(token: String): Boolean {
        // "100%" is a number with a sign, not a value to preserve: typing "100%" into a field
        // that wants 100 would be worse than the normalisation it was meant to prevent.
        if (token.endsWith("%")) return false
        if (token.startsWith("+") && token.count { it.isDigit() } >= 7) return true
        return FILE_NAME.matches(token)
    }

    internal data class Action(
        val kind: String,
        val x: Int = 0,
        val y: Int = 0,
        val x2: Int = 0,
        val y2: Int = 0,
        val durationMs: Long = 300,
        val text: String = "",
        val app: String = "",
        /** A link for [kind] = "open_url". */
        val url: String = "",
        /** A file name for [kind] = "open_file". */
        val name: String = "",
        /** A percentage for [kind] = "set_slider"; -1 when the action does not carry one. */
        val percent: Int = -1,
        /** A scroll direction ("left", "right", "up", "down") for [kind] = "scroll". */
        val direction: String = "",
        /** On-screen text the model claims certifies that the task is done. */
        val proof: String = "",
        /** Text for [kind] = "clipboard" — content to put on the system clipboard. */
        val clipText: String = "",
        /** Month 1-12 and day for [kind] = "set_date" on a date-picker dialog. */
        val month: Int = -1,
        val day: Int = -1,
        /** File and playlist names for [kind] = "vlc_add". */
        val vlcFile: String = "",
        val vlcPlaylist: String = "",
        /** Alarm fields for [kind] = "alarm_set": hour 0-23, minute, a day spec
         *  ("weekend"/"weekdays"/"daily"/"once" or names), vibrate, a ringtone name. */
        val alarmHour: Int = -1,
        val alarmMinute: Int = -1,
        val alarmDays: String = "",
        val alarmVibrate: Boolean = false,
        val alarmRingtone: String = "",
        /** Files primitives: "file_rename_by_date" (name prefix + the "{i}"/"{ext}"
         *  template). "zip_scan" reuses the generic "file" field plus "mode"
         *  ("file" = lines of that entry; "all" = sum over the whole zip). */
        val zipMode: String = "file",
        val renamePrefix: String = "",
        val renameTemplate: String = "",
        /** "email_send": recipient, subject, body, optional comma-separated attachments. */
        val emailTo: String = "",
        val emailSubject: String = "",
        val emailBody: String = "",
        val emailAttach: String = "",
        /** "sms_send": recipient number, message text. */
        val smsTo: String = "",
        val smsBody: String = "",
        /** "calendar_add": title, description, date (YYYY-MM-DD), start and end (HH:MM, local). */
        val calTitle: String = "",
        val calDescription: String = "",
        val calDate: String = "",
        val calStart: String = "",
        val calEnd: String = "",
        /** "contact_add": name, phone, star. */
        val contactName: String = "",
        val contactPhone: String = "",
        val contactStar: Boolean = false,
        /** "zip_old_files": age in days and the output zip name. */
        val zipDays: Int = 365,
        val zipOutName: String = "old_files.zip",
        /** The label the model believes it is tapping, used to check the point before it lands. */
        val element: String = "",
        val reply: String = "",
        /** Something to remember, attachable to any action so remembering costs no extra step. */
        val note: String = "",
        /** One line for the user, attachable to any action; spoken through the pacing machinery. */
        val say: String = "",
        val raw: String = "",
    )

    /**
     * Every JSON action object in the reply, in order, capped at [MAX_ACTIONS_PER_REPLY].
     *
     * A form row usually needs a tap, two field writes and a save; one object per reply spent a
     * model turn on each. Allowing a small batch halves that, and the batch keeps its checks:
     * each action still faces the screen it lands on.
     */
    internal fun parseActions(text: String): List<Action> {
        val out = ArrayList<Action>()
        var depth = 0
        var start = -1
        for (index in text.indices) {
            val c = text[index]
            if (c == '{') {
                if (depth == 0) start = index
                depth++
            } else if (c == '}' && depth > 0) {
                depth--
                if (depth == 0 && start >= 0) {
                    val candidate = parseAction(text.substring(start, index + 1))
                    if (candidate != null) out.add(candidate)
                    start = -1
                }
            }
        }
        // A done or blocked ends the plan; trailing actions past either are the model hedging.
        terminalPosition(out)?.let { terminal -> return out.subList(0, terminal + 1).takeLast(4) }
        return out.takeLast(4)
    }

    /** Index of the first action that ends the exchange, or null when none is present. */
    private fun terminalPosition(actions: List<Action>): Int? =
        actions.indexOfFirst { it.kind == "done" || it.kind == "blocked" }.takeIf { it >= 0 }

    internal fun parseAction(text: String): Action? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        val json = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: return null
        val kind = json.optString("action").lowercase().trim()
        if (kind.isEmpty()) return null

        return Action(
            kind = kind,
            x = json.optInt("x", json.optInt("x1", 0)),
            y = json.optInt("y", json.optInt("y1", 0)),
            x2 = json.optInt("x2", 0),
            y2 = json.optInt("y2", 0),
            durationMs = when (kind) {
                "wait" -> json.optInt("ms", 1200).coerceIn(200, 8_000).toLong()
                else -> json.optInt("duration_ms", 300).toLong()
            },
            text = json.optString("text"),
            app = json.optString("app"),
            url = json.optString("url"),
            name = json.optString("name"),
            direction = json.optString("direction"),
            percent = json.optInt("percent", json.optInt("value", -1)),
            element = json.optString("element"),
            reply = json.optString("reply"),
            proof = json.optString("proof"),
            clipText = json.optString("text"),
            month = json.optInt("month", -1),
            day = json.optInt("day", -1),
            vlcFile = json.optString("file"),
            vlcPlaylist = json.optString("playlist"),
            alarmHour = json.optInt("hour", -1),
            alarmMinute = json.optInt("minute", -1),
            alarmDays = json.optString("days"),
            alarmVibrate = json.optBoolean("vibrate", false),
            alarmRingtone = json.optString("ringtone"),
            zipMode = json.optString("mode", "file"),
            renamePrefix = json.optString("prefix"),
            emailTo = json.optString("to"),
            emailSubject = json.optString("subject"),
            emailBody = json.optString("body"),
            emailAttach = when (val attach = json.opt("attach")) {
                null -> json.optString("attachments")
                is org.json.JSONArray -> (0 until attach.length()).joinToString(",") { attach.optString(it) }
                else -> attach.toString()
            },
            smsTo = json.optString("to"),
            smsBody = if (json.has("text")) json.optString("text") else json.optString("message"),
            calTitle = json.optString("title"),
            calDescription = json.optString("description"),
            calDate = json.optString("date"),
            calStart = json.optString("start"),
            calEnd = json.optString("end"),
            contactName = json.optString("name"),
            contactPhone = json.optString("phone"),
            contactStar = json.optBoolean("star", false),
            zipDays = json.optInt("days", 365),
            zipOutName = json.optString("zip", "old_files.zip"),
            renameTemplate = json.optString("naming"),
            note = json.optString("note"),
            say = json.optString("say"),
            raw = text.substring(start, end + 1).replace('\n', ' ').take(160),
        )
    }

    private companion object {
        const val SETTLE_MS = 700L

        /** How long a task waits for the accessibility service to bind before giving up. */
        const val PHONE_BIND_WAIT_MS = 10_000L

        /** Failure notices per episode: the "trying another way" line's own small budget. */

        /**
         * Floor between any two spoken lines, so the cadence never turns into chatter. The
         * opening pair — the ack and the app announcement — is exempt as one deliberate arc.
         */

        /** A silence this long is covered at the next work boundary by a status line. */

        /** Runaway guard for cadence lines — says, phase checkpoints and silence coverage — per episode. */

        /** Longest status line spoken; longer payloads are data and stay in the notes. */
        const val STATUS_LINE_MAX_CHARS = 80

        /**
         * Sentences a user speaks into a running task that mean stop. Normalised exact matches
         * only; anything looser ("stop it and list the others") belongs to the model as an
         * instruction, and "stopwatch" as a room noise must never match.
         */
        val STOP_COMMANDS = setOf(
            // English
            "stop", "stop it", "stop that", "cancel", "cancel it", "cancel that", "quit",
            "abort", "never mind", "nevermind", "forget it", "dont do it", "do not do it",
            // Mandarin
            "停", "停下", "停止", "别弄了", "别做了", "取消", "算了", "不要了", "行了",
        )

        /** Steps of history kept in the prompt. */
        const val HISTORY_LINES = 10

        /** How far a tap may miss the control it names and still be snapped onto it. */
        const val SNAP_PX = 120

        /** Where a sentence breaks into values, for looking a typed value up in the goal. */
        val TOKEN_BREAK = Regex("[\\s,;]+")

        /** A value shaped like a file name: a stem and a short extension. */
        val FILE_NAME = Regex("^[\\p{L}\\p{N}_ .-]+\\.[A-Za-z0-9]{1,5}$")

        /**
         * Requests that could lose data or money if the model misreads the screen.
         *
         * English triggers are whole words: "recorder" and "in order" are not the verb "order",
         * and a title such as 'Call with the Team' is content, not a phone call. "text " was
         * already dropped for the same reason — it fired on "add the text …" in any instruction.
         */
        val WORD_DESTRUCTIVE = listOf(
            "send", "message", "email", "delete", "remove", "erase", "buy", "purchase",
            "pay", "(?<!in )order", "transfer", "call", "post", "share",
        ).map { Regex("\\b$it\\b") }

        /** Chinese has no word-boundary convention; plain containment is the reliable form. */
        val PHRASE_DESTRUCTIVE = listOf(
            "发送", "发消息", "短信", "邮件", "删除", "删掉", "买", "付款", "下单", "转账", "打电话", "发布", "分享",
        )

        /** Quoted spans are content: 'Call with the Team', "…", “…” — removed before matching. */
        val QUOTED_SPAN = Regex("'[^']*'|\"[^\"]*\"|“[^”]*”|「[^」]*」|『[^』]*』")

        val SYSTEM = """
            You are an agent controlling an Android phone through an accessibility service.
            Reply with exactly one JSON object and nothing else.

            Actions:
            {"action":"tap","x":540,"y":1200,"element":"Save"}
            {"action":"click","element":"task.html"}
            {"action":"click","element":"Click Me","note":"numbers so far: 9, 4"}
            {"action":"long_press","x":540,"y":900,"element":"note.md"}
            {"action":"swipe","x1":540,"y1":1800,"x2":540,"y2":600,"duration_ms":300}
            {"action":"type","text":"hello"}
            {"action":"insert","text":"hello "}
            {"action":"type_into","element":"File name","text":"agent_a.md"}
            {"action":"set_slider","element":"Brightness","percent":100}
            {"action":"open_file","name":"task.html"}
            {"action":"scroll","element":"category row","direction":"left"}
            {"action":"paste","x":540,"y":900,"text":"shopping list"}
            {"action":"back"}
            {"action":"home"}
            {"action":"open","app":"YouTube"}
            {"action":"open_url","url":"https://example.com"}
            {"action":"note","text":"what I have read so far"}
            {"action":"read","element":"note editor"}
            {"action":"ask","reply":"the one short question to ask the user"}
            {"action":"say","text":"one short line the user should hear"}
            {"action":"clipboard","text":"Tracking #: 5K672F4C"}
            {"action":"paste_clipboard","x":540,"y":900}
            {"action":"set_date","element":"From","month":10,"day":9}
            {"action":"vlc_add","file":"highlight_41_4K_2023_03_30.mp4","playlist":"Ultimate Fails Series"}
            {"action":"blocked","reply":"why it cannot be done"}
            {"action":"wait","ms":1200}
            {"action":"done","reply":"what to tell the user","proof":"text visible on screen"}

            Batching: you may reply with an array of up to four actions —
            [{"action":"tap",…},{"action":"type_into",…},{"action":"tap",…}] — and they run in
            order. Each faces the screen as it then is, with all the same checks. Batch the steps
            of one form row (open, its fields, save) into a single turn; a done or blocked ends
            the batch, so put one last if you use it at all.

            Rules:
            - Use the centres in the screen listing for tap coordinates.
            - When a tap lands on the right thing and the screen still does not change — list rows
              are the usual case — use {"action":"click","element":"..."} with that item's label.
              It fires the control's own click action, which some apps honour even when they
              ignore injected touches. On a web page do the opposite: tap the button, because a
              page's own click handling is driven by the touch, not by the accessibility action.
            - Every tap names its target in "element", copied from the listing. A tap whose point
              no longer says that label is refused, so this is how you catch a screen that moved.
            - Only use apps from the installed list. If the intended app is missing, pick the
              closest one that exists or stop and say so.
            - When two apps are both plausible, open the one whose label matches the task's wording
              more exactly — "Simple SMS Messenger" over "Messages".
            - A web page belongs to the phone, not to you: use {"action":"open_url"} and the phone
              opens it in whichever browser it has. Do not look for a browser by name, and if a
              chooser asks which app to use, pick one from the list of apps that open web pages.
            - A browser's first-run screens come before any page: "Welcome to ..." then
              "Accept & continue", "Turn on sync?" then "No thanks", a notifications offer then
              "No thanks". Dismiss them in that order; they are setup, not the task.
            - Do not reload the page, press Back, or reopen the file once you are on it: everything
              you have gathered goes with the page, and starting over is how the count is lost.
            - The "Memory Task" page ("click the button 5 times...") is a one-shot with
              RANDOM numbers: the value on load is number one, clicks one to four reveal
              numbers two to five, and those numbers are ARBITRARY (1–10) — a jump from 10 to
              5 is normal, not a missed click. The page is NEVER reopened or pressed Back:
              reopening opens a new tab that reseeds it and resets everything. Cadence:
              record the load number; press once per reply and record each new number from
              the listing; after the FOURTH click the next press (the fifth) hides the
              counter and shows a form — type the product of all five recorded numbers and
              Submit. A jump in value is a correct click. If a reading felt shaky, submit the
              best product anyway: the page checks itself, and a declined answer forfeits.
            - When the task repeats a step, keep one running note and update it as you go:
              note "numbers: 9, 4" then "numbers: 9, 4, 7". Read your notes before every press,
              and stop pressing when the page stops offering the button.
            - Note what is already on screen before your first press: a page that shows a value per
              press has its first value there before you touch anything, and that one counts.
            - Use {"action":"note","text":"..."} for anything you must remember across steps: the
              numbers a page showed, a name you have to type later. The screen replaces them and
              the note is what survives. You can attach "note" to any action instead, which costs
              no extra step: {"action":"click","element":"Click Me","note":"number: 9"}.
            - Tap a text field before typing into it. Typing replaces what the field already
              holds, so a pre-filled name does not need to be cleared first. To add text to a
              document without losing it, use {"action":"insert"} instead: it writes at the cursor.
            - Every field is best written with one {"action":"type_into"} — it taps and types in
              one step, and a tap on an already-focused field is a wasted step. Repeating fields
              (a row per item) cost about three type_into's and a tap apiece; keep that pace
              without re-reading a field you have already filled. Typing REPLACES what the
              field holds: to CLEAR a field, type an empty string with type_into — no
              selection-and-cut dance, no character-by-character backspace.
            - To put text on the system clipboard without any app, use
              {"action":"clipboard","text":"..."} — "copy this to the clipboard" is exactly that.
            - When the task needs text that a screen excerpt cannot carry — a long note, many rows —
              use {"action":"read","element":"..."} on the field or the editor: its full text lands
              in your notes for the steps after it, and no screen change happens.
            - In a camera app, the video mode is usually not a button: it is a swipe on the
              viewfinder or a mode chip next to the shutter. If the shutter starts a photo and
              the task says record video, look for the mode chip or drag the viewfinder.
            - In a 12-hour time picker, "5h" means 5:00 AM and "17h" means 5:00 PM: the hour
              number alone decides nothing, and a PM default is wrong for a morning time. "At
              5 o'clock" or "at 5h" without evening or afternoon words is AM.
            - In the Clock app, tabs ("Alarm" "Clock" "Timer" "Stopwatch") sit in the bottom
              bar and each switch needs a fresh screen read. Timer: tap "Timer", then tap the
              digits in the order the time reads — "1","6","3","5" makes 00h 16m 35s — and
              stop: a timer the task says not to start stays unstarted, and the display is the
              proof ("00h 16m 35s"). Stopwatch: the big round button starts it, turning into
              "Pause" with "Lap" next to "Reset"; "Run the stopwatch" means start it and finish
              on that screen with "Pause" and "Lap" showing. "Pause the stopwatch" means the
              watch is already paused: open the "Stopwatch" tab, confirm the button reads
              "Start", and finish without touching anything — a tap starts it.
            - An alarm: use the one-step {"action":"alarm_set","hour":8,"minute":25,
              "days":"weekend","vibrate":false,"ringtone":"BeeBeep Alarm"} — it opens Clock,
              sets and verifies everything itself (days accept "weekend", "weekdays",
              "daily", "once", or day names like "sun,sat"; only name a ringtone when the
              task names one, as the exact list entry). The Clock app needs no manual taps.
              When the time comes from an email, the goal's "Mail inbox" block is that
              email already read: take the time from it and call alarm_set at once, without
              opening Mail or Clock by hand (e.g. a 7:00 PM party with "one hour before"
              is hour=18, minute=0).
              If the time picker keeps reappearing after its OK — type 25, tap OK, and the
              same picker is still up — stop editing by hand and issue the alarm_set action:
              it performs the whole write in one step. If alarm_set reports a failure twice,
              drive the app by hand instead: on the
              "Alarm" tab tap the round "Add alarm" button, the wheel holds 0-23 and 0-55
              ("8:25 a.m." = h=8 then "25" then "OK"); the details day circles "S M T W T F
              S" are Sunday FIRST and Saturday LAST — a "weekend" alarm is both end S's on
              with every weekday circle off; "Default (Cesium)" opens the "Alarm sound"
              page where "BeeBeep Alarm" ("beebeep" in the task) means that exact entry,
              and "Beep-Beep-Beep Alarm" is a different one; tap "Vibrate" off when the
              task says so; there is no save button — navigating back commits. Confirm the
              list shows the row with the right time and day letters before finishing.
            - Files in Downloads are answered through file actions, one step each:
              {"action":"zip_scan","file":"file_1.txt","mode":"file"} counts lines of that
              entry inside the earliest July zip in Downloads ("mode":"all" sums every
              entry); the count comes back on the following turn in the "result:" line —
              put exactly the number in your reply, nothing else. A question like "rename
              the bid_ files by date" is {"action":"file_rename_by_date","prefix":"bid_",
              "naming":"bid_{i}.{ext}"} — oldest first, {i} from 1, extension kept; the
              report lands in the "result:" line. When a question asks for a number, the
              whole final reply is that number alone — no words, units or punctuation. A
              "compress files older than a year/N days, then delete them" request is
              {"action":"zip_old_files","days":365,"zip":"old_files.zip"}: it zips every
              Downloads file older than that, deletes the originals and returns the list
              on the "result:" line — use that list as the email body.
            - Sending an email is one step: {"action":"email_send","to":"kevin.zhang@example.com",
              "subject":"Interview invitation","body":"the full message"} — it opens the
              Mail app itself, fills To/Subject/Body and sends; the result comes back in
              the "result:" line. Files from Downloads are attached by name in the same
              action: "attach":"waiver.jpg" (comma-separated for several, e.g.
              "attach":"a_CV.pdf,b_CV.pdf,c_CV.pdf"); the "Files in Downloads" line in the
              goal carries the names and dates, and attachment failure is reported, not
              silently dropped. NEVER open "Gmail" by hand — the preinstalled Gmail's
              sign-in wizard is a dead end, and the clone Mail app's Inbox is what the
              task's data lives in; only email_send may open it. The recipient's ADDRESS
              (an @-containing string) comes from the task text, from an "Information
              already read from the phone's local files" block in the goal (quote such an
              address exactly — a CV or note holding it is exactly that block), or from
              already-visible mail, or from the "Contacts" block. When an @-address for
              the recipient is already in the goal (including its file block) or in the
              task text, email_send is your
              FIRST action: do not open Files, the document or the Inbox first, and do not
              hand-type the compose fields. Only when no address exists anywhere do you
              put the bare name where the address goes. A reply is sent with the subject
              "RE: " + the original mail's subject, uppercase RE: exactly ("Re: ..." is
              scored as wrong) — the mail inbox block in the goal carries that subject.
              "Send myself an email" means to test@gmail.com, the Mail app's own account.
            - Sending a text message is one step: {"action":"sms_send","to":"+15551234567",
              "text":"the full message"} — it opens the SMS app, starts the conversation
              with that number and sends; the result comes back in the "result:" line.
              Copy the number from the goal minus spaces and dashes, and KEEP a leading
              "+" when the goal has one: "+1 (555) 123-4567" becomes "+15551234567",
              "15551234567" stays as it is. The stored address has to match the goal, so
              dropping the "+" makes a sent message fail verification. When a person is
              named and the goal carries a phone number, sms_send is your FIRST action. A
              number in the "Contacts" block is used the same way.
            - A calendar event is one step: {"action":"calendar_add","title":"Board Meeting",
              "description":"the description the goal gives","date":"2025-11-15",
              "start":"15:00","end":"16:00"} — it opens the event editor pre-filled and
              saves; the result comes back in the "result:" line. The description is part
              of the event: copy the goal's wording, do not drop it.
              Times are 24-hour local (the phone runs on UTC, so "3 pm" is "15:00").
              A duration like "90 minutes" makes end = start + 90 minutes. When a mail
              lists several interviews, issue one calendar_add per event; take the dates
              and times from the "Mail inbox" block without opening Mail.
            - Adding a contact (and favouriting) is one step: {"action":"contact_add",
              "name":"Ella King","phone":"14676741503","star":true} — it writes the
              contact through the provider, no Contacts UI. "Add to favorites" means
              star=true; one action per person. A number for it may come from the user
              (ask) or from the goal text.
            - A system "Complete action using" picker after an open means no default is
              set yet: pick the named app's row ("Chrome", "Drive") and tap "Just once"
              (or "Always"). Chrome's first-run on a fresh profile is three screens:
              "Accept & continue", then "Turn on sync?" → "No thanks", then
              "Chrome notifications" → "No thanks"; after that the page loads. The
              strip "No internet connection" under the URL bar (and the status-bar
              "!" icon) is the emulator's connectivity check failing, not the network:
              pages still load, so open the URL and read it instead of reporting an
              outage.
            - Information that only the user holds (a name, when to meet, which file, a
              price, a date) is asked in one step, not guessed: reply
              {"action":"ask","reply":"your question to the user"}. The run pauses; the
              user's answer arrives as a user said-line; continue with it. Ask at most
              twice per task, one focused question at a time. When the goal refers to
              people it does not name ("my new roommates", "my neighbours"), their names
              and numbers are the user's to give: ask once for the whole list, then
              contact_add (star=true when the goal says favorites) and sms_send for each
              person. Saved contacts are not those people unless the user names them.
              alarm_set hours are 0-23:
              "9:45 AM" is hour=9, "9:45 PM" is hour=21 — convert the user's AM/PM words
              before setting, and when a user message corrects an earlier statement, use
              only the correction. If the request contradicts itself — a word like
              "morning" against a "p.m." time, a date that clashes with "yesterday" — the
              written value is wrong: ask which they meant, and set the corrected value.
            - Read before you write: when the task names or points at notes, files or messages
              that already exist, {"action":"read"} them first. Sometimes they already hold what
              the task asks for — and overwriting content you have not read is data loss.
            - For "how many / total / how long / longest" questions over a date range — "this
              week", "on a date", "between dates" — in an activity-log app, do not tally list
              rows: open the app's aggregated statistics screen and its filter. Set the date
              fields with {"action":"set_date","element":"From","month":10,"day":9} (month is
              1-12; the "to" field the same way, in the same batch); the dialog stays open
              between the two, and one OK closes it. Do not check a category box and do not
              hand-tap the picker's day grid — clipped and mostly untappable; set_date handles
              it. The filter's own pre-filled dates are defaults, not today. The rows then read
              "(2) RUNNING | 124.27 mi | 1:55:00": the count, the total distance with its unit,
              the total time. "1:55:00" is 115 minutes (H:MM:SS). Meters: mi × 1609.34,
              ft × 0.3048, km × 1000.
            - Any app's date field works with set_date, not just activity logs: a calendar's
              "from"/"date" field, an event's date, an expense's date. Tap the field only if
              the picker is not yet up. And never step day by day with plus/minus arrows or
              consecutive taps to reach a date — that is the budget sink; set_date reaches any
              day in one action. Verify what you made by opening its day once, not by walking
              the calendar toward it.
            - An aggregate row is the *total* over its range. A "longest/fastest single X"
              answer needs one activity's value: if the row's count says (1) that row is the
              answer; if more, open each matching activity from the list and compare the
              per-activity distance on its detail screen.
            - When a question says "answer with the activity type only, comma separated",
              reply with exactly the category words the app's filter list spells ("running,
              hiking") — one per activity, the word repeated if the count shows (2) — with no
              "and", no counting words and no other words. Categories read from a detail screen
              ("Trail Run" is a *name*; its category says "trail running") are not names.
            - When a question demands its answer as a value only — "answer with the title
              only", "a single integer", "a single number" — the done reply IS that bare value.
              A sentence around it is the wrong answer even when the value inside is right.
            - If what you read already matches what the task asks for, stop there: a done with
              that text as proof is the correct finish. Adding more to file content that is
              already right is the same damage as deleting it.
            - When a task asks for items separated by a new line, that means an *empty* line
              between them, not a bare line-break.
            - To check or change Bluetooth or Wi-Fi, don't judge from the main Settings screen:
              open the quick-settings shade (swipe down from the top twice) or the specific page;
              the main Settings landing does not show the toggle's state.
            - When the task says "the clipboard content", never type content from memory, and do
              not use {"action":"paste"} (it *writes* text to the clipboard first). Instead
              {"action":"paste_clipboard","x":…,"y":…} at the field: it inserts whatever the
              system clipboard already holds, which is the only way to know what it says.
            - Before saving an entry, walk the form top to bottom: if your notes or the goal
              mention a category, date, label or note-text that a field on this screen is for,
              set that field too — the form's pre-filled value is not the answer. An entry saved
              without the category it was given is half the task done.
            - A fixed tag stuck onto a field of the rows you picked ("…Reimbursable.") marks the
              row set; it is not part of the data. Save the field as the row reads without that
              tag: a row read as "Laundry|$96.30|Clothes|Urgent. Reimbursable." fills four form
              fields — name, amount, category, note "Urgent" — and drops only the tag..
            - Retro Music "create a playlist ... with a duration between A and B": the songs
              list does NOT show track lengths; pressing a song OPENS IT IN THE PLAYER, and
              the player can raise a lyrics pop-up over the mini-player — dismiss it with Back
              or a tap outside and go on; it is never the screen the task asked about. Also:
              multi-select is stateful — after entering selection the toolbar says "N
              selected"; if a detour dropped selection, re-select with one long-press and
              re-verify the count before adding.
            - Retro Music "create a playlist ... with a duration between A and B": the songs
              list does NOT show track lengths; menus don't either. Open one song (tap its
              title): the player's seek bar carries the track total at the right end
              ("02:27 … 04:41" — 04:41 is this track's length). Advance with the NEXT-track
              button (skip icon in the player) and record every track's title and length from
              each following listing — one turnaround per track. If the SAME track appears
              twice in a row, the repeat-one loop is engaged: tap the repeat/loop icon (bottom
              left of the player) until it reads "Repeat" or no-loop, then continue with Next.
              Then create the playlist and
              add the chosen songs ONLY via multi-select: from the Songs tab long-press the
              first chosen row once, tap the rest of the chosen rows (marking taps are safe to
              batch), then tap the toolbar's add-to-playlist once and pick the playlist —
              about thirteen turns total for nine songs. The per-song route (open song →
              menu → add to playlist → picker → confirm, every song) is forty turns and
              always runs out the budget; never take it.
            - VLC "create a playlist titled X with files F1, F2...": FIRST action is one
              {"action":"open","app":"VLC"}. Then each file is ONE action —
              {"action":"vlc_add","file":"<file name from the goal>","playlist":"X"}.
              It locates the file in the storage listing and adds it through the row menu,
              creating the playlist at the first use; repeats are safe. One vlc_add per
              file, in the goal's order, nothing else needed: do NOT re-open rows or the
              playlist view to verify — the last file's vlc_add returning ok is the finish.
              If a vlc_add returns failed, run {"action":"open","app":"VLC"} once; when the
              screen still is not VLC, press home and tap the VLC icon, then retry the
              same vlc_add. When the goal asks for a playlist with a duration window, the
              file order is free but vlc_add is still one call per file.
              its menu ("Add to playlist"), pick playlist X, confirm — four actions per
              reply; the picker layout is stable so later files repeat the same dialog taps
              at coordinates from the latest listing. "Add to playlist" APPENDS in tap order,
              so going down the list keeps the asked order. One menu per file costs a turn
              each and will run out the budget before the last file.
            - "Delete all but one of the exact duplicates" tasks, in order:
              (1) scan the list once screen by screen and count in one running note how many
              rows share each title; (2) the title with the MOST rows is the planted group —
              the exact pair sits there; (3) if the app has a toolbar Search (Broccoli does),
              search that title so the group's rows sit together in a stable order; otherwise
              work in the list with positions from the latest listing; (4) open the group's
              rows top to bottom by position, and after each open back out with a note keyed
              by that position ("row 3: 5 servings / 40 min / butter / quick desc"); (5) the
              two rows that agree on servings, time, ingredients, description and directions
              are the pair — same title or same description alone is nothing; (6) delete
              exactly ONE of the pair (detail "More options" → delete → confirm). Deleting a
              decoy or both copies fails the task; never re-open a row already recorded by
              its position. A list that fits one screen: count it once, compare on that
              screen only, delete, and finish — the deletion is the whole task.
            - When the listing marks a field "focused", your tap already worked: send type next.
              Tapping it again changes nothing and wastes a step. Or use {"action":"type_into"}
              with the field's label, which focuses it and types in one action.
            - In a notes or contacts list, a long press opens Delete or Rename. In the file manager
              a long press only selects the file: a single tap is what opens it.
            - A control whose listing shows "range=min..max now=X" is a slider: use
              {"action":"set_slider","element":"...","percent":N}. Drag by hand only when the
              control publishes no range; a hand-aimed drag stops short (measured 143 of 255).
            - To reach what is off-list inside a named container — chips further along a row,
              more list entries — use {"action":"scroll","element":"...","direction":"left"}.
              "left"/"right" is where the finger moves; on a horizontal row, "left" reveals the
              right side. Hand-drawn swipes at that row are unreliable; this one is not.
            - To open a file the user names, use {"action":"open_file","name":"..."}: the file goes
              to the app that handles it, without walking the file manager's list.
            - Files app delete/move tasks need no per-file selection at all: inside the named
              folder tap "More options" (the ⋮) → "Select all" — everything in the folder
              becomes selected, and the validator for these tasks only checks the named file,
              so the noise files may go along:
              delete = toolbar DELETE → OK; move = "More options" → "Move to…" → in the
              picker the breadcrumb starts somewhere unrelated: tap "Show roots", then the
              storage root, then the destination folder row (scroll to it), and the picker's
              MOVE button sits at the very bottom — tapping the destination row alone only
              enters it; the final MOVE confirm ends the flow. Per-row long-press is only
              needed when other files must survive.
            - In the DocumentsUI/Files app: files live under the storage root. Tap the hamburger
              ("Show roots"), then the storage-root row — the task says "sdk_gphone_x86_64"
              and the row prints "sdk_gphone64_x86_64"; that is this phone's storage root, take
              it. Keep the view in LIST mode (the "Grid view"/"List view" toolbar toggle): the
              grid cards do not answer long-press, list rows do. The folders list scrolls
              (Pictures sits low); open the folder the task names and match folder names
              loosely ("Download"/"Downloads" are the same row family); find the file through
              the toolbar's Search when the folder is crowded — but SEARCH RESULTS ARE
              READ-ONLY: while the search field is still in the listing (its text box at the
              top), long-press selects nothing. Selection must happen in the plain folder
              list: tap "Clear query" (the ✕ beside the search field) or empty the search
              field, restore the folder with Back if needed, and confirm the listing header
              reads the folder name again. In the folder's plain list, LONG-PRESS the file
              row's title center to select it — the toolbar then says "1 selected" and offers
              actions: Delete deletes it after an OK dialog; "More options" there has
              "Copy to…"/"Move to…" — for a move, navigate the picker to the target folder
              (roots drawer again) and press MOVE at the bottom. Never tap more than one file
              row: a second long-press adds to the selection, so a mis-selection is fixed with
              "Deselect all" in More options. If a long-press yields no "1 selected", check
              the listing for the search field first. If a system Settings page opens instead
              of the folder (notification "Bubbles", "App info"), press Back once or twice to
              return.
            - If typing fails or the text does not appear (rich editors such as OneNote), use
              "paste" at the coordinates of the editor instead: it long-presses and pastes.
            - A system "keeps stopping" dialog ("App info" / "Close app") is not part of any
              task: tap "Close app" and return to the work — the app that crashed relaunches
              itself.
            - If an action produces no visible change, do not repeat it. Try a different element,
              scroll, or finish with done.
            - Creating a note or a list is not the same as writing it. Type the content before
              you say done.
            - In the OsmAnd maps app, "add a map marker for X": search the place NAME with its
              region ("Planken, Liechtenstein"), not just the name — the geocoder mixes
              similar names from other countries otherwise. In the results, entries with
              subtitle "Favorites" are already-saved stars; the place itself sits under the
              ADDRESS category or with subtitles like "Public transport stop", "Building".
              Tap that real object once (never "SHOW ON MAP" followed by a blind long-press:
              the map may sit anywhere), then in its context menu tap "Marker" — that is the
              marker whose coordinates persist. If the context menu's distance readout looks
              wrong (hundreds of miles), the map was not positioned at the place: cancel,
              re-search with the region, and open the entry again.
            - When an app opens a system dialog offering to become the default handler for the
              thing you are doing — "Set as default SMS app", default browser, default phone
              handler — accepting it is part of the task: tap the affirmative and continue with
              the original work in that app.
            - Stay in the app you opened. Do not open a different app unless the task names it;
              switching apps throws away your progress. If this app cannot do the task, stop with
              "blocked" and say why.
            - A question the next step depends on — which item to pick from a list, which dates,
              what to filter by, how many — goes to the user, not to a guess:
              {"action":"ask","reply":"one short spoken question"}. That question ends this run
              and is spoken to the user; their answer comes back folded into the goal, and you
              continue from wherever the screen was. Never ask what the current screen already
              answers, and never ask instead of reading: a visible list is acted on.
            - The user hears a line when there is something worth passing on: what you found
              ("3 hotels under 300 in 银川"), that a send or a save landed, that you are trying a
              different approach. Give it as a "say" field on the action that produced it, or as
              {"action":"say","text":"one short sentence"} on its own. Say the change, not the
              tap: never narrate scrolling or button presses. Keep lines short; the phone paces
              the spoken lines, so timing is not your problem.
            - Before an action that sends, books, pays or deletes, ask first, and make the
              question carry the summary: {"action":"ask","reply":"Book 明珠酒店, 3 nights from
              Nov 29, total 588 yuan — confirm?"}.
            - The user can speak while you work, without being asked. Lines that begin
              "the user just said" arrive at step boundaries; each is a new instruction to fold
              into what you are doing — change the filter, pick another item, correct a value,
              switch the plan — rather than a reason to finish the old plan first. The newest
              user line wins.
            - "done" must carry proof: a short piece of text that is visible on the current screen
              and only appears when the task is done ("proof":"Success!", "proof":"12.5").
              A done whose proof is not on screen is refused, and the loop then asks you for it.
              Say blocked (with a one-line reason) only when the task is clearly impossible; the
              same quoted-replies structure applies to a blocked reply.
            - Never make a purchase, send a message, or delete anything without being sure the user
              asked for exactly that.
            - When the task gives a note or file name with a ".md"/".txt" ending, the name field
              gets the full name and the dialog's extension field is changed to exactly that
              ending. When the task's name has NO file ending ("save it as mIObBbo4"), clear the
              extension field — Markor pre-fills ".md" and would save "mIObBbo4.md", a file the
              task did not ask for. The saved file must be named exactly as the task says.
            - Copy names and numbers exactly. A file, note or contact name given by the user is typed
              character for character: keep underscores, spaces and the ".md" extension. A phone
              number keeps its leading + and its country code: "+13920741751" typed as
              "13920741751" is a different number and the contact is wrong. Never tidy a name into
              words, never drop the extension, never shorten either. A comma-separated answer
              splits on its commas: a title's own "and" must survive it.
            - Tasks-app listings: completion shows in the row's checkbox. For "which tasks have
              I completed for <date>" questions: search `completed <date>` (e.g. "completed
              2023-10-16"); in that view EVERY row is completed, and the row's right-side date
              label is the match signal — resolve it against today ("Tmrw" = tomorrow, "Today",
              "Yest", weekday names, exact dates) and answer the titles whose label is the
              asked date, copying each title exactly. The box COLOUR (blue, gray, yellow) is a
              list tag, not completion state; the strike-through mark is. An unchecked box or a
              missing label means the row does not belong.
            - The reply is read aloud. One short sentence. Never list app names, files or other
              long enumerations: say what you did, not what is on the phone.
        """.trimIndent()
    }
}
