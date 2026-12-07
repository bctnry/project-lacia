package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

/**
 * One transactional email, whatever the transport. The server only needs the account
 * confirmation message today; keeping this an interface makes the tests exercise the
 * flow without a provider and makes a second transport a small addition later.
 */
interface EmailSender {
    /** Sends the signup confirmation message; the implementation owns the template. */
    fun sendConfirmation(to: String, token: String, expiresHours: Long): Result<Unit>

    /** Sends the "confirm your new address" message for an authenticated change request. */
    fun sendEmailChange(to: String, token: String, expiresHours: Long): Result<Unit>
}

/**
 * Resend's HTTPS API (the SMTP credentials in EMAIL_KEY.txt point at the same service;
 * HTTPS avoids adding a mail library and its TLS surface for one message per signup).
 *
 * The API key is a send-only credential: it is read from the environment and never
 * logged. A failed send is a failed signup — the caller deletes the half-created
 * account rather than leaving an unverifiable record behind.
 */
class ResendEmailSender(
    private val apiKey: String,
    private val from: String,
    private val publicBaseUrl: String,
    private val timeoutMs: Int = 15_000,
) : EmailSender {

    init {
        require(apiKey.isNotBlank()) { "a Resend API key is required" }
    }

    private fun send(to: String, subject: String, text: String, html: String): Result<Unit> = runCatching {
        val payload = JSONObject()
            .put("from", from)
            .put("to", JSONArray().put(to))
            .put("subject", subject)
            .put("text", text)
            .put("html", html)
        val connection = URI("https://api.resend.com/emails").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("User-Agent", "LaciaServer/1.0")
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(500)
                throw IllegalStateException("resend answered $status: $detail")
            }
            connection.inputStream?.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    override fun sendEmailChange(to: String, token: String, expiresHours: Long): Result<Unit> {
        val link = publicBaseUrl.trimEnd('/') + "/confirm?mode=email-change&token=" + token
        val text = """
            Confirm your new Lacia address

            Open this link within $expiresHours hours to move your account to $to:

            $link

            Until you do, the account keeps its current address. If you did not ask for
            this, ignore the message and change your password.
        """.trimIndent()
        val html = """
            <div style="font-family:system-ui,sans-serif;line-height:1.55;color:#191311;background:#f6efdc;padding:24px">
              <div style="max-width:34rem;margin:0 auto;border:1px solid rgba(25,19,17,.35);padding:24px">
                <p style="margin:0 0 4px;font:600 12px/1.4 ui-monospace,monospace;letter-spacing:.14em;text-transform:uppercase">Lacia</p>
                <h1 style="margin:0 0 16px;font-size:24px;line-height:1.2">Confirm your new address</h1>
                <p style="margin:0 0 20px">One click moves the account to <strong>$to</strong>. The link is valid for $expiresHours hours and works once.</p>
                <p style="margin:0 0 20px"><a href="$link" style="display:inline-block;background:#191311;color:#f6efdc;text-decoration:none;padding:12px 20px;font-weight:600">Confirm new address</a></p>
                <p style="margin:0;font-size:13px;color:#4c4437">If the button does not work, open this address:<br><span style="word-break:break-all">$link</span></p>
                <p style="margin:20px 0 0;font-size:13px;color:#4c4437">Until you open it, the account keeps its current address. If you did not ask for this, ignore the message.</p>
              </div>
            </div>
        """.trimIndent()
        return send(to = to, subject = "Confirm your new Lacia address", text = text, html = html)
    }

    /** The confirmation message: one link, the account address, and the expiry. */
    override fun sendConfirmation(to: String, token: String, expiresHours: Long): Result<Unit> {
        val link = publicBaseUrl.trimEnd('/') + "/confirm?token=" + token
        val text = """
            Confirm your Lacia account

            Open this link within $expiresHours hours to confirm $to and finish setting up:

            $link

            If you did not create this account, ignore this message.
        """.trimIndent()
        val html = """
            <div style="font-family:system-ui,sans-serif;line-height:1.55;color:#191311;background:#f6efdc;padding:24px">
              <div style="max-width:34rem;margin:0 auto;border:1px solid rgba(25,19,17,.35);padding:24px">
                <p style="margin:0 0 4px;font:600 12px/1.4 ui-monospace,monospace;letter-spacing:.14em;text-transform:uppercase">Lacia</p>
                <h1 style="margin:0 0 16px;font-size:24px;line-height:1.2">Confirm your account</h1>
                <p style="margin:0 0 20px">One click finishes setting up <strong>$to</strong>. The link is valid for $expiresHours hours and works once.</p>
                <p style="margin:0 0 20px"><a href="$link" style="display:inline-block;background:#191311;color:#f6efdc;text-decoration:none;padding:12px 20px;font-weight:600">Confirm email</a></p>
                <p style="margin:0;font-size:13px;color:#4c4437">If the button does not work, open this address:<br><span style="word-break:break-all">$link</span></p>
                <p style="margin:20px 0 0;font-size:13px;color:#4c4437">If you did not create this account, ignore this message; nothing happens until the link is opened.</p>
              </div>
            </div>
        """.trimIndent()
        return send(to = to, subject = "Confirm your Lacia account", text = text, html = html)
    }
}
