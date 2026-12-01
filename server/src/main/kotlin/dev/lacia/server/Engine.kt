package dev.lacia.server

/**
 * The hosted decision engine: one decide call in, actions out.
 *
 * Errors typed exactly as the contract's classes, so the handler's mapping is one-to-one.
 */
sealed class DecideError(message: String) : Exception(message) {
    /** The model did not answer at the transport level after the server's own 3 attempts. */
    object ModelUnreachable : DecideError("model did not answer")

    /** The model answered with an HTTP status error; [hadImage] echoes the request's screenshot. */
    class ModelError(val hadImage: Boolean) : DecideError("model returned an HTTP status error")
}

interface DecideEngine {
    fun decide(request: DecideRequest): Decided
}

/**
 * The full interim engine: prompt from the shared-shape builder, one model call with the
 * loop's retry semantics, the in-house parse. All interim parts are marked as such and
 * are replaced by core/agent pieces at Phase 1; the contract fixtures keep every one of
 * them honest until then.
 */
class ModelDecideEngine(private val client: ModelClient) : DecideEngine {

    override fun decide(request: DecideRequest): Decided {
        val installed = request.installedApps.orEmpty()
            .distinct()
            .sorted()
            .joinToString(", ")
            .take(1_500)
        val browsers = request.browsers.orEmpty().joinToString(", ").take(300)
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
        )

        val reply = completeWithRetry(prompt, request.screenshotJpeg)
        val parsed = ActionsInterim().parseModelReply(reply)
        return Decided(parsed.actions, parsed.rawReply)
    }

    /**
     * The loop's retry semantics, now server-owned: 3 attempts for transport failures,
     * 600 ms before the second and 1 500 ms before the third, and an HTTP status error
     * fails immediately without a retry.
     */
    private fun completeWithRetry(prompt: String, screenshot: String?): String {
        var reply: String? = null
        for (tryIndex in 1..3) {
            try {
                reply = client.complete(INTERIM_SYSTEM_PROMPT, prompt, screenshot)
                break
            } catch (http: ModelHttpError) {
                throw DecideError.ModelError(hadImage = screenshot != null)
            } catch (transport: ModelTransportError) {
                if (tryIndex == 3) throw DecideError.ModelUnreachable
                Thread.sleep(if (tryIndex == 1) 600L else 1_500L)
            }
        }
        return reply ?: error("retry loop exited without a reply or an error")
    }
}
