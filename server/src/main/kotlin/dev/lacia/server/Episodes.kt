package dev.lacia.server

import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/**
 * Server-side episode logging (HOSTED_LOOP_PLAN.md §4): one JSON file per decide call,
 * grouped into `episodes/<episodeId>/`, carrying the verbatim prompt, the model's reply,
 * the actions as decided, both latencies, and the request as received.
 *
 * Opt-in and, for now, plaintext: episode logs are the iteration/dataset surface, and
 * they contain exactly the personal content the rest of this plan treats carefully.
 * They exist only when [episodesDir] is set (`LACIA_EPISODES_DIR`), the personal
 * self-host mode; Hosted-mode logging switches to Layer B ciphertext at Phase 2d, and
 * Layer B's user-held keys make even the operator unable to read these files silently.
 * Clients that want nothing stored simply do not get an episode-logging server.
 */
class EpisodeLogger(private val episodesDir: Path) {

    fun writeEpisodeStep(episodeId: String, requestId: String, step: Int, record: JSONObject, sealTo: ByteArray? = null) {
        val dir = episodesDir.resolve(safePathComponent(episodeId.ifBlank { requestId }).ifBlank { "unattributed" })
        val fileName = "step-%04d-%d.json".format(step, System.currentTimeMillis())
        Files.createDirectories(dir)
        val recordBytes = record.toString().toByteArray(Charsets.UTF_8)
        if (sealTo == null) {
            // plaintext diagnostics (opt-in via X-Lacia-Diagnostics) or devices that
            // paired without a Layer B key: the artifact is readable as-is.
            Files.write(dir.resolve(fileName), recordBytes)
            return
        }
        // Layer B (§7): seal to the device's own key — the server writes ciphertext it
        // cannot open, plus a per-step wrapped content key only the device can unwrap.
        val dataKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        Files.write(dir.resolve(fileName), LayerCrypto.sealBody(dataKey, recordBytes).toByteArray(Charsets.UTF_8))
        val wrapped = "v1:layerB:${Base64.getUrlEncoder().withoutPadding().encodeToString(LayerCrypto.seal(X25519Keys.publicFrom(sealTo), dataKey))}"
        Files.write(dir.resolve("key-%04d.sealed".format(step)), wrapped.toByteArray(Charsets.UTF_8))
    }

    /** Lists the episode's step files in step order, for tests and the future dashboard. */
    fun episodeSteps(episodeId: String): List<Path> {
        val dir = episodeDirectory(episodeId) ?: return emptyList()
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { stream -> stream.sorted().map { it }.toList() }
    }

    /** The episode's directory, or null when the id sanitizes to nothing. */
    fun episodeDirectory(episodeId: String): Path? {
        val safe = safePathComponent(episodeId).ifBlank { return null }
        return episodesDir.resolve(safe)
    }

    /** Whether the episode's artifact directory exists. */
    fun hasEpisode(episodeId: String): Boolean {
        val dir = episodeDirectory(episodeId) ?: return false
        return Files.isDirectory(dir)
    }

    /** The gateway's verbatim call records — one file per completion (no episode grouping). */
    fun writeGatewayRecord(requestId: String, record: JSONObject) {
        val safe = safePathComponent(requestId).ifBlank { return }
        val dir = episodesDir.resolve("gateway")
        Files.createDirectories(dir)
        Files.write(dir.resolve("$safe.json"), record.toString(2).toByteArray(Charsets.UTF_8))
    }

    /**
     * Removes the episode's artifacts. Used only through deletion flows that verified
     * tenancy at the store layer first.
     */
    fun deleteEpisode(episodeId: String): Boolean {
        val dir = episodeDirectory(episodeId) ?: return false
        if (!Files.isDirectory(dir)) return false
        Files.walk(dir).use { stream -> stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        return true
    }

    /** The episode's artifact files as one zip; null when nothing is on disk to zip. */
    fun zipEpisode(episodeId: String): ByteArray? {
        val dir = episodeDirectory(episodeId) ?: return null
        val steps = episodeSteps(episodeId)
        if (steps.isEmpty()) return null
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            steps.forEach { file ->
                zip.putNextEntry(java.util.zip.ZipEntry(dir.relativize(file).toString()))
                file.toFile().inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    companion object {
        /**
         * Episode and request ids are client-provided and land in filesystem paths, so the
         * component is restricted to a safe alphabet and length; anything else is replaced
         * by its SHA-256 digest, which keeps grouping intact without becoming an attack.
         */
        fun safePathComponent(raw: String): String {
            val cleaned = raw.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            return when {
                cleaned.isEmpty() -> ""
                cleaned == raw && cleaned.length <= 64 -> cleaned
                else -> {
                    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
                    digest.joinToString("") { "%02x".format(it) }.take(32)
                }
            }
        }
    }
}

/** Assembles one step record from the request, the engine trace, and the decision. */
object EpisodeStepRecord {

    fun build(
        request: DecideRequest,
        trace: EngineTrace?,
        decided: Decided?,
        outcome: String,
        detail: String?,
        totalMs: Long,
        modelDescription: String?,
        errorClass: String?,
    ): JSONObject {
        val requestEcho = JSONObject()
            .put("requestId", request.requestId)
            .put("episodeId", request.episodeId)
            .put("goal", request.goal)
            .put("originalUtterance", request.originalUtterance)
            .put("today", request.today)
            .put("installedApps", request.installedApps ?: JSONObject.NULL)
            .put("browsers", request.browsers ?: JSONObject.NULL)
            .put("step", request.step)
            .put("screen", request.screen)
            .put("screenshotJpeg", request.screenshotJpeg ?: JSONObject.NULL)
            .put("history", request.history)
            .put("notes", request.notes)
            .put("unchanged", request.unchanged)
            .put("planItem", request.plan?.let { plan ->
                JSONObject()
                    .put("name", plan.name)
                    .put("fields", JSONObject(plan.fields))
                    .put("index", plan.index)
                    .put("total", plan.total)
            } ?: JSONObject.NULL)

        val json = JSONObject()
            .put("schema", "lacia-server-episode-step/1")
            .put("at", Instant.now().toString())
            .put("policyVersion", DecideServer.POLICY_VERSION)
            .putOpt("model", modelDescription)
            .put("outcome", outcome)
            .put("totalMs", totalMs)
            .put("request", requestEcho)
        trace?.let {
            json.put("prompt", it.prompt)
            it.reply?.let { reply -> json.put("reply", reply) }
            it.modelMs?.let { ms -> json.put("modelMs", ms) }
            it.promptTokens?.let { tokens -> json.put("promptTokens", tokens) }
            it.completionTokens?.let { tokens -> json.put("completionTokens", tokens) }
            it.detail?.let { d -> json.put("detail", d) }
        }
        decided?.let {
            val actions = org.json.JSONArray()
            it.actions.forEach { action -> actions.put(action.toJson()) }
            json.put("actions", actions)
            it.rawReply?.let { raw -> json.put("rawReply", raw) }
        }
        if (errorClass != null) {
            json.put("error", JSONObject().put("class", errorClass))
        }
        return json
    }

    /** Model description for the record header: name + host, never the key. */
    fun modelDescription(model: String, baseUrl: String): String =
        "$model via " + runCatching { java.net.URI(baseUrl.trimEnd('/')).host ?: baseUrl }.getOrDefault(baseUrl)
}
