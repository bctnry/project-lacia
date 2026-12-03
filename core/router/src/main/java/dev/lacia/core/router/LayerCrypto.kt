package dev.lacia.core.router

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The two client-side crypto layers of SERVER_API_DOC.md §4, byte-compatible with the
 * server's `server/KeyExchange.kt`:
 *
 * - **Layer A**, one call at a time: a fresh 32-byte content key is sealed to the server's
 *   pairing public key (ephemeral X25519 → HKDF-SHA256 over info "lacia-layer-v1" →
 *   AES-256-GCM). The sealed key travels in the `X-Lacia-Key` header as
 *   `ephemeralPublic(32) || iv(12) || ciphertext`, and the body rides as the
 *   `{"v":1,"iv":…,"ct":…}` envelope; a 200's body is the same envelope under the same key.
 * - **Layer B**, at rest: the device generates its own X25519 pair during pairing and sends
 *   only the public half; the server seals episode artifacts to it and cannot read them.
 *
 * HKDF is the extract-then-expand construction with a zero salt, exactly as the server does.
 */
object LayerCrypto {

    private val LAYER_INFO = "lacia-layer-v1".toByteArray(Charsets.UTF_8)

    /**
     * HKDF-SHA256, an exact stand-in for the server's `LayerCrypto.hkdfSha256`: extract with
     * the salt (a zero-key HMAC when absent, as the server's zero-salt extract does) and
     * expand with [info].
     */
    fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int, salt: ByteArray = ByteArray(32)): ByteArray {
        require(length <= 32 * 255) { "HKDF-SHA256 expands at most 8160 bytes" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val pseudoRandomKey = mac.doFinal(ikm)
        mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))
        val out = java.io.ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            out.write(previous)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    /** The AES-256 key both sides derive from the X25519 shared secret, per this layer's info. */
    fun aesKeyFor(shared: ByteArray): SecretKeySpec =
        SecretKeySpec(hkdfSha256(shared, LAYER_INFO, 32), "AES")

    /**
     * Seals a fresh per-call content key to the server's Layer A public key and returns the
     * bytes the `X-Lacia-Key` header carries: `ephemeralPublic(32) || iv(12) || ciphertext`.
     * The ephemeral private key dies here: a client seals, it never opens — the server holds
     * the matching pairing-side private.
     */
    fun sealContentKey(recipientPublicRaw: ByteArray, contentKey: ByteArray): ByteArray {
        val (ephemeralPrivate, ephemeralPublic) = X25519Math.newKeyPair()
        val shared = X25519Math.x25519(ephemeralPrivate, recipientPublicRaw)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, aesKeyFor(shared), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(contentKey)
        return ephemeralPublic + iv + ciphertext
    }

    /**
     * Opens a sealed content-key blob with the recipient's raw private scalar — the server's
     * role; a client keeps it only to verify interop in tests.
     */
    fun openContentKey(recipientPrivateRaw: ByteArray, sealed: ByteArray): ByteArray {
        val ephemeralPublic = sealed.copyOfRange(0, 32)
        val iv = sealed.copyOfRange(32, 44)
        val ciphertext = sealed.copyOfRange(44, sealed.size)
        val shared = X25519Math.x25519(recipientPrivateRaw, ephemeralPublic)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKeyFor(shared), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    /** The `{"v":1,"iv":…,"ct":…}` transit envelope for one AES-GCM body. */
    fun sealBody(contentKey: ByteArray, plaintext: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)
        val encoded = Base64.getUrlEncoder().withoutPadding()
        return org.json.JSONObject()
            .put("v", 1)
            .put("iv", encoded.encodeToString(iv))
            .put("ct", encoded.encodeToString(ciphertext))
            .toString()
    }

    /** The inverse of [sealBody]; throws on any authentication failure. */
    fun openBody(contentKey: ByteArray, envelope: String): ByteArray {
        val json = org.json.JSONObject(envelope)
        if (json.optInt("v") != 1) throw IllegalArgumentException("unknown envelope version")
        val encoded = Base64.getUrlDecoder()
        val iv = encoded.decode(json.getString("iv"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(encoded.decode(json.getString("ct")))
    }

    /** A fresh per-call content key: 32 random bytes. */
    fun newContentKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}
