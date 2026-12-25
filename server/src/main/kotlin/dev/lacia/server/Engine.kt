package dev.lacia.server

/**
 * The hosted decision engine: one decide call in, actions out.
 *
 * Errors typed exactly as the contract's classes, so the handler's mapping is one-to-one.
 * Every decide call emits an [EngineTrace] through its trace hook — prompt, reply and
 * model latency — which is what episode logging reads; the engine itself writes nothing
 * to disk, so tests can run it without a filesystem.
 */
sealed class DecideError(message: String) : Exception(message) {
    /** The model did not answer at the transport level after the server's own 3 attempts. */
    object ModelUnreachable : DecideError("model did not answer")

    /** The model answered with an HTTP status error; [hadImage] echoes the request's screenshot. */
    class ModelError(val hadImage: Boolean) : DecideError("model returned an HTTP status error")
}

/** What a decide call actually did: the observation for one episode step, verbatim. */
data class EngineTrace(
    val prompt: String,
    /** The model's content, when an answer with content arrived at all. */
    val reply: String?,
    /** Duration of the model call that settled the attempt; null on failure. */
    val modelMs: Long?,
    /** Model-reported token usage, when the provider reports it at all. */
    val promptTokens: Int?,
    val completionTokens: Int?,
    val outcome: Outcome,
    /** A short error context for the non-OK outcomes. */
    val detail: String?,
) {
    enum class Outcome {
        /** Parsed or not, the model answered and the server returned 200. */
        OK,
        /** The model returned an HTTP status error (contract class modelError). */
        MODEL_ERROR,
        /** The model was unreachable after the server's own 3 attempts. */
        MODEL_UNREACHABLE,
        /** An unexpected bug somewhere between prompt and parse (contract class serverError). */
        INTERNAL,
    }
}

interface DecideEngine {
    fun decide(request: DecideRequest, trace: ((EngineTrace) -> Unit)? = null): Decided
}

/**
 * The full interim engine: prompt from the shared-shape builder, one model call with the
 * loop's retry semantics, the in-house parse. All interim parts are marked as such and
 * are replaced by core/agent pieces at Phase 1; the contract fixtures keep every one of
 * them honest until then.
 */
class ModelDecideEngine(private val client: ModelClient) : DecideEngine {

    private fun log(line: String) {
        println("verify " + java.time.LocalTime.now() + " " + line)
    }

    override fun decide(request: DecideRequest, trace: ((EngineTrace) -> Unit)?): Decided {
        val installed = request.installedApps.orEmpty()
            .distinct()
            .sorted()
            .joinToString(", ")
            .take(1_500)
        val browsers = request.browsers.orEmpty().joinToString(", ").take(300)
        // The plan block the on-device loop prepends when a plan is active: the hosted
        // request only carries the current item, which is enough for the working half.
        val planBlock = request.plan?.let { plan ->
            buildString {
                append("Working plan — item ${plan.index + 1} of ${plan.total}:\n")
                append("→ CURRENT: ").append(plan.name)
                if (plan.fields.isNotEmpty()) {
                    append(" — fill EXACTLY: ")
                    append(
                        plan.fields.entries.joinToString("; ") { (k, v) -> "$k = \"$v\"" },
                    )
                }
                append('\n')
                append("  Fill this item's fields with only these values, save, then\n")
                append("  continue to the next item. Never use another item's values.\n")
            }
        } ?: ""
        val prompt = buildPrompt(
            goal = request.goal,
            original = request.originalUtterance.takeIf { it.isNotBlank() && it != request.goal },
            today = request.today,
            installed = installed,
            browsers = browsers,
            screen = request.screen,
            history = request.history.joinToString("\n"),
            notes = request.notes,
            unchanged = request.unchanged,
            screenshotAttached = request.screenshotJpeg != null,
            planBlock = planBlock,
        )

        var reply: String? = null
        var modelMs: Long? = null
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var outcome = EngineTrace.Outcome.INTERNAL
        var detail: String? = null
        try {
            val settled = completeWithRetry(prompt, request.screenshotJpeg) { settledMs -> modelMs = settledMs }
            reply = settled.content
            promptTokens = settled.promptTokens
            completionTokens = settled.completionTokens
            outcome = EngineTrace.Outcome.OK
            val parsed = ActionsInterim().parseModelReply(reply)
            val formOutcome = FormVerifier.evaluate(
                parsed.actions,
                request.goal,
                request.notes,
                request.screen,
                request.plan,
            ) { verifyPrompt ->
                try {
                    completeVerifyWithRetry(FormVerifier.system(), verifyPrompt, think = true).content
                } catch (e: Exception) {
                    null // verifier unreachable: fail open, the save goes through
                }
            }
            request.plan?.let { plan ->
                if (formOutcome.engaged) {
                    log("form verifier engaged: item ${plan.index + 1}/${plan.total} (${plan.name}) -> "
                        + if (formOutcome.refused) "REFUSED: ${formOutcome.what.take(160)}" else "ok")
                }
            }
            val afterFormCheck = formOutcome.actions
            val actions = DoneVerifier.apply(
                afterFormCheck,
                request.goal,
                request.notes,
                request.screen,
            ) { verifyPrompt ->
                try {
                    completeVerifyWithRetry(DoneVerifier.system(), verifyPrompt).content
                } catch (e: Exception) {
                    null // verifier unreachable: fail open, the done stands
                }
            }
            return Decided(actions, parsed.rawReply)
        } catch (http: ModelHttpError) {
            outcome = EngineTrace.Outcome.MODEL_ERROR
            detail = "HTTP ${http.status}: ${http.message?.take(160)}"
            throw DecideError.ModelError(hadImage = request.screenshotJpeg != null)
        } catch (transport: ModelTransportError) {
            outcome = EngineTrace.Outcome.MODEL_UNREACHABLE
            detail = transport.message?.take(200) ?: "unreachable after 3 attempts"
            throw DecideError.ModelUnreachable
        } finally {
            trace?.invoke(
                EngineTrace(
                    prompt = prompt,
                    reply = reply,
                    modelMs = modelMs,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    outcome = outcome,
                    detail = detail,
                ),
            )
        }
    }

    /**
     * The loop's retry semantics, now server-owned: 3 attempts for transport failures,
     * 600 ms before the second and 1 500 ms before the third, and an HTTP status error
     * fails immediately without a retry.
     */
    private fun completeWithRetry(prompt: String, screenshot: String?, onSettled: (Long) -> Unit): ModelReply =
        completeWithRetry(INTERIM_SYSTEM_PROMPT, prompt, screenshot, onSettled)

    /** Verifier call: temperature 0.0 (and optional thinking), same retry policy. */
    private fun completeVerifyWithRetry(system: String, prompt: String, think: Boolean? = null): ModelReply {
        for (tryIndex in 1..3) {
            try {
                return client.completeForVerify(system, prompt, think)
            } catch (http: ModelHttpError) {
                throw http
            } catch (transport: ModelTransportError) {
                if (tryIndex == 3) throw transport
                Thread.sleep(if (tryIndex == 1) 600L else 1_500L)
            }
        }
        error("verify retry loop exited without a reply or an error")
    }

    private fun completeWithRetry(system: String, prompt: String, screenshot: String?, onSettled: (Long) -> Unit): ModelReply {
        var reply: ModelReply? = null
        for (tryIndex in 1..3) {
            val callStart = System.nanoTime()
            try {
                reply = client.complete(system, prompt, screenshot)
                onSettled((System.nanoTime() - callStart) / 1_000_000)
                break
            } catch (http: ModelHttpError) {
                throw http
            } catch (transport: ModelTransportError) {
                if (tryIndex == 3) throw transport
                Thread.sleep(if (tryIndex == 1) 600L else 1_500L)
            }
        }
        return reply ?: error("retry loop exited without a reply or an error")
    }
}
