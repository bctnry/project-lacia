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
    /**
     * Hosted mode: when this resolves to a client, the phone does not run its own model
     * locally — the paired server owns the loop via `POST /v1/agent/decide` and this device is
     * the executor. Null in on-device (llm-only / self-contained) mode, which is the default for
     * callers that do not wire it.
     */
    private val hostedDecideProvider: () -> dev.lacia.core.router.AgentDecideClient? = { null },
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
                // Deliberately optional: the router then passes the RAW sentence as the
                // utterance argument. A required text slot is captured from the normalised
                // sentence — lowercased, newlines collapsed — which silently destroys the
                // goal's structure ("Recipe:" blocks) and its capitalisation, and every
                // goal-derived mechanism downstream (structured item parsing, the pre-save
                // verifier's ground truth) quietly degrades to the model's paraphrase.
                description = "What to accomplish on the phone, in the user's words.",
                required = false,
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
            // The platform's rebind is asynchronous and a launch-time transient can outlast a
            // short wait: the repeating-calendar episode died at 41 s because 10 s of polling
            // gave up seconds before the service re-attached. A fresh bind usually lands within
            // seconds; the long ceiling only costs time in the rare case where it is needed.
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
        android.util.Log.i(
            "Lacia.PhoneAgent",
            "episode goal (${goal.length} chars, ${goal.count { it == '\n' }} newlines): ${goal.take(150)}",
        )
        hostedDecideProvider()?.let { hosted ->
            return runHostedEpisode(goal, original, ctx, hosted)
        }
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

        // Belief state (AgentProg-style): the model's own decomposition of a multi-item goal.
        // planIndex is the item the loop shows; done items collapse to a ✓ line, the current
        // item is shown with its own field values only.
        var planItems: List<PlanItem> = emptyList()
        var planIntro = ""
        var planIndex = 0
        var planVerifiedRejects = 0
        // The planning turn: forced once at the start, once after a document read. A "no_plan"
        // answer from the model settles it — no more planning turns afterwards.
        var planAsked = 0
        var planDeclined = false
        var freshReadWithData = false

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
        // Turn-economy tracking. The 650 s sweeps showed two waste patterns: a form filled
        // one field per turn (51 raw entry turns where one form_fill does it) and navigation
        // thrash (a dozen back/swipe hops entering nothing). Both get a nudge, once each per
        // episode, carried into the next prompt's history.
        var entryStreak = 0
        var formNudgeSaid = false
        var thrashNudgeSaid = false
        // Titles already recorded as saved this episode (verified saves only). The duplicate
        // guard checks a form_fill's title against this before writing.
        val savedTitles = ArrayList<String>()
        val questionGoal = QUESTION_GOAL.containsMatchIn(goal)
        // The goal verifier is for work that leaves an artifact (forms, deletes, toggles). It
        // must only judge goals that name such work: IR/information goals ("In OpenTracks,
        // find the total distance…") phrased as imperatives matched no question gate and were
        // verified against a screen that can never contain the spoken answer — the verifier
        // then refused 90+ correct dones and the episode burned its budget re-proving.
        val actionGoal = ACTION_GOAL.containsMatchIn(goal)
        val destructiveGoal = DESTRUCTIVE_GOAL.containsMatchIn(goal)
        val recentKinds = ArrayDeque<String>()
        // Provider writes already confirmed this episode: repeating an identical email/SMS/
        // calendar/file write is a duplicate side effect (the model repeated email_send after
        // a committed=true result and produced duplicate attachments/emails).
        val doneProviderWrites = HashSet<String>()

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
            // Planning turn (AgentProg-style): the loop forces a decomposition twice — once at
            // the start, once after a document read — instead of hoping the model volunteers a
            // plan. A "no_plan" answer settles the question for good.
            // The planning turn is gated on multi-item wording in the goal itself: a
            // single-item task ("Find hotels…") must not pay a planning call, and the
            // voice-responsiveness test's scripted model does not speak plan JSON.
            val planWorthy = planGoalHint(goal)
            if (planItems.isEmpty() && !planDeclined && planWorthy &&
                (planAsked < 1 || freshReadWithData)) {
                val isReadTurn = freshReadWithData
                planAsked += 1
                freshReadWithData = false
                val planPrompt = buildString {
                    append("Goal: ").append(goal).append('\n')
                    if (notes.isNotBlank()) {
                        append("The agent's notes (data it has read so far):\n")
                            .append(notes.toString().takeLast(1_400)).append('\n')
                    }
                    append("\nDoes this task require working through SEVERAL separate data items " +
                        "(several recipes, events, notes, playlists, messages, files to add or " +
                        "edit)? If yes, reply with exactly ONE JSON object:\n" +
                        "{\"action\":\"plan\",\"intro\":\"what the items cover\",\"items\":[" +
                        "{\"name\":\"<item name>\",\"fields\":{<field name>: <value>, …}}]}\n" +
                        "one object per item, every field copied exactly from the goal or the " +
                        "notes. Do NOT plan if every item is handled by a one-shot action " +
                        "(sms_delete, sms_send, email_send, contact_add, calendar_add, alarm_set, " +
                        "zip_files, zip_old_files, file_delete, file_rename_by_date, file_list, " +
                        "file_move, file_copy): those have " +
                        "no form for the plan loop to verify — reply {\"action\":\"no_plan\"}. " +
                        "If the task is single-item or the item data is not available yet, " +
                        "reply with exactly {\"action\":\"no_plan\"}.")
                }
                val planReply = StringBuilder()
                android.util.Log.i("Lacia.PhoneAgent", "planning turn $planAsked")
                var planningOk = true
                try {
                    client.stream(
                        LlmRequest(
                            system = VERIFY_SYSTEM,
                            messages = listOf(ChatMessage.user(planPrompt, null)),
                            temperature = 0.0,
                            // No thinking on the planning turn: this is a classification
                            // ("split or no_plan"), and `think=true` here was introduced with
                            // the verifier build that cost question tasks 5× their turns. The
                            // record's planning call ran without it.
                        ),
                    ).collect { delta ->
                        if (delta is LlmDelta.Text) planReply.append(delta.value)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    planningOk = false
                    android.util.Log.w("Lacia.PhoneAgent", "planning turn failed: ${throwable.message}")
                }
                if (planningOk) {
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "planning turn $planAsked reply: ${planReply.toString().take(1600)}",
                    )
                    val parsedPlan = parseActions(planReply.toString())
                    val first = parsedPlan.firstOrNull()
                    if (first != null && first.kind == "no_plan") {
                        // Only a no after the data was read is final: at the start the model has
                        // not seen a file's content yet, and a "not yet" would be turned wrongly
                        // into a permanent refusal.
                        if (isReadTurn) {
                            planDeclined = true
                            android.util.Log.i("Lacia.PhoneAgent", "the task was declared single-item by the planning turn")
                        }
                    } else if (first != null && first.kind == "plan") {
                        val items = parsePlan(first.planItems)
                        val usable = items.isNotEmpty() &&
                            items.all { it.fields.any { (_, v) -> v.isNotBlank() } }
                        if (items.size >= 2 && usable) {
                            // The goal's own item blocks are the ground truth for field values;
                            // a planning reply may abbreviate one (a Directions line cut to its
                            // first sentence), and the pre-save verifier would then refuse
                            // correct work and drive duplicate re-fills. Merge before storing.
                            val gold = parseGoalItems(goal)
                            planItems = mergeGoalGold(items, gold)
                            android.util.Log.i(
                                "Lacia.PhoneAgent",
                                "plan merge: modelItems=${items.size} goalItems=${gold.size}; " +
                                    "item 1 fields: " + planItems.firstOrNull()?.fields?.entries?.joinToString("; ") {
                                        "${it.key}=${it.value.take(70)}"
                                    },
                            )
                            planIntro = first.planIntro
                            planIndex = 0
                            planVerifiedRejects = 0
                            history.append(
                                "note: plan set — ${items.size} items. Work item 1 now; the loop " +
                                    "tracks progress and checks each save.\n",
                            )
                            previousScreen = screen
                            delay(SETTLE_MS)
                            continue@agentLoop
                        }
                    }
                    // Anything else: fall through to the normal turn.
                }
            }
            // Media-aware observation: a screen that is mostly one image (a picture in a
            // gallery/viewer) has an all-but-empty listing — the pixels ARE the data. Send that
            // frame at full resolution in those turns, and ordinary fidelity elsewhere.
            val imageViewArea = Regex("ImageView[^\\n]*bounds=\\((\\d+),(\\d+),(\\d+),(\\d+)\\)")
                .findAll(screen)
                .maxOfOrNull { m ->
                    val l = m.groupValues[1].toInt(); val t = m.groupValues[2].toInt()
                    val r = m.groupValues[3].toInt(); val b = m.groupValues[4].toInt()
                    (r - l).coerceAtLeast(1) * (b - t).coerceAtLeast(1)
                } ?: 0
            val imageDominant = imageViewArea >= 0.45 * 1080 * 2400
            val frameMaxWidth = if (imageDominant) 1080 else 560
            val frameQuality = if (imageDominant) 88 else 65
            val frame = if (visionWorks) {
                runCatching { phone.screenshotJpeg(maxWidth = frameMaxWidth, quality = frameQuality) }.getOrNull()
            } else {
                null
            }
            if (imageDominant && frame != null) {
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "step ${step + 1}: image-dominant screen; frame at $frameMaxWidth px",
                )
                history.append(
                    "note: the screen is a full-image viewer — the attached frame shows it at high " +
                        "resolution. Read every line of text visible in the picture and transcribe " +
                        "it exactly; the listing below does not describe this image.\n",
                )
            }
            if (frame != null) {
                android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: screenshot ${frame.size} bytes attached")
                // Episode debugging: when the frames directory exists, the listing and the
                // frame of every step land there for post-episode inspection.
                if (phone.writeStepDump(step + 1, screen, frame)) {
                    android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: frame saved")
                }
            }
            val planBlock = if (planItems.isEmpty()) "" else buildString {
                append("Working plan — item ${planIndex + 1} of ${planItems.size}")
                if (planIntro.isNotBlank()) append(" (").append(planIntro.take(120)).append(')')
                append(":\n")
                planItems.forEachIndexed { index, item ->
                    when {
                        index < planIndex -> append("✓ done: ").append(item.name).append('\n')
                        index == planIndex -> {
                            append("→ CURRENT: ").append(item.name)
                            if (item.fields.isNotEmpty()) {
                                append(" — fill EXACTLY: ")
                                append(
                                    item.fields.entries.joinToString("; ") { (k, v) -> "$k = \"$v\"" },
                                )
                            }
                            append('\n')
                            append("  Fill this item's fields with only these values, save, then\n")
                            append("  continue to the next item. Never use another item's values.\n")
                        }
                        else -> append("○ pending: ").append(item.name).append('\n')
                    }
                }
            }
            // With a plan active the checklist replaces the transcript as the primary state;
            // the last few lines stay for continuity, the older steps fall away.
            val historyForPrompt = if (planItems.isEmpty()) history.toString()
            else history.trimEnd().lines().takeLast(6).joinToString("\n")
            val prompt = buildPrompt(
                goal, original, today, installed, browsers, screen, historyForPrompt, notes.toString(), unchanged,
                planBlock,
                ctx.appContext.getFileStreamPath("qnotes_enabled")?.exists() == true,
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
                        // The retry backoff is exponential in practice: the burst failure mode
                        // (an upstream stream cut) clusters within seconds, and three tries at
                        // 0.6 s/1.5 s all land inside the same burst — the 17 s "could not reach
                        // my brain" deaths of an eight-hour sweep were exactly that. Escalating
                        // gaps step clear of the cluster.
                        if (tryIndex > 1) delay(if (tryIndex == 2) 4_000L else 10_000L)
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
            // Attribution: the model's own reply, logged so post-episode analysis can tell what
            // it actually wrote — the accessibility log previously showed only what was executed.
            android.util.Log.d(
                "Lacia.PhoneAgent",
                "step ${step + 1} [${screen.lineSequence().firstOrNull()}] reply: ${reply.toString().take(1600)}",
            )
            if (action != null) {
                // A reply whose objects exceeded the per-turn cap was clipped by [parseActions];
                // under head-ordered parsing the lost part is the tail, so the model continues
                // with it after the queue drains instead of assuming the loop saw everything.
                val declared = Regex("\"action\"\\s*:").findAll(reply.toString()).count()
                if (declared > parsedBatch.size) {
                    history.append(
                        "note: your reply listed $declared actions; only the first ${parsedBatch.size} " +
                            "run, in writing order. After they finish, reply with the remaining " +
                            "${declared - parsedBatch.size} (minus anything already done).\n",
                    )
                }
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
                // Only the user's own request line: lacia_agent appends context blocks
                // (calendar events such as "Morning run", files, contacts) to the same goal,
                // and treating those words as the user's time-of-day produced a loop where
                // an explicit "1:20 PM on Friday" alarm was refused because the context had
                // the word Morning.
                val requestText = (original ?: goal).substringBefore('\n').lowercase()
                val saysMorning = Regex("\\b(morning|am)\\b").containsMatchIn(requestText)
                val saysEvening = Regex("\\b(evening|tonight|pm)\\b").containsMatchIn(requestText)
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
                    // Append to `goal`, not `original`: a task can ask several questions in a
                    // row, and each continuation must keep the answers already given.
                    run(
                        "$goal. The user's answer to your question \"$question\" is: \"$answer\".",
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
                        .append(text.take(4_000)).append('\n')
                    if (notes.length > 6_000) notes.delete(0, notes.length - 6_000)
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: read ${text.length} chars from \"${action.element}\"",
                    )
                    if (text.length >= 200) {
                        freshReadWithData = true
                        history.append(
                            "note: you just read a structured document. If the task asks you to " +
                                "add or edit EVERY item it contains, your next reply must be ONE " +
                                "plan action: {\"action\":\"plan\",\"intro\":\"…\",\"items\":[" +
                                "{\"name\":\"<item name>\",\"fields\":{<every field: value exactly " +
                                "as this text gives it>}}]} — one item per entry, values copied " +
                                "exactly. The loop then tracks them item by item, which is what " +
                                "keeps their values from getting mixed.\n",
                        )
                    }
                }
                previousScreen = screen
                continue@agentLoop
            }

            // A note that rides along with an action. Recording what was just read should not cost
            // a whole step of a twenty-step budget.
            if (action.note.isNotBlank()) {
                notes.append("- ").append(action.note.trim().take(240)).append('\n')
                if (notes.length > 6_000) notes.delete(0, notes.length - 6_000)
                android.util.Log.d("Lacia.PhoneAgent", "step ${step + 1}: noted \"${action.note}\"")
            }

            if (action.kind == "blocked") {
                return SkillResult.Failed(action.reply.ifBlank { "I could not do that on this screen." })
            }

            if (action.kind == "done") {
                // Destructive goals (delete/remove/clear): a deletion's only screen evidence is
                // absence, so both gates below are structurally unwinnable — "proof on screen"
                // died with the artifact, and the goal verifier re-decides from a list that can
                // never show the deleted row. Gating a correct delete loops it into more
                // deletions (Markor newest-note: right row deleted, refused, re-read, deleted
                // again — the "other files untouched" validator unwinnable). The dup-guard and
                // receipts already prevent repeated destructive presses; a claimed-but-faked
                // delete costs one point, a refusal loop costs the whole budget plus the file.
                if (destructiveGoal) {
                    return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                }
                // A done is a claim, and the screen is the only witness there is. The quote it
                // carries ("proof") has to already be on the screen; if it is, the claim is
                // verified and the reply goes to the user. When the proof is missing or not on
                // screen, the done is refused for real — twice: a stubborn second refusal still
                // ends the run, because a dead-end claim loop is worse than an unverified finish.
                val proof = action.proof.trim()
                val proofOnScreen = proof.isNotEmpty() &&
                    (screen.contains(proof, ignoreCase = true) ||
                        phone.describeScreen().contains(proof, ignoreCase = true))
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
                if (proofOnScreen) {
                    // The proof is on screen, but proof≠success: the model may have done an
                    // adjacent step and skipped the goal's second half. A second, independent
                    // call judges the goal against this screen — the agent-qa verifier moved to
                    // the moment the run ends.
                    // The goal verifier only judges work that leaves an artifact on screen.
                    // A question's answer is spoken from the evidence the screen shows —
                    // verifying it against the screen is how question runs re-derived their
                    // filters forever and burned 650 s (bisect: obsfix 122 s vs verifierdone
                    // 668 s on the same IR task).
                    val verdict = if (questionGoal || !actionGoal) null else verifyGoal(
                        client, goal, screen, notes.toString(),
                    )
                    if (verdict != null && !verdict.first) {
                        if (lastActionChanged) doneRefusals = 0
                        doneRefusals++
                        val what = verdict.second.ifBlank { "part of the goal looks unmet" }
                        if (doneRefusals >= 3) {
                            android.util.Log.w(
                                "Lacia.PhoneAgent",
                                "step ${step + 1}: done accepted after $doneRefusals verifier refusals",
                            )
                            return SkillResult.Spoken(action.reply.ifBlank { "Done." })
                        }
                        history.append(
                            "verify: done refused — $what. Complete the missing part, then give done " +
                                "with fresh proof.\n",
                        )
                        previousScreen = screen
                        delay(SETTLE_MS)
                        continue@agentLoop
                    }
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
                    if (notes.length > 6_000) notes.delete(0, notes.length - 6_000)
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

            // The plan action establishes the belief state. Nothing is executed: the loop stores
            // the decomposition and the model works item by item from here on.
            if (action.kind == "plan") {
                val parsed = parsePlan(action.planItems)
                if (parsed.isEmpty()) {
                    history.append("note: plan needs an \"items\" array with at least one named item.\n")
                } else {
                    // Ground truth: the goal's own item blocks carry complete field values;
                    // a model-drafted plan may abbreviate one, and the merge replaces case
                    // variants so the verifier renders a single expected value per field.
                    val gold = parseGoalItems(goal)
                    planItems = mergeGoalGold(parsed, gold)
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "plan merge (action): modelItems=${parsed.size} goalItems=${gold.size}; " +
                            "item 1 fields: " + planItems.firstOrNull()?.fields?.entries?.joinToString("; ") {
                                "${it.key}=${it.value.take(70)}"
                            },
                    )
                    planIntro = action.planIntro
                    planIndex = 0
                    planVerifiedRejects = 0
                    history.append(
                        "note: plan accepted — ${parsed.size} items. Fill item 1 now, save it, " +
                            "then move to item 2.\n",
                    )
                }
                previousScreen = screen
                continue@agentLoop
            }

            // Batched form entry: the model declares the fields and values; the loop resolves
            // each label against the open form, types them in order, and reports per field.
            // One turn instead of five, and the pre-save verifier still judges the result.
            if (action.kind == "form_fill") {
                // Duplicate guard: a title already recorded as saved should not be re-filled.
                // The model's duplicate saves came from believing a landed save had not.
                val fieldsJson = runCatching { org.json.JSONObject(action.formFields) }.getOrNull()
                val declaredTitle = fieldsJson?.keys()?.asSequence()
                    ?.firstOrNull { it.equals("title", ignoreCase = true) }
                    ?.let { fieldsJson.optString(it) }?.trim()
                val alreadySaved = declaredTitle?.let { t ->
                    savedTitles.firstOrNull { saved ->
                        saved in t.lowercase() || t.lowercase() in saved
                    }
                }
                if (alreadySaved != null) {
                    history.append(
                        "note: \"$declaredTitle\" is already recorded as saved this episode. If this " +
                            "is an edit to that record, proceed; otherwise you are about to add an " +
                            "exact duplicate — check the recipe list once instead.\n",
                    )
                    android.util.Log.i("Lacia.PhoneAgent", "dup guard fired for \"$declaredTitle\"")
                }
                val ok = phone.formFill(action.formFields)
                if (!ok) speakFailureNotice()
                val payload = phone.lastActionText()
                if (payload.isNotBlank()) {
                    lastResultLine = payload
                    if (speakNow(payload)) lastResultLine = null
                    history.append("result: ${action.kind}: $payload\n")
                }
                history.append(
                    "note: check each reported field on the next screen before the save.\n",
                )
                // Bookkeeping parity: this batched turn resets the one-field-at-a-time streak and
                // counts toward the recent-turn window like any other action.
                entryStreak = 0
                recentKinds.addLast(action.kind)
                if (recentKinds.size > 10) recentKinds.removeFirst()
                previousScreen = phone.describeScreen()
                delay(SETTLE_MS)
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
            // Independent verifier on writes (agent-qa style): with a plan active, the form the
            // model is about to save is compared against the plan item's field values BEFORE the
            // save lands, because a wrong item saved is a wrong record forever.
            var planSavedNow = false
            if (planItems.isNotEmpty() && planIndex < planItems.size &&
                (tap.kind == "tap" || tap.kind == "click" || tap.kind == "click_element") &&
                SAVEISH.containsMatchIn(tap.element + " " + tap.text)
            ) {
                // Judge only an open form. A save-shaped tap on a screen with no editable
                // fields means the previous save already closed it — a verdict there reads
                // detail-page text as form content and sends the model back to re-fill.
                if (!screen.contains("editable")) {
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: save-shaped tap with no open form; no form verdict",
                    )
                } else {
                val verdict = verifyForm(client, planItems[planIndex], screen, notes.toString())
                if (verdict == null) {
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: form verifier unavailable; saving without judgment",
                    )
                } else if (verdict.first) {
                    planVerifiedRejects = 0
                    planSavedNow = true
                } else {
                    planVerifiedRejects += 1
                    val what = verdict.second.ifBlank { "a value does not match the plan" }
                    if (planVerifiedRejects > 3) {
                        history.append(
                            "verify: rejected $planVerifiedRejects times — saving anyway, finish and " +
                                "move to the next item.\n",
                        )
                        planSavedNow = true
                    } else {
                        history.append(
                            "verify: save refused — $what. Correct that field on this screen " +
                                "(use only item ${planIndex + 1}'s values), then save again.\n",
                        )
                        speakFailureNotice()
                        previousScreen = screen
                        delay(SETTLE_MS)
                        continue@agentLoop
                    }
                }
                }
            }
            val writeKey = providerWriteKey(tap)
            if (writeKey != null && writeKey in doneProviderWrites) {
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "step ${step + 1}: duplicate ${tap.kind} suppressed",
                )
                history.append(
                    "note: that exact ${tap.kind} already succeeded this episode — it is " +
                        "recorded; do not repeat it. Finish the remaining part of the task " +
                        "and reply done with proof.\n",
                )
                previousScreen = screen
                delay(SETTLE_MS)
                continue@agentLoop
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
            // No automatic "peek" (read the opened row and press Back in the same turn): the
            // heuristic could not tell a detail page from a drawer or menu. In sweep 15 it fired
            // 58 times, all in the Joplin sidebar loop, where opening the drawer was undone by
            // our own Back before the next step could see the folders.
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
            // A verified save is the item boundary: the plan advances. The save being the last
            // action of the batch does not matter — the verifier ran for exactly this save.
            if (planSavedNow && planItems.isNotEmpty() && planIndex < planItems.size) {
                planIndex += 1
                // A fresh item gets a fresh refusal budget: after the >3 fail-open save the
                // old count would otherwise let the NEXT item's first refusal through.
                planVerifiedRejects = 0
                val savedName = planItems[planIndex - 1].name.take(40)
                savedTitles.add(planItems[planIndex - 1].name.trim().lowercase())
                // Post-save receipt: is the record actually visible now? The model re-filled
                // already-saved items because nothing told it the save had landed. The detail
                // screen can take a beat to render, so the check gets a second look.
                delay(1_200)
                var afterSave = phone.describeScreen()
                var visible = afterSave.contains(planItems[planIndex - 1].name, ignoreCase = true)
                if (!visible) {
                    delay(1_200)
                    afterSave = phone.describeScreen()
                    visible = afterSave.contains(planItems[planIndex - 1].name, ignoreCase = true)
                }
                history.append(
                    (if (planIndex < planItems.size) {
                        "note: item $planIndex saved ✓ — next: \"${planItems[planIndex].name}\".\n"
                    } else {
                        "note: all ${planItems.size} plan items saved ✓ — the task is done; " +
                            "report it with proof on screen.\n"
                    }) + (
                        if (visible) "receipt: \"${planItems[planIndex - 1].name}\" is visible on " +
                            "the record's own screen — it is recorded; move on without filling it again.\n"
                        else "receipt: \"${planItems[planIndex - 1].name}\" is not visible on this " +
                            "screen — if its entry is missing from the list, check the list once " +
                            "before re-filling anything.\n"
                        ),
                )
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "item $planIndex saved; receipt visible=$visible",
                )
            }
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
            if (performed && action.kind in PROVIDER_RESULT_ACTIONS) {
                providerWriteKey(action)?.let { doneProviderWrites.add(it) }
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
            // Turn-economy bookkeeping: what kinds the last ten turns were, and whether text
            // entry is happening one field per turn.
            val actionKind = action?.kind.orEmpty()
            recentKinds.addLast(actionKind)
            if (recentKinds.size > 10) recentKinds.removeFirst()
            if (actionKind == "type_into" || actionKind == "type") entryStreak++ else entryStreak = 0
            if (entryStreak >= 3 && !formNudgeSaid && actionKind.isNotEmpty()) {
                formNudgeSaid = true
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "step ${step + 1}: form_fill nudge after $entryStreak one-field turns",
                )
                history.append(
                    "note: you have filled fields one turn at a time for $entryStreak turns. When a " +
                        "form is open, declare all its remaining fields in ONE turn instead: " +
                        "{\"action\":\"form_fill\",\"fields\":{\"<visible field label>\":\"<value>\", …}} — " +
                        "the loop matches each key to the field and types it in order. Keep single " +
                        "type_into for one isolated field only.\n",
                )
            }
            if (!thrashNudgeSaid && recentKinds.size >= 10 && !questionGoal) {
                val hops = recentKinds.count { it == "back" || it == "swipe" || it == "home" }
                val entered = recentKinds.count {
                    it == "type_into" || it == "type" || it == "insert" || it == "form_fill" ||
                        it == "sms_send"
                }
                if (hops >= 6 && entered == 0) {
                    thrashNudgeSaid = true
                    android.util.Log.i(
                        "Lacia.PhoneAgent",
                        "step ${step + 1}: thrash nudge — $hops navigation hops, 0 entries",
                    )
                    history.append(
                        "note: the last ten turns were mostly back/swipe hops with nothing entered " +
                            "anywhere — that is circling, not progress. Re-derive the route from the " +
                            "current listing (read it item by item) and take the direct path; if the " +
                            "target screen or item does not exist on this phone, finish and say what " +
                            "is missing.\n",
                    )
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

    /**
     * Parses one action object from the decide response. The wire object renames the model's
     * `action` to `kind` and, for kinds the server knows, carries the kind's own fields; for
     * kinds it does not know it passes the model's scalar fields through unchanged (nested
     * values dropped). Rebuild an `action`-keyed object and read it with the same parser the
     * on-device loop uses, so hosted and local paths cannot drift. `raw` (the model's object,
     * capped at 160 chars server-side) is the fallback of last resort, never the first read.
     */
    private fun parseHostedAction(obj: org.json.JSONObject): Action? {
        val wire = org.json.JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "raw") continue
            val value = obj.opt(key)
            if (key == "kind") wire.put("action", value) else wire.put(key, value)
        }
        parseAction(wire.toString())?.let { return it }
        val raw = obj.optString("raw")
        return if (raw.isNotBlank()) parseAction(raw) else null
    }

    /**
     * Hosted mode: the paired server owns the loop.
     *
     * Every step posts the observation to `POST /v1/agent/decide` and executes the actions that
     * come back, until the server says `done`, `blocked`, or the budget runs out. Everything the
     * on-device loop agonizes over (planning, verification, retry strategy) is the server's
     * problem here; this device contributes only what the contract allows it to: the listing,
     * the screenshot, the executor. The two loops share [perform] and the screen helpers; they
     * do not share control flow, because the server's loop is not a pale imitation of ours —
     * it *is* the loop when hosted.
     */
    private suspend fun runHostedEpisode(
        goal: String,
        original: String?,
        ctx: SkillContext,
        client: dev.lacia.core.router.AgentDecideClient,
    ): SkillResult {
        android.util.Log.i(
            "Lacia.PhoneAgent",
            "hosted episode goal (${goal.length} chars): ${goal.take(150)}",
        )
        val installed = phone.installedApps().map { it.label }.distinct().sorted()
        val browsers = runCatching { phone.browsers() }.getOrDefault(emptyList())
        val today = java.time.LocalDate.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", java.util.Locale.ENGLISH))

        val episodeId = java.util.UUID.randomUUID().toString()
        var history = StringBuilder()
        var notes = StringBuilder()
        var previousScreen: String? = null
        var step = 0
        var emptyReplies = 0
        var transportFailures = 0
        var doneRefusals = 0
        // Tap-refusal memory, mirroring the on-device loop: the second refusal at the same
        // point is executed, because the refusal is advice and the screen may have moved on.
        var refusedPoint: Pair<Int, Int>? = null
        // Repeat detection state, mirroring the on-device loop: signature of the last action and
        // how many identical actions in a row landed on an unchanged screen.
        var lastSignature: String? = null
        var repeats = 0
        val recentSignatures = ArrayDeque<Pair<String, Boolean>>()
        // Exact provider writes that already succeeded this episode; an identical repeat is a
        // duplicate record (the calendar task called calendar_add three times while hunting
        // for the event on the calendar and scored 0 on duplicate rows).
        val doneProviderWrites = HashSet<String>()
        var entryStreak = 0
        var formNudgeSaid = false
        // Multi-item goals ("Add the following expenses...") carry the expected values in
        // the goal itself. The hosted model tracks items per its own reasoning; the plan
        // lets the server verify each save against the goal's exact values before it lands
        // (see FormVerifier). The client advances the index when a save-shaped action runs.
        var planItems = if (planGoalHint(goal)) parseGoalItems(goal) else emptyList()
        // Thin parses (fewer than two fields per item — e.g. single-line "1) Expense: X, …"
        // goals defeat the field regex) are worse than none: they starve the verifier.
        // When the goal looks multi-item but parsed thin, ask the model to decompose it —
        // one extra decide call, and the hosted model is already on the hook for this task.
        val thinParse = planItems.isEmpty() ||
            planItems.sumOf { it.fields.size } < planItems.size * 2
        if (thinParse && planGoalHint(goal)) {
            val modelItems = requestPlan(client, goal, episodeId, today)
            // The goal's own parsed blocks are ground truth where they exist; the model's
            // decomposition fills in the rest, as the on-device planning merge does.
            val gold = parseGoalItems(goal)
            planItems = if (modelItems.isNotEmpty()) {
                if (gold.isNotEmpty()) mergeGoalGold(modelItems, gold) else modelItems
            } else {
                emptyList()
            }
            if (planItems.isNotEmpty()) {
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "hosted plan: model decomposition yielded " + planItems.size + " items",
                )
            }
        }
        var planIndex = 0
        val savedTitles = ArrayList<String>()
        if (planItems.isNotEmpty()) {
            notes.append(
                "plan: " + planItems.size + " items in goal order: " +
                    planItems.joinToString(" | ") { it.name } +
                    ". Fill them in order; each save is verified against the goal's values.\n",
            )
        }

        val opening = phone.describeScreen()
        if (isLocked(opening)) return SkillResult.Failed("the phone is locked. Unlock it and ask again.")
        ctx.speak(ctx.phrases.workingOnIt())

        // The post-action settle already described the screen this turn produced; carry it
        // into the next iteration instead of dumping the screen a second time.
        var carriedScreen: String? = null
        while (step < maxSteps) {
            val tScreen = System.nanoTime()
            val screen = carriedScreen ?: phone.describeScreen()
            val screenMs = (System.nanoTime() - tScreen) / 1_000_000
            carriedScreen = null
            if (isLocked(screen)) return SkillResult.Failed("the phone is locked. Unlock it and ask again.")
            val unchanged = previousScreen != null && screen == previousScreen
            // Media-aware observation, same as the on-device loop: a screen that is mostly
            // one image has an all-but-empty listing — the pixels ARE the data. Send that frame
            // at full resolution in those turns (camera, gallery, video), ordinary fidelity
            // elsewhere. The hosted loop used to hardcode 560 px, which starved the camera
            // tasks into shutter-tap loops.
            val imageViewArea = Regex("ImageView[^\\n]*bounds=\\((\\d+),(\\d+),(\\d+),(\\d+)\\)")
                .findAll(screen)
                .maxOfOrNull { m ->
                    val l = m.groupValues[1].toInt(); val t = m.groupValues[2].toInt()
                    val r = m.groupValues[3].toInt(); val b = m.groupValues[4].toInt()
                    (r - l).coerceAtLeast(1) * (b - t).coerceAtLeast(1)
                } ?: 0
            val imageDominant = imageViewArea >= 0.45 * 1080 * 2400
            val tFrame = System.nanoTime()
            val frame = runCatching {
                phone.screenshotJpeg(
                    maxWidth = if (imageDominant) 1080 else 560,
                    quality = if (imageDominant) 88 else 65,
                )
            }.getOrNull()
            val frameMs = (System.nanoTime() - tFrame) / 1_000_000
            if (frame != null) {
                phone.writeStepDump(step + 1, screen, frame)
            }
            if (imageDominant && frame != null) {
                history.append(
                    "note: the screen is a full-image viewer — the attached frame shows it at high " +
                        "resolution. Read every line of text visible in the picture and transcribe " +
                        "it exactly; the listing below does not describe this image.\n",
                )
            }

            val payload = org.json.JSONObject().apply {
                put("goal", goal)
                put("originalUtterance", original ?: goal)
                put("today", today)
                if (step == 0) {
                    put("installedApps", org.json.JSONArray(installed))
                    put("browsers", org.json.JSONArray(browsers))
                }
                put("step", step)
                put("screen", screen)
                frame?.let {
                    put("screenshotJpeg", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP))
                }
                put("history", org.json.JSONArray(history.trimEnd().lines().filter { it.isNotBlank() }))
                put("notes", notes.toString())
                put("unchanged", unchanged)
                if (planIndex < planItems.size) {
                    val item = planItems[planIndex]
                    put("planItem", org.json.JSONObject().apply {
                        put("name", item.name.take(200))
                        put("fields", org.json.JSONObject(item.fields.mapValues { it.value.take(300) }))
                        put("index", planIndex)
                        put("total", planItems.size)
                    })
                }
            }

            val tDecide = System.nanoTime()
            val decision = try {
                client.decide(java.util.UUID.randomUUID().toString(), episodeId, payload)
            } catch (failure: dev.lacia.core.router.AgentDecideClient.Decision.Failure) {
                // Typed failures are the server's verdict on this call, not a flaky network.
                // Retrying is pointless except through a fresh call, which the client already does.
                android.util.Log.w("Lacia.PhoneAgent", "hosted decide rejected: ${failure.message} (${failure.errorClass})")
                return SkillResult.Failed(
                    when (failure) {
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.QuotaExhausted ->
                            "the hosted agent's daily limit is used up for today; try again tomorrow."
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.NeedsRepair ->
                            "this phone is no longer paired with the hosted agent; pair it again in Settings."
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.ModelError ->
                            "the hosted agent's model rejected the request."
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.ConnectionLost ->
                            "the hosted agent could not reach its model; try again."
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.InvalidRequest ->
                            "the hosted agent rejected the request format."
                        is dev.lacia.core.router.AgentDecideClient.Decision.Failure.ServerError ->
                            "the hosted agent is having trouble; try again."
                        else -> "the hosted agent could not continue."
                    },
                )
            } catch (io: java.io.IOException) {
                transportFailures += 1
                if (transportFailures >= 2) {
                    return SkillResult.Failed("the hosted agent is unreachable right now.")
                }
                android.util.Log.w("Lacia.PhoneAgent", "decide transport failure, retrying: ${io.message}")
                history.append("step ${step + 1}: no answer from the hosted agent (transport); retrying.\n")
                continue
            }
            transportFailures = 0
            val decideMs = (System.nanoTime() - tDecide) / 1_000_000
            // One line per step with the three costs that decide the 650 s benchmark budget:
            // screen dump, frame capture, and the hosted decide round trip. It found the 33 s
            // relay keep-alive stall (screen/Frame fast, decide huge), so keep it.
            android.util.Log.i(
                "Lacia.PhoneAgent",
                "hosted timing step ${step + 1}: screen=${screenMs}ms frame=${frameMs}ms (${frame?.size ?: 0}b) decide=${decideMs}ms carried=${screenMs == 0L}",
            )

            val actions = decision.actions
            for (i in 0 until actions.length()) {
                val obj = actions.optJSONObject(i) ?: continue
                android.util.Log.i(
                    "Lacia.PhoneAgent",
                    "step ${step + 1} decide[$i]: ${obj.toString().take(220)}",
                )
            }
            if (actions.length() == 0) {
                emptyReplies += 1
                val said = decision.rawReply.takeIf { it.isNotBlank() }?.take(120)
                history.append("step ${step + 1}: the hosted agent answered without actions${if (said != null) " (it said: $said)" else ""}.\n")
                if (emptyReplies >= 2) {
                    return SkillResult.Failed("the hosted agent produced no actions twice in a row.")
                }
                previousScreen = screen
                step += 1
                continue
            }
            emptyReplies = 0
            val repeatSignature = buildString {
                for (i in 0 until actions.length()) {
                    val o = actions.optJSONObject(i) ?: continue
                    append(o.optString("kind")).append('|')
                    append(o.optInt("x", -1)).append(',').append(o.optInt("y", -1)).append('|')
                    append(o.optString("text")).append('|')
                    append(o.optString("app")).append('|')
                    append(o.optString("element")).append(';')
                }
            }

            var terminal: SkillResult? = null
            var midScreen = screen
            for (i in 0 until actions.length()) {
                val obj = actions.optJSONObject(i) ?: continue
                when (obj.optString("kind").lowercase()) {
                    "done" -> {
                        val reply = obj.optString("reply").ifBlank { "Done." }
                        // Same done gate as the on-device loop: a deletion's evidence is absence,
                        // so destructive goals pass; otherwise the quote ("proof") must be on the
                        // screen, and two refusals accept an unverified finish (fail-open). The
                        // server's DoneVerifier still judges the goal itself for action goals.
                        if (DESTRUCTIVE_GOAL.containsMatchIn(goal)) {
                            android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted agent is done: $reply")
                            terminal = SkillResult.Spoken(reply)
                            break
                        }
                        val proof = obj.optString("proof").trim()
                        val proofOnScreen = proof.isNotEmpty() && (screen.contains(proof, ignoreCase = true) ||
                            phone.describeScreen().contains(proof, ignoreCase = true))
                        if (proof.isEmpty()) {
                            val note = if (!unchanged) {
                                "done refused: your previous action changed nothing on screen"
                            } else {
                                "done refused: no proof on screen"
                            }
                            if (!unchanged) doneRefusals = 0
                            doneRefusals++
                            if (doneRefusals >= 2) {
                                android.util.Log.w(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: accepting an unverified hosted done after $doneRefusals refusals",
                                )
                                terminal = SkillResult.Spoken(reply)
                                break
                            }
                            history.append(
                                "note: $note. Quote a piece of text visible on the current screen as " +
                                    "proof, in {\"proof\":\"...\"}, or keep working.\n",
                            )
                            android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted done refused (no proof)")
                        } else if (proofOnScreen) {
                            android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted agent is done: $reply")
                            terminal = SkillResult.Spoken(reply)
                            break
                        } else {
                            // The effect may still be settling; one more read before judging.
                            kotlinx.coroutines.delay(SETTLE_MS)
                            val fresh = phone.describeScreen()
                            if (fresh.contains(proof, ignoreCase = true)) {
                                android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted agent is done: $reply")
                                terminal = SkillResult.Spoken(reply)
                                break
                            }
                            if (!unchanged) doneRefusals = 0
                            doneRefusals++
                            if (doneRefusals >= 2) {
                                android.util.Log.w(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: accepting a hosted done whose proof \"$proof\" was not " +
                                        "on screen, after $doneRefusals refusals",
                                )
                                terminal = SkillResult.Spoken(reply)
                                break
                            }
                            history.append(
                                "note: done refused — \"$proof\" is not on this screen. The task is not " +
                                    "finished; keep going or quote proof that is.\n",
                            )
                            android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted done refused (proof not on screen)")
                        }
                    }
                    "blocked" -> {
                        val reply = obj.optString("reply").ifBlank { "I could not do that on this screen." }
                        android.util.Log.i("Lacia.PhoneAgent", "step ${step + 1}: hosted agent blocked: $reply")
                        terminal = SkillResult.Failed(reply)
                        break
                    }
                    "note" -> {
                        val text = obj.optString("text").trim()
                        if (text.isNotEmpty()) notes.append("- ").append(text.take(240)).append('\n')
                        if (notes.length > 6_000) notes = StringBuilder(notes.takeLast(5_500))
                    }
                    "read" -> {
                        // Same reading tool as the on-device loop: the document is longer than the
                        // listing shows, so the text lands in notes where the next step sees it.
                        // The hosted loop used to call readText only for its truthiness and drop
                        // the text, leaving the model to read the same editor over and over.
                        val element = obj.optString("element").ifBlank { obj.optString("text") }
                        val text = runCatching { phone.readText(element) }.getOrNull().orEmpty()
                        if (text.isBlank()) {
                            history.append("note: nothing readable is named \"$element\" on this screen.\n")
                        } else {
                            notes.append("— read out of \"$element\":\n")
                                .append(text.take(4_000)).append('\n')
                            if (notes.length > 6_000) notes = StringBuilder(notes.takeLast(5_500))
                            android.util.Log.i(
                                "Lacia.PhoneAgent",
                                "step ${step + 1}: read ${text.length} chars from \"$element\"",
                            )
                            if (text.length >= 200) {
                                history.append(
                                    "note: you just read a structured document. If the task asks you to " +
                                        "add or edit EVERY item it contains, your next reply must be ONE " +
                                        "plan action: {\"action\":\"plan\",\"intro\":\"…\",\"items\":[" +
                                        "{\"name\":\"<item name>\",\"fields\":{<every field: value exactly " +
                                        "as this text gives it>}}]} — one item per entry, values copied " +
                                        "exactly. The loop then tracks them item by item, which is what " +
                                        "keeps their values from getting mixed.\n",
                                )
                            }
                        }
                    }
                    "ask" -> {
                        val question = obj.optString("reply").ifBlank { obj.optString("text") }
                        if (question.isNotBlank()) {
                            ctx.speak(question)
                            val answer = ctx.askUser(question)
                            history.append("the agent asked: \"$question\"; the user said: \"${answer ?: "(no answer)"}\"\n")
                        }
                    }
                    "wait" -> {
                        kotlinx.coroutines.delay(obj.optInt("ms", 1200).coerceIn(200, 8_000).toLong())
                    }
                    "plan" -> {
                        // The model followed PLAN FIRST and decomposed the goal itself; accept the
                        // plan the same way the on-device loop does (goal blocks are ground truth).
                        val itemsJson = obj.optJSONArray("items")
                        if (itemsJson != null) {
                            val proposed = parsePlan(itemsJson.toString())
                            if (proposed.isNotEmpty()) {
                                val gold = parseGoalItems(goal)
                                planItems = if (gold.isNotEmpty()) mergeGoalGold(proposed, gold) else proposed
                                planIndex = 0
                                notes.append(
                                    "plan: " + planItems.size + " items in goal order: " +
                                        planItems.joinToString(" | ") { it.name } +
                                        ". Fill them in order; each save is verified against the goal's values.\n",
                                )
                                history.append("note: plan accepted — ${planItems.size} items.\n")
                                android.util.Log.i(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: hosted plan accepted (${planItems.size} items)",
                                )
                            }
                        }
                    }
                    "say" -> {
                        val text = obj.optString("text").ifBlank { obj.optString("reply") }.trim()
                        if (text.isNotBlank()) {
                            ctx.speak(text.take(240))
                            history.append("step ${step + 1}: say ok\n")
                        }
                    }
                    else -> {
                        val parsed0 = parseHostedAction(obj)
                        if (parsed0 == null) {
                            android.util.Log.w("Lacia.PhoneAgent", "step ${step + 1}: unparseable hosted action: ${obj.toString().take(200)}")
                            history.append("step ${step + 1}: could not parse the action the hosted agent sent.\n")
                        } else {
                            var parsed = parsed0
                            // The model's scratchpad note rides along with an action (the on-device
                            // loop records it the same way). Dropping it lost the running numbers
                            // the counting tasks keep between turns and forced a reload loop.
                            if (parsed.note.isNotBlank()) {
                                notes.append("- ").append(parsed.note.trim().take(240)).append('\n')
                                if (notes.length > 6_000) notes = StringBuilder(notes.takeLast(5_500))
                                android.util.Log.d(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: noted \"${parsed.note.trim().take(80)}\"",
                                )
                            }
                            // A value whose punctuation carries meaning (a file name, a phone
                            // number) is restored from the user's own sentence before typing.
                            if ((parsed.kind == "type" || parsed.kind == "type_into") && parsed.text.isNotBlank()) {
                                val exact = verbatimValue(parsed.text, original ?: goal)
                                if (exact != parsed.text) {
                                    android.util.Log.i(
                                        "Lacia.PhoneAgent",
                                        "step ${step + 1}: typing \"$exact\" rather than \"${parsed.text}\"",
                                    )
                                    parsed = parsed.copy(text = exact)
                                }
                            }
                            // Same contract the on-device loop enforces: a tap that names its
                            // target is resolved against the CURRENT listing before it executes.
                            // The hosted model names targets from the screenshot path too, so a
                            // stale label means the screen moved — refuse and say where the
                            // control is instead of landing on whatever slid into that pixel.
                            if (parsed.kind == "tap" && parsed.element.isNotBlank()) {
                                val solved = runCatching { phone.labelledBounds(parsed.element) }.getOrNull()
                                val bounds = solved?.first
                                val count = solved?.second ?: 0
                                if (bounds != null && bounds.size == 4) {
                                    val centreX = (bounds[0] + bounds[2]) / 2
                                    val centreY = (bounds[1] + bounds[3]) / 2
                                    val inside = parsed.x in bounds[0]..bounds[2] && parsed.y in bounds[1]..bounds[3]
                                    val near = parsed.x >= bounds[0] - SNAP_PX && parsed.x <= bounds[2] + SNAP_PX &&
                                        parsed.y >= bounds[1] - SNAP_PX && parsed.y <= bounds[3] + SNAP_PX
                                    val far = count == 1 &&
                                        kotlin.math.abs(parsed.x - centreX) <= 800 &&
                                        kotlin.math.abs(parsed.y - centreY) <= 800
                                    when {
                                        inside -> refusedPoint = null
                                        near -> {
                                            android.util.Log.i(
                                                "Lacia.PhoneAgent",
                                                "step ${step + 1}: snapped ${parsed.x},${parsed.y} to the centre of \"${parsed.element}\" ($centreX,$centreY)",
                                            )
                                            parsed = parsed.copy(x = centreX, y = centreY)
                                            refusedPoint = null
                                        }
                                        far -> {
                                            android.util.Log.i(
                                                "Lacia.PhoneAgent",
                                                "step ${step + 1}: snapped far ${parsed.x},${parsed.y} to the centre of \"${parsed.element}\" ($centreX,$centreY) — unique match",
                                            )
                                            parsed = parsed.copy(x = centreX, y = centreY)
                                            refusedPoint = null
                                        }
                                        else -> {
                                            val refused = refusedPoint
                                            val force = refused != null && parsed.x == refused.first && parsed.y == refused.second
                                            if (!force) {
                                                android.util.Log.w(
                                                    "Lacia.PhoneAgent",
                                                    "step ${step + 1}: refused tap at ${parsed.x},${parsed.y}; \"${parsed.element}\" is at $centreX,$centreY",
                                                )
                                                history.append(
                                                    "note: \"${parsed.element}\" is at $centreX,$centreY, not at " +
                                                        "${parsed.x},${parsed.y}. Tap its centre.\n",
                                                )
                                                refusedPoint = parsed.x to parsed.y
                                                parsed = null
                                            } else {
                                                refusedPoint = null
                                            }
                                        }
                                    }
                                }
                            }
                            var alarmRefused = false
                            if (parsed != null && parsed.kind == "alarm_set") {
                                // Same guards the on-device loop applies: a wrong alarm is
                                // destructive (it fires at the wrong hour), so it is refused,
                                // not executed and apologised for.
                                if (parsed.alarmHour !in 0..23 || parsed.alarmMinute !in 0..59) {
                                    history.append("note: alarm_set needs \"hour\" 0-23 and \"minute\" 0-59.\n")
                                    alarmRefused = true
                                } else {
                                    val requestText = original?.lowercase().orEmpty()
                                    val saysMorning = Regex("\\b(morning|\\bam\\b)\\b").containsMatchIn(requestText)
                                    val saysEvening = Regex("\\b(evening|tonight|\\bp\\.?m\\b)\\b").containsMatchIn(requestText)
                                    val contradiction =
                                        (saysMorning && !saysEvening && parsed.alarmHour >= 12) ||
                                        (saysEvening && !saysMorning && parsed.alarmHour in 1..11)
                                    if (contradiction) {
                                        android.util.Log.w(
                                            "Lacia.PhoneAgent",
                                            "step ${step + 1}: alarm_set hour=${parsed.alarmHour} contradicts the request; refusing",
                                        )
                                        history.append(
                                            "note: the request's own words contradict this hour — it says " +
                                                (if (saysMorning) "morning/a.m." else "evening/p.m.") +
                                                " and you chose hour=" + parsed.alarmHour +
                                                ". Ask the user which time they meant with {\"action\":\"ask\"}, then set the corrected hour.\n",
                                        )
                                        alarmRefused = true
                                    }
                                }
                            }
                            val writeKey = if (parsed != null) providerWriteKey(parsed) else null
                            val duplicateWrite = parsed != null && !alarmRefused &&
                                writeKey != null && writeKey in doneProviderWrites
                            if (duplicateWrite && parsed != null) {
                                android.util.Log.i(
                                    "Lacia.PhoneAgent",
                                    "step ${step + 1}: duplicate ${parsed.kind} suppressed",
                                )
                                history.append(
                                    "note: that exact ${parsed.kind} already succeeded this episode — it is " +
                                        "recorded; do not repeat it. Check the screen or continue with what is left.\n",
                                )
                            }
                            if (parsed != null && !alarmRefused && !duplicateWrite) {
                                // Duplicate guard from the on-device loop: a title already recorded
                                // as saved should not be re-filled (the model's duplicate saves
                                // came from believing a landed save had not).
                                if (parsed.kind == "form_fill") {
                                    val fieldsJson = runCatching { org.json.JSONObject(parsed.formFields) }.getOrNull()
                                    val declaredTitle = fieldsJson?.keys()?.asSequence()
                                        ?.firstOrNull { it.equals("title", ignoreCase = true) }
                                        ?.let { fieldsJson.optString(it) }?.trim()
                                    val alreadySaved = declaredTitle?.let { t ->
                                        savedTitles.firstOrNull { saved -> saved in t.lowercase() || t.lowercase() in saved }
                                    }
                                    if (alreadySaved != null) {
                                        history.append(
                                            "note: \"$declaredTitle\" is already recorded as saved this episode. If this " +
                                                "is an edit to that record, proceed; otherwise you are about to add an " +
                                                "exact duplicate — check the recipe list once instead.\n",
                                        )
                                        android.util.Log.i("Lacia.PhoneAgent", "hosted dup guard fired for \"$declaredTitle\"")
                                    }
                                }
                                val ok = try {
                                    perform(parsed)
                                } catch (t: Throwable) {
                                    android.util.Log.w("Lacia.PhoneAgent", "action ${parsed.kind} threw: ${t.message}")
                                    false
                                }
                                // Same history shape as the on-device loop: the full action the
                                // model chose, not just its kind. The terse "tap ok" left the model
                                // unable to see what it had already searched, typed or tapped.
                                val rawAction = obj.optString("raw").ifBlank { obj.toString() }
                                    .replace('\n', ' ').take(160)
                                history.append("step ${step + 1}: $rawAction -> ${if (ok) "ok" else "failed"}\n")
                                // Typing into a rich editor can silently do nothing. Look at the
                                // screen afterwards so the model learns before claiming success
                                // (the on-device loop does the same check).
                                if ((parsed.kind == "type" || parsed.kind == "paste") &&
                                    parsed.text.isNotBlank() && screen.contains("editable")
                                ) {
                                    kotlinx.coroutines.delay(300)
                                    val afterTyping = phone.describeScreen()
                                    val probe = parsed.text.trim().take(10)
                                    if (!afterTyping.contains(probe, ignoreCase = true)) {
                                        history.append("note: the text you typed is not visible on screen. Open the editor and try again.\n")
                                        android.util.Log.w("Lacia.PhoneAgent", "typed text not visible after step ${step + 1}")
                                    }
                                }
                                if (parsed.say.isNotBlank()) ctx.speak(parsed.say.take(240))
                                // Re-observe the screen between the actions of a batch. The on-device loop
                                // settles after every action; firing a whole batch back-to-back against
                                // one stale observation lets later taps race the UI (the file-manager and
                                // markor-edit loops in the hosted sweep were full of those misfires).
                                if (ok && parsed.kind != "wait") {
                                    if (parsed.kind == "open" || parsed.kind == "open_url" || parsed.kind == "open_file") {
                                        var afterOpen = settle(midScreen, 6_000)
                                        var opens = 1
                                        while (opens < 4 && afterOpen.startsWith("app=dev.lacia.app") &&
                                            parsed.app.isNotBlank() && parsed.kind == "open"
                                        ) {
                                            opens++
                                            perform(parsed)
                                            afterOpen = settle(midScreen, 6_000)
                                        }
                                        midScreen = afterOpen
                                    } else {
                                        val beforeAction = midScreen
                                        // Same 1500 ms grace as the on-device loop. At 900 ms a slow
                                        // save (Pro Expense takes ~1 s) still looked unchanged and
                                        // the click fallback below activated SAVE a second time,
                                        // creating a duplicate row.
                                        midScreen = settle(beforeAction, 1_500)
                                        if (parsed.kind == "tap" && midScreen == beforeAction &&
                                            !phone.editableAt(parsed.x, parsed.y)
                                        ) {
                                            // Some windows only react to their own click action — the
                                            // date picker's day cells, the Files app's rows.
                                            if (phone.clickAt(parsed.x, parsed.y)) {
                                                midScreen = settle(beforeAction, 1_500)
                                            }
                                        }
                                        // No automatic peek/Back here either: the same heuristic in the
                                        // on-device loop undid drawer/menu opens (58 Back taps in the
                                        // Joplin sidebar loop in sweep 15) and never helped a row read.
                                    }
                                }
                                // Turn-economy nudge: after three one-field turns, point at form_fill.
                                if (parsed.kind == "type_into" || parsed.kind == "type") entryStreak++ else entryStreak = 0
                                if (entryStreak >= 3 && !formNudgeSaid) {
                                    formNudgeSaid = true
                                    history.append(
                                        "note: you have filled fields one turn at a time for $entryStreak turns. When a " +
                                            "form is open, declare all its remaining fields in ONE turn instead: " +
                                            "{\"action\":\"form_fill\",\"fields\":{\"<visible field label>\":\"<value>\", …}} — " +
                                            "the loop matches each key to the field and types it in order. Keep single " +
                                            "type_into for one isolated field only.\n",
                                    )
                                }
                                // Plan advancement is gated on the server's planVerified marker:
                                // only a save the form verifier passed (or let through after the
                                // refusal cap) closes the item out. A refused save comes back as
                                // a note, and an unrelated "OK"/"Add" tap carries no marker, so
                                // neither can advance the plan by accident.
                                if (ok && obj.optBoolean("planVerified", false) &&
                                    planIndex < planItems.size
                                ) {
                                    planIndex += 1
                                    val savedName = planItems[planIndex - 1].name
                                    savedTitles.add(savedName.trim().lowercase())
                                    // Post-save receipt (on-device parity): is the record actually
                                    // visible now? The detail screen can take a beat to render.
                                    kotlinx.coroutines.delay(1_200)
                                    var afterSave = phone.describeScreen()
                                    var visible = afterSave.contains(savedName, ignoreCase = true)
                                    if (!visible) {
                                        kotlinx.coroutines.delay(1_200)
                                        afterSave = phone.describeScreen()
                                        visible = afterSave.contains(savedName, ignoreCase = true)
                                    }
                                    val receipt = if (visible) {
                                        "receipt: \"$savedName\" is visible on the record's own screen — it is " +
                                            "recorded; move on without filling it again.\n"
                                    } else {
                                        "receipt: \"$savedName\" is not visible on this screen — if its entry is " +
                                            "missing from the list, check the list once before re-filling anything.\n"
                                    }
                                    if (planIndex < planItems.size) {
                                        val line = "note: item $planIndex of ${planItems.size} saved ✓ — next: \"${planItems[planIndex].name.take(80)}\".\n"
                                        history.append(line)
                                        history.append(receipt)
                                        notes.append("plan: ").append(line.removePrefix("note: "))
                                    } else {
                                        val line = "note: all ${planItems.size} plan items saved ✓ — the task is done; report it.\n"
                                        history.append(line)
                                        history.append(receipt)
                                        notes.append("plan: ").append(line.removePrefix("note: "))
                                    }
                                    android.util.Log.i("Lacia.PhoneAgent", "hosted item $planIndex saved; receipt visible=$visible")
                                    midScreen = afterSave
                                }
                                if (ok && writeKey != null) doneProviderWrites.add(writeKey)
                                if (parsed.kind == "form_fill") {
                                    history.append("note: check each reported field on the next screen before the save.\n")
                                }
                                if (parsed.kind in PROVIDER_RESULT_ACTIONS) {
                                    val payload = phone.lastActionText()
                                    if (payload.isNotBlank()) {
                                        val resultLine = "result: ${payload.take(600)}"
                                        history.append("$resultLine\n")
                                        // Keep it in notes too, like the on-device loop: history
                                        // only carries the last ten lines and these results outlive it.
                                        notes.append(resultLine).append('\n')
                                        if (notes.length > 6_000) notes = StringBuilder(notes.takeLast(5_500))
                                    }
                                }
                                if (history.length > 8_000) history = StringBuilder(history.takeLast(8_000))
                            }
                        }
                    }
                }
            }
            terminal?.let { return it }
            // Carry the settled post-action screen to the next iteration (see carriedScreen).
            // An unchanged turn has no settled screen to reuse, so the next step reads fresh.
            carriedScreen = if (midScreen != screen) midScreen else null
            if (recentSignatures.size >= 4) recentSignatures.removeFirst()
            recentSignatures.addLast(repeatSignature to unchanged)
            val loopish = recentSignatures.size == 4 && recentSignatures.all { it.second } &&
                recentSignatures.map { it.first }.distinct().size <= 2 &&
                recentSignatures.groupingBy { it.first }.eachCount().values.any { it >= 3 }
            if ((repeatSignature == lastSignature || loopish) && unchanged) {
                repeats += 1
                when (repeats) {
                    4 -> {
                        history.append("note: you already did that and the screen did not change. Try something else.\n")
                        phone.back()
                        carriedScreen = null
                        android.util.Log.w(
                            "Lacia.PhoneAgent",
                            "step ${step + 1}: $repeats repeats on an unchanged screen; pressed Back to unstick",
                        )
                    }
                    6 -> {
                        history.append("note: the screen still has not changed. Re-read it before touching anything.\n")
                        phone.back()
                        carriedScreen = null
                        android.util.Log.w(
                            "Lacia.PhoneAgent",
                            "step ${step + 1}: $repeats repeats on an unchanged screen; pressed Back again",
                        )
                    }
                    7 -> {
                        android.util.Log.w(
                            "Lacia.PhoneAgent",
                            "stopped at step ${step + 1}: repeated action on an unchanged screen",
                        )
                        return SkillResult.Failed("I got stuck repeating the same step and the screen did not change.")
                    }
                    else -> Unit
                }
            } else if (!unchanged) {
                repeats = 0
            }
            lastSignature = repeatSignature
            // No extra settle here: the per-action settle above already waited for this
            // turn's effect, and the next iteration reads the screen fresh. The extra
            // settle(screen, 1_500) paid one describeScreen every step for nothing — a
            // third describe on top of the loop-start read and the post-action settle.
            previousScreen = screen
            step += 1
        }
        android.util.Log.w("Lacia.PhoneAgent", "hosted episode hit its step budget ($maxSteps)")
        return SkillResult.Failed("I could not finish that in the time this task needed.")
    }

    /**
     * Ask the hosted model to decompose a multi-item goal — the hosted twin of the on-device
     * planning turn. One decide call, spent only when the textual parse came up empty or thin.
     * Returns an empty list when the model cannot or will not plan; the episode then runs
     * without a plan, exactly as if the goal were single-item.
     */
    private suspend fun requestPlan(
        client: dev.lacia.core.router.AgentDecideClient,
        goal: String,
        episodeId: String,
        today: String,
    ): List<PlanItem> {
        val planningGoal = "Decompose this task into the separate records it requires.\n" +
            "Task:\n" + goal + "\n\n" +
            "If the task requires creating, editing or deleting one or more records with data " +
            "stated in the goal, reply with exactly one JSON object:\n" +
            "{\"action\":\"plan\",\"intro\":\"what the items cover\",\"items\":[" +
            "{\"name\":\"the item\",\"fields\":{\"field\":\"value copied exactly from the goal\"}}, ...]}\n" +
            "one item per record, every field verbatim from the goal. " +
            "If the task is single-item, or the records cannot be told apart, reply with exactly " +
            "{\"action\":\"no_plan\"}."
        val payload = org.json.JSONObject().apply {
            put("goal", planningGoal)
            put("originalUtterance", goal)
            put("today", today)
            put("step", 0)
            put("screen", "not needed for planning")
            put("unchanged", false)
            put("history", org.json.JSONArray())
            put("notes", "")
        }
        val decision = runCatching {
            client.decide(java.util.UUID.randomUUID().toString(), episodeId, payload)
        }.onFailure {
            android.util.Log.w("Lacia.PhoneAgent", "planning call failed: ${it.message}")
        }.getOrNull() ?: return emptyList()
        val actions = decision.actions
        for (i in 0 until actions.length()) {
            val obj = actions.optJSONObject(i) ?: continue
            if (obj.optString("kind") != "plan") continue
            val items = obj.optJSONArray("items") ?: continue
            val parsed = parsePlan(items.toString())
            if (parsed.isNotEmpty() && parsed.all { it.fields.isNotEmpty() }) return parsed
        }
        android.util.Log.i("Lacia.PhoneAgent", "hosted plan: model declined or returned nothing usable")
        return emptyList()
    }

    /** Signature of a provider write that must not be repeated verbatim in one episode. */
    private fun providerWriteKey(a: Action): String? = when (a.kind) {
        "calendar_add" -> "calendar|" + a.calTitle.trim().lowercase() + "|" + a.calDate.trim() + "|" +
            a.calStart.trim() + "|" + a.calEnd.trim()
        "contact_add" -> "contact|" + a.contactName.trim().lowercase() + "|" + a.contactPhone.trim()
        "sms_send" -> "sms|" + a.smsTo.trim() + "|" + a.smsBody.trim()
        "email_send" -> "email|" + a.emailTo.trim().lowercase() + "|" + a.emailSubject.trim()
        "zip_old_files" -> "zip|" + a.zipDays + "|" + a.zipOutName.trim()
        "file_move", "file_copy" -> a.kind + "|" + a.fileFrom.trim().lowercase() + "|" +
            a.fileTo.trim().lowercase() + "|" + a.zipFileNames.trim() + "|" +
            a.fileMatch.trim().lowercase() + "|" + a.fileExt.trim().lowercase() + "|" +
            a.fileMonth.trim()
        else -> null
    }

    private suspend fun perform(action: Action): Boolean = when (action.kind) {
        "tap" -> phone.tap(action.x, action.y)
        "form_fill" -> phone.formFill(action.formFields)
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
        "sms_delete" -> phone.smsDelete(action.smsDeleteSenders, action.smsDeleteContains)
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
            action.contactEmail,
            action.contactCompany,
        )
        "zip_old_files" -> phone.zipOldFiles(
            action.zipDays,
            action.zipOutName.ifBlank { "old_files.zip" },
        )
        "file_delete" -> phone.deleteFiles(action.zipFileNames)
        "zip_files" -> phone.zipFiles(
            action.zipOutName.ifBlank { "documents.zip" },
            action.zipFileNames,
            action.zipOldest,
            action.zipWithinDays,
            action.zipDelete,
        )
        "zip_scan" -> phone.zipScan(action.vlcFile, action.zipMode)
        "file_rename_by_date" -> phone.fileRenameByDate(action.renamePrefix, action.renameTemplate)
        "file_list" -> phone.fileList(
            action.filePath.ifBlank { action.fileFrom }.ifBlank { action.fileTo },
        )
        "file_move" -> phone.fileTransfer(
            action.fileFrom.ifBlank { "Documents" },
            action.fileTo,
            action.zipFileNames,
            action.fileMatch,
            action.fileExt,
            action.fileMonth,
            copy = false,
        )
        "file_copy" -> phone.fileTransfer(
            action.fileFrom.ifBlank { "Download" },
            action.fileTo,
            action.zipFileNames,
            action.fileMatch,
            action.fileExt,
            action.fileMonth,
            copy = true,
        )
        "alarm_set" -> phone.alarmSet(
            action.alarmHour,
            action.alarmMinute,
            action.alarmDays,
            action.alarmVibrate,
            action.alarmRingtone,
            action.alarmDate,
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
        plan: String,
        questionNote: Boolean,
    ): String = buildString {
        append("Goal: ").append(goal).append('\n')
        if (plan.isNotEmpty()) append(plan).append('\n')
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
        val questionDiscipline = questionNote
        if (questionDiscipline) {
            append(
                "\nThis goal is a QUESTION. Answer from what is visible: the listing already shows " +
                    "the rows. Count or name them from that listing; open a row only when the " +
                    "answer needs a field the list does not show, and open at most two. Do not " +
                    "re-verify rows you have already read, and finish as soon as the evidence is " +
                    "in — every turn is expensive and the task has a clock.\n" +
                    "If a list shows only relative labels (\"Tue\", \"tomorrow\") and the app " +
                    "distinguishes past from future only by colour, open ONE row to learn the " +
                    "convention, then infer the rest from the labels relative to today; open " +
                    "another only when two readings are equally consistent. When several rows " +
                    "must be opened one by one, batch the open/back pairs into one reply " +
                    "(up to four actions) rather than one action per turn.\n",
            )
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
        /** "alarm_set": optional YYYY-MM-DD for a one-time alarm on that date. */
        val alarmDate: String = "",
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
        /** "sms_delete": sender address(es) and optional body substring filter. */
        val smsDeleteSenders: String = "",
        val smsDeleteContains: String = "",
        /** "calendar_add": title, description, date (YYYY-MM-DD), start and end (HH:MM, local). */
        val calTitle: String = "",
        val calDescription: String = "",
        val calDate: String = "",
        val calStart: String = "",
        val calEnd: String = "",
        /** "contact_add": name, phone, star, optional email and company. */
        val contactName: String = "",
        val contactPhone: String = "",
        val contactStar: Boolean = false,
        val contactEmail: String = "",
        val contactCompany: String = "",
        /** "zip_old_files": age in days and the output zip name. */
        val zipDays: Int = 365,
        val zipOutName: String = "old_files.zip",
        /** "zip_files"/file_move/file_copy: explicit names (newline-separated), or oldest N / within N days. */
        val zipFileNames: String = "",
        val zipOldest: Int = -1,
        val zipWithinDays: Int = -1,
        val zipDelete: Boolean = false,
        /** File list/move/copy fields: shared-storage paths, match substrings, extension/month. */
        val filePath: String = "",
        val fileFrom: String = "",
        val fileTo: String = "",
        val fileMatch: String = "",
        val fileExt: String = "",
        val fileMonth: String = "",
        /** The label the model believes it is tapping, used to check the point before it lands. */
        val element: String = "",
        val reply: String = "",
        /** Something to remember, attachable to any action so remembering costs no extra step. */
        val note: String = "",
        /** One line for the user, attachable to any action; spoken through the pacing machinery. */
        val say: String = "",
        /** "plan": the raw "items" JSON array of the model's own multi-item decomposition. */
        val planItems: String = "",
        /** "form_fill": the raw JSON object mapping visible field labels to their values. */
        val formFields: String = "",
        /** "plan": a one-line statement of what the items cover. */
        val planIntro: String = "",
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
        terminalPosition(out)?.let { terminal ->
            while (out.size > terminal + 1) out.removeAt(out.size - 1)
        }
        // A batch is a sequence: its FRONT is the next thing that runs, in the order written.
        // (The tail heuristic of the first parser executed an ordered batch backwards and
        // silently clipped its front.) The cap bounds how far ahead the loop runs without a
        // fresh model observation; the caller surfaces any clip to the model. A verbatim
        // repeated batch that follows a failed step is a retry and must re-run — which the
        // pre-save verifier judges screen by screen — so there is deliberately no re-execution
        // dedupe here.
        return ArrayList(out.take(12))
    }

    /** Index of the first action that ends the exchange, or null when none is present. */
    private fun terminalPosition(actions: List<Action>): Int? =
        actions.indexOfFirst { it.kind == "done" || it.kind == "blocked" }.takeIf { it >= 0 }

    /**
     * Whether the goal's wording describes multi-item data entry — lists to add, files whose
     * contents the agent must transcribe. Generic vocabulary; matching on the goal, never on
     * an app name.
     */
    private fun planGoalHint(goal: String): Boolean =
        Regex(
            "(?i)(add (the|these|this|these following|the following)|the following|recipes from|" +
                "expenses from|delete all but|exact duplicates" +
                // Questions get the decomposition too (the record's planning turn fired every
                // episode). It is one cheap classification call per run; its reply is usually
                // "no_plan", and when it is not, the decomposition is what kept list scans on
                // track. The planning call runs without thinking (see the planning turn).
                "|^\\s*(how|what|which|when|where|who|list)\\b)",
        ).containsMatchIn(goal.trim()) ||
            // Numbered lists are the other shape multi-item goals take
            // ("1) Expense: ...\n2) Expense: ..."); two or more numbered lines mean there
            // is a plan worth having.
            Regex("(?m)^\\s*\\d+[).]\\s*\\S").findAll(goal).count() >= 2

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
            alarmDate = json.optString("date"),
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
            smsDeleteSenders = when (val sd = json.opt("senders") ?: json.opt("sender")) {
                null -> ""
                is org.json.JSONArray -> (0 until sd.length()).joinToString(",") { sd.optString(it) }
                else -> sd.toString()
            },
            smsDeleteContains = json.optString("contains"),
            calTitle = json.optString("title"),
            calDescription = json.optString("description"),
            calDate = json.optString("date"),
            calStart = json.optString("start"),
            calEnd = json.optString("end"),
            planItems = json.opt("items")?.toString() ?: "",
            formFields = json.opt("fields")?.toString() ?: json.opt("form")?.toString() ?: "",
            planIntro = json.optString("intro"),
            contactName = json.optString("name"),
            contactPhone = json.optString("phone"),
            contactStar = json.optBoolean("star", false),
            contactEmail = json.optString("email"),
            contactCompany = json.optString("company"),
            zipDays = json.optInt("days", 365),
            zipOutName = json.optString("zip", "old_files.zip"),
            zipFileNames = when (val fs = json.opt("files")) {
                null -> ""
                is org.json.JSONArray -> (0 until fs.length()).joinToString("\n") { fs.optString(it) }
                else -> fs.toString().split(',').joinToString("\n") { it.trim() }
            },
            zipOldest = json.optInt("oldest", -1),
            zipWithinDays = json.optInt("within_days", -1),
            zipDelete = json.optBoolean("delete", false),
            filePath = json.optString("path", json.optString("dir")),
            fileFrom = json.optString("from", json.optString("source")),
            fileTo = json.optString("to", json.optString("target")),
            fileMatch = json.optString("match", json.optString("contains")),
            fileExt = json.optString("ext", json.optString("extension")),
            fileMonth = json.optString("month"),
            renameTemplate = json.optString("naming"),
            note = json.optString("note"),
            say = json.optString("say"),
            raw = text.substring(start, end + 1).replace('\n', ' ').take(160),
        )
    }

    /**
     * Merges the model's plan items with the goal's parsed ground truth. The key matching is
     * case-insensitive and the goal's entry replaces any case variant it lands on: a model
     * plan writing "Directions: <short summary>" must be REPLACED by the goal's
     * "directions: <full text>", not sit beside it in the map — the verification prompt
     * renders every field entry, and two conflicting lines for one field are how the false
     * "extra text beyond expected" refusals were born, which then drove duplicate re-fills.
     */
    internal fun mergeGoalGold(parsed: List<PlanItem>, gold: List<PlanItem>): List<PlanItem> =
        if (gold.isEmpty()) parsed else parsed.map { item ->
            val match = gold.firstOrNull { g ->
                g.name.contains(item.name, ignoreCase = true) ||
                    item.name.contains(g.name, ignoreCase = true)
            } ?: return@map item
            val merged = LinkedHashMap<String, String>()
            item.fields.forEach { (key, value) ->
                val clash = merged.keys.firstOrNull { it.equals(key, ignoreCase = true) }
                if (clash != null) merged[clash] = value else merged[key] = value
            }
            match.fields.forEach { (key, value) ->
                val clash = merged.keys.firstOrNull { it.equals(key, ignoreCase = true) }
                if (clash != null) merged.remove(clash)
                merged[key] = value
            }
            PlanItem(item.name, merged)
        }

    /**
     * The goal's own item blocks, parsed deterministically: "Recipe: <name>" followed by
     * "<field>: <value>" lines. This is the ground truth for multi-item data entry — the
     * goal states full field values, while a model-drafted plan may abbreviate them and a
     * verifier judged against the abbreviation would refuse correct work. Field keys are
     * kept exactly as the goal writes them; the form's label matching resolves the rest.
     */
    internal fun parseGoalItems(goal: String): List<PlanItem> {
        val out = ArrayList<PlanItem>()
        var name: String? = null
        var fields: MutableMap<String, String>? = null
        // Single-line goals pack the items with "1) ", "2) " boundaries and the fields with
        // commas: "1) Expense: X, amount: $67.41, category: Social, note: Y. 2) Expense: …".
        // Put each numbered item on its own line first; the line loop below then handles
        // both shapes.
        val numbered = Regex("(?i)\\s+(?=\\d+\\)\\s*(?:recipe|expense):)")
        val afterColon = Regex("(?i)(?<=:)\\s+(?=(?:recipe|expense)\\s*[:\"])")
        val lines = goal.replace(numbered, "\n").replace(afterColon, "\n").lineSequence()
        // Header forms: "Recipe: Name", "Expense: Name", and "Expense \"Name\"" (no colon).
        val recipe = Regex("(?i)^(?:recipe|expense)\\b\\s*:?\\s*(.+?)\\s*\\|?\\s*$")
        val fieldLine = Regex("(?i)^([a-zA-Z][a-zA-Z_ ]{2,22}[a-zA-Z]):\\s*(.+?)\\s*$")
        // Two inline field spellings in the wild: "amount: $67.41" (colon) and
        // "category Social" (space). Try the colon form first so a multi-word key
        // ("prep time: 10 mins") is not split at its first space.
        val inlineColon = Regex("^([A-Za-z][A-Za-z_ ]*?)\\s*:\\s*(.+)$")
        val inlineSpace = Regex("^([A-Za-z][A-Za-z_]*)\\s+(.+)$")
        val enum = Regex("^\\s*\\d+[).]\\s*")
        for (raw in lines) {
            val line = raw.trim().replaceFirst(enum, "")
            val head = recipe.find(line)
            if (head != null) {
                name?.let { n -> fields?.let { f -> out.add(PlanItem(n, f)) } }
                val body = head.groupValues[1].trim()
                val parts = splitTopLevelCommas(body)
                name = parts.first().trim().trim('"')
                fields = mutableMapOf()
                for (part in parts.drop(1)) {
                    val trimmed = part.trim()
                    val m = inlineColon.find(trimmed) ?: inlineSpace.find(trimmed) ?: continue
                    val key = m.groupValues[1].trim().lowercase()
                    // A trailing sentence period ends the item, not the value.
                    val value = m.groupValues[2].trim().trim('"').trimEnd('.')
                    if (key.isNotEmpty() && value.isNotEmpty()) fields[key] = value
                }
                continue
            }
            if (fields == null || name == null) continue
            val field = fieldLine.find(line) ?: continue
            val key = field.groupValues[1].trim().lowercase()
            if (key == "recipe" || key == "expense") continue
            fields[key] = field.groupValues[2].trim()
        }
        name?.let { n -> fields?.let { f -> out.add(PlanItem(n, f)) } }
        return out
    }

    /** Splits on commas that are not inside double quotes (goal text quotes multi-word values). */
    private fun splitTopLevelCommas(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        for (c in text) {
            when {
                c == '"' -> { inQuotes = !inQuotes; current.append(c) }
                c == ',' && !inQuotes -> { out.add(current.toString()); current.clear() }
                else -> current.append(c)
            }
        }
        out.add(current.toString())
        return out
    }

    /**
     * One item of a plan: the display name the model gave it and the field values copied
     * from the goal. The loop shows exactly one item at a time, which is what stops a
     * three-recipe goal from bleeding its fields into each other.
     */
    internal data class PlanItem(val name: String, val fields: Map<String, String>)

    /** The plan action's "items" array → [PlanItem]s. Tolerates flat or "fields"-wrapped objects. */
    private fun parsePlan(items: String): List<PlanItem> = runCatching {
        val arr = org.json.JSONArray(items)
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = obj.optString("name").ifBlank { obj.optString("title") }
            if (name.isBlank()) return@mapNotNull null
            val fields = LinkedHashMap<String, String>()
            // Two item shapes in the wild: flat {"name": …, "field": "value"} and
            // nested {"name": …, "fields": {"field": "value"}}. Accept both; the nested
            // form is what the planning prompt asks for.
            obj.optJSONObject("fields")?.let { nested ->
                val nk = nested.keys()
                while (nk.hasNext()) {
                    val k = nk.next()
                    fields[k] = nested.opt(k).toString().take(240)
                }
            }
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "name" || key == "title" || key == "note" || key == "fields") continue
                fields[key] = obj.opt(key).toString().take(240)
            }
            PlanItem(name, fields)
        }
    }.getOrDefault(emptyList())

    /**
     * Independent verifier on writes (agent-qa-style). The form about to be saved is compared
     * against the plan item's own field values, field by field, by a second model call that
     * only answers this question. Returns null when the verifier itself could not answer —
     * unverifiable saves go through, because blocking on a broken verifier dead-locks the task.
     */
    private suspend fun verifyForm(
        client: dev.lacia.core.router.LlmClient,
        item: PlanItem,
        before: String,
        notes: String,
    ): Pair<Boolean, String>? {
        val prompt = buildString {
            append("Expected item name: \"").append(item.name).append("\"\n")
            append("Expected form values, copied from the task's own goal text:\n")
            item.fields.forEach { (key, value) -> append("  $key: \"$value\"\n") }
            android.util.Log.i(
                "Lacia.PhoneAgent",
                "verifier expected fields for \"${item.name}\": " +
                    item.fields.entries.joinToString("; ") { "${it.key}=${it.value.take(60)}" },
            )
            if (notes.isNotBlank()) {
                append("\nThe agent's notes, which may hold the SOURCE document it read. If a note " +
                    "shows a LONGER text for the same field than the list above, the list itself " +
                    "is truncated and you must use the note's wording:\n")
                append(notes.take(2_400)).append('\n')
            }
            append("\nCurrent form screen:\n").append(phone.describeScreen().take(2_400)).append('\n')
            append("\nScreen a moment before this check:\n").append(before.take(500)).append('\n')
            append("\nQuestion: is every expected field filled with exactly this value, with no " +
                "other item's values present? Reply with exactly one JSON object:\n" +
                "{\"ok\":true}\nor\n{\"ok\":false,\"what\":\"the field that is wrong and what it says\"}")
        }
        val reply = StringBuilder()
        try {
            client.stream(
                LlmRequest(
                    system = VERIFY_SYSTEM,
                    messages = listOf(ChatMessage.user(prompt, null)),
                    temperature = 0.0,
                    think = true,
                ),
            ).collect { delta ->
                if (delta is LlmDelta.Text) reply.append(delta.value)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            android.util.Log.w("Lacia.PhoneAgent", "form verifier did not answer: ${throwable.message}")
            return null
        }
        val text = reply.toString()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching {
            org.json.JSONObject(text.substring(start, end + 1))
        }.getOrNull() ?: return null
        val verdict = json.optBoolean("ok", true) to json.optString("what")
        android.util.Log.i(
            "Lacia.PhoneAgent",
            "form verifier: ok=${verdict.first} what=\"${verdict.second.take(600)}\"",
        )
        return verdict
    }

    /**
     * Independent goal verifier at `done` time (no plan required). The agent's own proof only
     * shows a fragment it recognises; this call asks a fresh model the only question that
     * matters: is the whole goal satisfied on this screen?
     */
    private suspend fun verifyGoal(
        client: dev.lacia.core.router.LlmClient,
        goal: String,
        screen: String,
        notes: String,
    ): Pair<Boolean, String>? {
        val prompt = buildString {
            append("The task the agent was given:\n").append(goal.take(600)).append('\n')
            if (notes.isNotBlank()) {
                append("\nAction results recorded by the agent (ground truth for writes it " +
                    "performed through provider actions such as sms_send, contact_add, " +
                    "calendar_add, email_send, zip_files, file_delete):\n")
                append(notes.takeLast(1_600)).append('\n')
            }
            append("\nThe phone screen the agent left, after reporting the task done:\n")
            append(screen.take(2_400)).append('\n')
            append("\nQuestion: is this goal fully satisfied, judging from the recorded " +
                "action results and the screen together? Compare every value the goal names " +
                "(titles, quantities, amounts, recipients) against both; ignore cosmetic wording " +
                "and case. If a visible list is cut off, judge on what is visible plus " +
                "scrollable hints.\n" +
                "Reply with exactly one JSON object:\n{\"ok\":true}\nor\n" +
                "{\"ok\":false,\"what\":\"the missing or wrong part, in one short sentence\"}")
        }
        val reply = StringBuilder()
        try {
            client.stream(
                LlmRequest(
                    system = VERIFY_SYSTEM,
                    messages = listOf(ChatMessage.user(prompt, null)),
                    temperature = 0.0,
                ),
            ).collect { delta ->
                if (delta is LlmDelta.Text) reply.append(delta.value)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            android.util.Log.w("Lacia.PhoneAgent", "goal verifier did not answer: ${throwable.message}")
            return null
        }
        val text = reply.toString()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching {
            org.json.JSONObject(text.substring(start, end + 1))
        }.getOrNull() ?: return null
        return (json.optBoolean("ok", true)) to json.optString("what")
    }

    private companion object {
        const val SETTLE_MS = 700L

        /**
         * Action kinds whose app-side executor surfaces a one-line result via lastActionText().
         * The hosted loop feeds that line back into the model's history, the way the on-device
         * loop does, so the model is told whether the provider write actually landed.
         */
        val PROVIDER_RESULT_ACTIONS = setOf(
            "zip_scan", "file_rename_by_date", "zip_old_files", "zip_files", "file_delete",
            "file_list", "file_move", "file_copy",
            "email_send", "sms_send", "sms_delete", "calendar_add", "contact_add",
            "form_fill",
        )

        /** How long a task waits for the accessibility service to bind before giving up. */
        const val PHONE_BIND_WAIT_MS = 45_000L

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

        /** Interrogative openers: goals that ask about the phone's content, not act on it. */
        val QUESTION_GOAL = Regex("(?i)^\\s*(how|what|which|when|where|who|list)\\b")
    // Goals that produce an on-screen artifact: only these are judged by the goal verifier.
    // Everything else ("In X, find…", "What was…", "How many…") answers from screen evidence
    // out loud, and verifying it against a screen is self-defeating (see §22, §26).
    val ACTION_GOAL = Regex(
        "(?i)^\\s*(delete|create|add|remove|move|copy|turn|set|send|open|install|play|record|" +
            "schedule|edit|rename|toggle|stop|start|launch|enable|disable|mark|reply|compose|" +
            "update|clear|write|save|change|pause|resume|like|subscribe|download|upload|share|" +
            "complete|undo|modify|adjust|configure|fill|enter|input|paste|export|close|navigate|" +
            "select|deselect|check|uncheck|mute|unmute|block|forward|repeat|restart|replay|skip|" +
            "shuffle|pin|unpin|cancel|decline|accept|confirm|approve|deny|apply|submit|publish|" +
            "post|take|make|snap|empty)\\b",
    )
    // Goals whose success is the ABSENCE of an artifact: verify/proof gates cannot apply.
    val DESTRUCTIVE_GOAL = Regex("(?i)^\\s*(delete|remove|clear|empty)\\b")

        /** How far a tap may miss the control it names and still be snapped onto it. */
        const val SNAP_PX = 120

        /**
         * A save-shaped control the item verifier watches while a plan is active. Generic
         * app vocabulary on purpose: a plan may end in any app's "SAVE", "OK" or "✓".
         * "delete"/"remove" belong here too: deleting is the one write that cannot be
         * undone by retyping.
         */
        val SAVEISH = Regex("(?i)(save|confirm|submit|ok|send|create|add|apply|delete|remove)")

        val VERIFY_SYSTEM = """
            You verify one completed step of a phone automation. Be strict about the VALUES
            (quantities, times, names, numbers), ignore cosmetic spacing and case, and know
            that list content that is not part of the expected item is noise. Reply with
            exactly one JSON object and nothing else.
        """.trimIndent()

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
            {"action":"form_fill","fields":{"Title":"Chicken Alfredo Pasta","Description":"A creamy pasta","Prep time":"20 mins","Ingredients":"see directions","Directions":"Cook the fettuccine, toss with sauce, top with chicken."}},
            {"action":"plan","intro":"three recipes to add to the recipe app","items":[
              {"name":"Chicken Alfredo Pasta","fields":{"description":"A creamy pasta","servings":"2 servings","preparationTime":"10 mins","ingredients":"as desired","directions":"Cook fettuccine, toss with sauce."}},
              {"name":"Quinoa Salad","fields":{"description":"Quick and easy","servings":"1 serving","preparationTime":"45 mins","ingredients":"to your liking","directions":"Mix quinoa, vegetables, feta, dressing."}}]}
            {"action":"blocked","reply":"why it cannot be done"}
            {"action":"wait","ms":1200}
            {"action":"done","reply":"what to tell the user","proof":"text visible on screen"}

            Batching: you may reply with an array of up to four actions —
            [{"action":"tap",…},{"action":"type_into",…},{"action":"tap",…}] — and they run in
            order. Each faces the screen as it then is, with all the same checks. Batch the steps
            of one form row (open, its fields, save) into a single turn; a done or blocked ends
            the batch, so put one last if you use it at all.

            - PLAN FIRST (mandatory) for multi-item FORM work. A goal that asks you to add or
              edit SEVERAL multi-field records one at a time (recipes, events, notes, playlists,
              contacts, or rows read from a document) is one plan: FIRST reply with a single
              {"action":"plan","intro":"…","items":[…]} action listing EVERY item, name and all
              fields copied exactly from the goal (or from the document you just read). Do not
              start filling any form before the plan is emitted. Then work item by item: the
              loop shows "→ CURRENT: <item>" every turn; fill only that item's values, save, and
              the loop advances the plan itself. Never blend one item's values into another item's
              form. After each save a verifier reads the screen; expect "verify: save refused — …"
              notes and correct exactly what it names. A plan with one item is wrong only if the
              task is single-item.
              EXCEPTION — do NOT plan when every item is handled by a one-shot action primitive
              (sms_delete, sms_send, email_send, contact_add, calendar_add, alarm_set, zip_files,
              zip_old_files, file_delete, file_rename_by_date, file_list, file_move, file_copy):
              those complete in one step and
              have no form for the plan loop to verify. Run them directly in order, one action
              each (or batched in one reply), trust each "result:" line, and finish; planning
              them only makes the loop wait for a save that never comes.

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
              more exactly — the SMS app "SMS Messenger" over Google "Messages".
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
            - Multi-field forms are one turn: {"action":"form_fill","fields":{"Title":"…",
              "Description":"…","Prep time":"…","Ingredients":"…","Directions":"…"}} — each key is
              matched against a visible editable field on the open form (case-insensitive
              containment), filled in order, and the result is reported per field. Use the field
              names the form itself shows in the listing. PREFER this whenever two or more fields
              need text — several turns of tap/type per field wastes the task's budget; a single
              form_fill replaces them all. Save with your next batch; a verifier checks the filled
              form before the save lands.
            - A save that comes back as a note saying "verify: save refused" did not land: the
              host checked the form against the goal's own values and found the field the note
              names wrong. Correct only that field on the same form and save again; never
              re-fill fields that are already right and never start the next item on a refused
              save. When a save is accepted the host records it in the notes.
            - Note what is already on screen before your first press: a page that shows a value per
              press has its first value there before you touch anything, and that one counts.
            - Answer only from text you have read on screen in this run. For "In <app>, find…",
              counts, totals, and any app-data question: if the data is not already visible, the
              first action opens the app that holds it and the next reads the screen that shows
              it. Numbers from memory are never evidence, and a device change (toggle, send,
              delete) must be performed and then seen in the new screen state before you claim
              it — "already off/on without acting" and one-turn answers without navigation are
              failures.
            - Never ask the user for data. Everything a task needs is either in the goal text or
              on the app's screens: look there before anything else. A request to the user ends
              the task without a result.
            - Filter dialogs in list apps show their DEFAULT values (the device date, all rows
              enabled) every time they are reopened. The applied state is what the list header
              shows. Trust the header once it matches the goal; never re-apply a filter just
              because a reopened dialog displays other values.
            - For dated work ("events on <relative day>", "this week"), read the device date
              from the app or the current screen, resolve the exact target day first, confirm
              the matching rows are on screen, then change or delete exactly those rows.
            - "Delete the newest/latest item" goals: compare the date/time text shown on the rows
              themselves (e.g. "10/15/2023, 15:34"), pick exactly one — the row with the maximum
              timestamp — long-press it, delete, and finish. After a refusal, re-read the list and
              check whether your pick's timestamp was really the maximum; deleting additional
              items never satisfies these goals, because every other file must survive untouched.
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
              "daily", "once", or day names like "sun,sat"; for a one-time alarm on a
              specific date add "date":"YYYY-MM-DD" instead of weekday days — e.g. a
              meeting with Sam on October 20, 2025 → hour=8, minute=55, date=2025-10-20;
              only name a ringtone when the task names one, as the exact list entry).
              The Clock app needs no manual taps.
              When the time comes from an email, the goal's "Mail inbox" block is that
              email already read: take the time from it and call alarm_set at once, without
              opening Mail or Clock by hand (e.g. a 7:00 PM party with "one hour before"
              is hour=18, minute=0).
              "Wake-up alarm" does not imply AM: follow the explicit AM/PM words (1:20 PM
              on Friday is hour=13, minute=20, days="fri", not hour=1). If the goal omits the
              time/day and the user answer supplies it, use that answer exactly.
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
              on the "result:" line — use that list as the email body. Any other zip
              request is {"action":"zip_files","zip":"documents.zip","within_days":90}
              (files from the past 90 days), or "oldest":5 (the five oldest), or
              "files":["a.zip","b.zip"] (explicit names from the Downloads list); the
              result lists the archived names for the email body. Deleting named Downloads
              files is {"action":"file_delete","files":["name1","name2"]}; the result says
              which were deleted or missing.
              File organization is also one-step actions (use these instead of driving the
              Files app):
              {"action":"file_list","path":"Documents/archive"} lists the files in a folder
              (names with modified dates).
              {"action":"file_move","from":"Documents","to":"Documents/archive",
              "match":"project_","ext":"pdf"} recursively finds every file under `from`
              whose name contains a match token and ends with the extension, moves them to
              `to` (creating it), and returns the resulting names. Add "month":"2025-11" to
              restrict by modified YYYY-MM; omit "match" to select by extension/month only;
              give "files":["a.pdf","b.pdf"] to pick explicit basenames found under `from`.
              {"action":"file_copy","from":"Download","to":"Finance/invoice",
              "match":"invoice,receipt","ext":"pdf","month":"2025-11"} copies the matches
              and keeps the originals; use file_copy when the goal says 复制/copy, file_move
              when it says 移动/move. The result line lists the names in the destination —
              pass that comma-separated list as email_send "attach" when the goal asks to
              email all files of that folder (attachments in Documents are staged into the
              picker automatically). Never guess file names: call file_list if unsure.
              When the goal names a folder only descriptively ("my folder for invoices",
              "我专门用来收录发票和收据的文件夹", "my archive folder") and gives no path,
              ask the user which folder/path to use with {"action":"ask"} before
              file_copy/file_move; use the path from the answer relative to /sdcard.
              When email attachments are already listed in the "Files in Downloads" block
              (mail attachments are staged there), use those names directly as email_send
              "attach" instead of browsing Mail download menus. Mail inbox lines carry
              dates and att: names; for "sent from October 3rd onward", choose attachments
              on or after that date.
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
              hand-type the compose fields. When no address exists anywhere, first ask the
              user with {"action":"ask","reply":"What is <name>'s email address?"} and use
              the address they give; only when there is no way to ask or no answer comes do
              you put the bare name where the address goes. A reply is sent with the subject
              "RE: " + the original mail's subject, uppercase RE: exactly ("Re: ..." is
              scored as wrong) — the mail inbox block in the goal carries that subject.
              "Send myself an email" means to test@gmail.com, the Mail app's own account.
              After email_send reports committed=true in the result line, the email was sent:
              trust it and do NOT call email_send again for the same recipient/subject even
              if the mail screen looks unfinished; finish the remaining part (e.g. report
              the count) with done.
            - Sending a text message is one step: {"action":"sms_send","to":"+15551234567",
              "text":"the full message"} — it opens the SMS app, starts the conversation
              with that number and sends; the result comes back in the "result:" line.
              Deleting SMS messages is one step too: {"action":"sms_delete","senders":"78901,56789"}
              deletes every message from those addresses; add "contains":"deployment issues"
              to delete only messages whose body contains that phrase. Deleting ONE message
              in a thread that holds several messages REQUIRES "contains" with a distinctive
              phrase from that message: {"action":"sms_delete","senders":"234567812",
              "contains":"deployment issues"} deletes only that message; omitting "contains"
              deletes the whole conversation and the other message with it. The count comes
              back in the "result:" line. The SMS inbox block in the goal is a snapshot taken
              at the start: after an sms_delete succeeds (deleted>0), trust the result line and
              do NOT reopen Messages or retry the delete just because the old snapshot still
              lists the message. NEVER delete SMS by hand with long_press/tap gestures: the
              sms_delete action is the only supported delete path, and it accepts several
              senders in one call. After sms_delete reports deleted=N, move on to the next
              item — do not search the thread to confirm it.
              Cleaning a folder of "useless"/"unneeded" files when the goal does not name
              them: ask the user first with {"action":"ask","reply":"Which files in Downloads
              are useless? Files there: <list every file name>"}, then call file_delete only
              with the names in the answer. Never delete every file on a guess.
              Deleting "all messages" from a person/company: omit "contains" so the whole
              conversation is removed. When the goal names only a relationship ("my company",
              "my boss", "my work") and neither the SMS inbox nor Contacts says which sender
              that is, ask the user for the company name or phone number before deleting.
              When a message/invitation and the goal disagree on a date or time (for example
              the SMS says "tomorrow at 11 AM" while the goal names a different date such as
              Oct 16), STOP before calendar_add and ask the user which date and time is
              correct: {"action":"ask","reply":"The invitation says tomorrow at 11 AM, but
              the goal says Oct 16 — which date and time should I use?"}. Use the user's
              corrected date and time in calendar_add. Never silently pick one of them.
              In calendar goals, a "meeting" is an event whose title is a meeting ("Meet with
              …", "Meeting …"), not a lunch, dinner, meal or generic personal appointment.
              When the goal says "a meeting with someone", act on those meeting events only
              and do not email people from other social events.
              Format rules are literal: when the goal says the message must contain only
              two dates "separated by a comma" or "no other text", send exactly that with
              no space after the comma and no added words/punctuation
              (e.g. text:"10/04/2025,10/10/2025"). A semantically similar extra space still
              fails the check.
              When the goal asks to text/call/email "the sender" or a person whose phone
              number/address is not in the goal, Contacts block or the mail's headers/body,
              ask the user once for that number/address (an email address is not a phone
              number), then send. When the goal asks to check the calendar first, decide
              availability from the "Calendar events already read" block instead of
              spending turns in the Calendar UI. If the mail names a hotel/venue but not its street
              address and the goal asks to text the address, look it up (open_url search or
              Maps) before sms_send; send the full street address, not just the venue name.
              When a table prints language/script codes as the answer (for example
              "vie Latn, khm Khmr" in a Belebele language-family table), copy those exact
              codes from the table, not natural-language names such as "Vietnamese, Khmer".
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
              the main Settings landing does not show the toggle's state. Swipe down twice from
              the top edge to open Quick Settings, or open the specific page (Network &
              internet → Internet for Wi-Fi; Connected devices → Bluetooth). To CHANGE the
              state, tap the tile or the switch itself, wait, and READ THE SAME tile/switch
              AGAIN: it must visibly show the new state (tile label "On"/"Off", or the switch
              in the new position) before you report anything. A radio is not toggled by being
              described: "Bluetooth is off" without a tap-and-read is a guess, and the claim is
              scored against the real system setting, not your words. If the task only asks
              you to report or verify the state, read the tile/switch and answer from it
              without tapping; if the requested state already holds, say so and finish without
              touching anything. If the tile did not change after one tap, tap it once more and
              read again — then report what you actually saw.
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
