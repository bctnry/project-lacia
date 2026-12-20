package dev.lacia.core.router

import dev.lacia.skills.Args
import dev.lacia.skills.ToolSchema
import kotlinx.coroutines.flow.Flow

/**
 * The slow path.
 *
 * Deliberately an interface with no implementation: provider choice (a hosted model, a
 * self-hosted one, or nothing at all for the first month) should not leak into the router.
 *
 * Streaming is required rather than optional. A non-streaming client adds its whole completion
 * time to first audio, which is the difference between a 1 s reply and a 4 s one.
 */
interface LlmClient {

    /**
     * Text and tool-call deltas as they arrive. Implementations are expected to emit
     * [LlmDelta.Text] incrementally, not as one chunk at the end.
     */
    fun stream(request: LlmRequest): Flow<LlmDelta>
}

data class LlmRequest(
    val system: String,
    val messages: List<ChatMessage>,
    /** Name/schema pairs from [dev.lacia.skills.SkillRegistry.toolSchemas]. */
    val tools: List<Pair<String, ToolSchema>> = emptyList(),
    /** Per-call sampling temperature when a call needs more determinism than the client default. */
    val temperature: Double? = null,
    /** Per-call reasoning toggle for models whose "think" mode improves structured parsing. */
    val think: Boolean? = null,
)

data class ChatMessage(
    val role: Role,
    val content: String,
    /**
     * JPEG of the screen, for models that can look at one.
     *
     * Only the phone agent attaches an image, and only where the device can produce one: Android
     * 11 and later let an accessibility service take a screenshot. A model that cannot read it
     * fails the request, which the caller treats as "use the text listing only".
     */
    val imageJpeg: ByteArray? = null,
) {
    enum class Role { USER, ASSISTANT }

    companion object {
        fun user(content: String, imageJpeg: ByteArray? = null) =
            ChatMessage(Role.USER, content, imageJpeg)

        fun assistant(content: String) = ChatMessage(Role.ASSISTANT, content)
    }
}

sealed interface LlmDelta {
    data class Text(val value: String) : LlmDelta

    /** The model wants a skill run. [args] is already parsed against that skill's schema. */
    data class ToolCall(val name: String, val args: Args) : LlmDelta
}
