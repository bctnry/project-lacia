package dev.lacia.server

import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.XECPrivateKey
import java.security.interfaces.XECPublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPrivateKeySpec
import java.security.spec.XECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * X25519 key sealing for the crypto layers (HOSTED_LOOP_PLAN.md §7):
 *
 * - **Layer A**, in transit: the server generates a per-device keypair at pairing and
 *   publishes its public half; the device seals a fresh per-call content key to it with
 *   an ephemeral keypair, so intermediaries (the TLS terminator among them) see
 *   ciphertext only, and the server unwraps inside the decision process — the
 *   "unavoidable row" of §7, exactly as scoped.
 * - **Layer B**, at rest: the DEVICE generates its own keypair during pairing and sends
 *   only the public half; the server seals episode artifacts to it and can never open
 *   them again — the dashboard's purge works (deleting ciphertext), its debugging does
 *   not unless the episode opted into plaintext diagnostics.
 *
 * All JDK primitives (XDH, HKDF built from HmacSHA256, AES-GCM); no new dependencies.
 */

private const val LAYER_INFO = "lacia-layer-v1"

object X25519Keys {

    fun generate(): KeyPair =
        KeyPairGenerator.getInstance("XDH").apply { initialize(NamedParameterSpec.X25519) }.genKeyPair()

    /** The raw u-coordinate, little-endian 32 bytes (the X25519 wire convention). */
    fun publicRaw(key: PublicKey): ByteArray {
        val u = (key as XECPublicKey).u
        val full = u.toByteArray() // BigInteger is big-endian AND may carry a carry bit
        val out = ByteArray(32)
        // little-endian: reverse the magnitude, dropping a possible leading zero byte
        var sourceIndex = full.size - 1
        var outIndex = 0
        while (outIndex < 32 && sourceIndex >= 0) {
            out[outIndex] = full[sourceIndex]
            outIndex++
            sourceIndex--
        }
        return out
    }

    fun privateRaw(key: PrivateKey): ByteArray = (key as XECPrivateKey).scalar.orElseThrow {
        IllegalStateException("X25519 private key has no scalar")
    }

    fun publicFrom(raw: ByteArray): PublicKey {
        require(raw.size == 32) { "an X25519 public key is 32 bytes, got ${raw.size}" }
        val reversed = ByteArray(32) { raw[31 - it] }
        val u = BigInteger(1, reversed)
        val factory = KeyFactory.getInstance("XDH")
        return factory.generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u))
    }

    fun privateFrom(raw: ByteArray): PrivateKey {
        require(raw.size == 32) { "an X25519 private key is 32 bytes, got ${raw.size}" }
        val factory = KeyFactory.getInstance("XDH")
        return factory.generatePrivate(XECPrivateKeySpec(NamedParameterSpec.X25519, raw))
    }

    /**
     * The u-coordinate matching a private scalar, via the agreement with the X25519
     * base point (u = 9) — used when the pairing row stores only the private half.
     */
    fun derivePublicFromPrivateRaw(privateRaw: ByteArray): ByteArray {
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(privateFrom(privateRaw))
        agreement.doPhase(publicFrom(ByteArray(32).also { it[0] = 9 }), true)
        val shared = agreement.generateSecret()
        require(shared.size == 32) { "the base-point agreement is 32 bytes, got ${shared.size}" }
        return shared
    }
}

object LayerCrypto {

    private fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        // extract with a zero salt (the ECDH output is uniformly random already)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        // expand
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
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

    private fun aesKey(shared: ByteArray): SecretKeySpec =
        SecretKeySpec(hkdfSha256(shared, LAYER_INFO.toByteArray(Charsets.UTF_8), 32), "AES")

    /**
     * Seals [contentKey] to [recipient]: generate an ephemeral X25519 pair, agree with
     * the recipient's public key, HKDF, AES-GCM. Returns
     * `ephemeralPublic(32) || iv(12) || ciphertext` — everything the recipient needs,
     * nothing that lets anyone without the matching private key proceed.
     */
    fun seal(recipient: PublicKey, contentKey: ByteArray): ByteArray {
        val ephemeral = X25519Keys.generate()
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(ephemeral.private)
        agreement.doPhase(recipient, true)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey(agreement.generateSecret()), GCMParameterSpec(128, ByteArray(12).also { SecureRandom().nextBytes(it) }))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(contentKey)
        return X25519Keys.publicRaw(ephemeral.public) + iv + ciphertext
    }

    /** The inverse of [seal], for the holder of the matching private key. */
    fun unseal(privateKey: PrivateKey, sealed: ByteArray): ByteArray {
        require(sealed.size > 32 + 12 + 16) { "a sealed key blob is ephPub(32)+iv(12)+at least one block" }
        val ephemeralPublic = X25519Keys.publicFrom(sealed.copyOfRange(0, 32))
        val iv = sealed.copyOfRange(32, 44)
        val ciphertext = sealed.copyOfRange(44, sealed.size)
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(privateKey)
        agreement.doPhase(ephemeralPublic, true)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey(agreement.generateSecret()), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    /** The transit envelope: `{"v":1,"iv":"<b64u>","ct":"<b64u>"}` for one AES-GCM body. */
    fun sealBody(contentKey: ByteArray, plaintext: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)
        val encoded = Base64.getUrlEncoder().withoutPadding()
        return JSONObject()
            .put("v", 1)
            .put("iv", encoded.encodeToString(iv))
            .put("ct", encoded.encodeToString(ciphertext))
            .toString()
    }

    /** The inverse of [sealBody]; throws when the ciphertext fails authentication. */
    fun openBody(contentKey: ByteArray, envelope: String): ByteArray {
        val json = JSONObject(envelope)
        if (json.optInt("v") != 1) throw IllegalArgumentException("unknown envelope version")
        val encoded = Base64.getUrlDecoder()
        val iv = encoded.decode(json.getString("iv"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(encoded.decode(json.getString("ct")))
    }
}
