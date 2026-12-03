package dev.lacia.server

import com.sun.net.httpserver.HttpExchange
import java.util.concurrent.ConcurrentHashMap

/**
 * The hardening helpers shared by every surface: body caps, and the failure limiter
 * that makes the two unauthenticated surfaces (pairing, dashboard login) expensive to
 * brute-force. The limiter is in-memory and per-process: a restart clears it, and a
 * multi-instance deployment would need a shared store — both recorded here rather than
 * pretended away.
 */
object Guard {
    /** Maximum accepted request body: a decide step with a 560 px screenshot lands far below this. */
    const val MAX_BODY_BYTES = 26214400L

    private const val MAX_FAILURES = 10
    private const val WINDOW_MINUTES = 10L

    private class Failures {
        var count = 0
        var windowStart = System.currentTimeMillis()
    }

    private val strikes = ConcurrentHashMap<String, Failures>()

    fun isBlocked(key: String): Boolean {
        val failures = strikes[key] ?: return false
        return failures.count >= MAX_FAILURES &&
            System.currentTimeMillis() - failures.windowStart < WINDOW_MINUTES * 60_000
    }

    fun strike(key: String) {
        val failures = strikes.computeIfAbsent(key) { Failures() }
        synchronized(failures) {
            if (System.currentTimeMillis() - failures.windowStart >= WINDOW_MINUTES * 60_000) {
                failures.count = 0
                failures.windowStart = System.currentTimeMillis()
            }
            failures.count++
        }
        if (strikes.size > 50_000) {
            val stale: List<String> = strikes.entries
                .filter { System.currentTimeMillis() - it.value.windowStart >= WINDOW_MINUTES * 60_000 }
                .map { it.key }
            stale.forEach { strikes.remove(it) }
        }
    }

    fun reset(key: String) {
        strikes.remove(key)
    }

    /**
     * A body reader with a hard cap: too-large requests are detected and rejected with
     * 413 instead of filling the heap with attacker-chosen data.
     */
    fun readBodyCapped(exchange: HttpExchange, cap: Long = MAX_BODY_BYTES): ByteArray? {
        val contentLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (contentLength != null && contentLength > cap) return null
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(65536)
        var total = 0L
        exchange.requestBody.use { input ->
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > cap) return null
                buffer.write(chunk, 0, read)
            }
        }
        return buffer.toByteArray()
    }

    /** The body as text, or null when it exceeded the cap (the caller answers 413). */
    fun readBodyText(exchange: HttpExchange, cap: Long = MAX_BODY_BYTES): String? =
        readBodyCapped(exchange, cap)?.toString(Charsets.UTF_8)
}

/**
 * Who the server thinks is calling. Behind a reverse proxy the caller's real address is
 * the forwarded header — but only when the deployment says the proxy is trusted
 * (`LACIA_TRUST_PROXY=true`), or the header would be attacker-chosen and the limiter's
 * keys would rot.
 */
fun Guard.callerAddress(exchange: HttpExchange): String {
    val trustProxy = System.getenv("LACIA_TRUST_PROXY") == "true"
    val forwarded = if (trustProxy) exchange.requestHeaders.getFirst("X-Forwarded-For") else null
    return forwarded?.substringBefore(',')?.trim().orEmpty().ifBlank {
        exchange.remoteAddress.address.hostAddress
    }
}
