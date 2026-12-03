package dev.lacia.core.router

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.XECPublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/**
 * The sealed blob a client produces, opened by a *verbatim copy* of the server's JDK-path
 * unseal (`server/KeyExchange.kt`): the compatibility link that proves the pure-Kotlin
 * X25519 and HKDF talk to the deployment's JDK `XDH` byte-for-byte, not merely to itself.
 */
class LayerCryptoInteropTest {

    private object ServerX25519 {
        fun generate(): java.security.KeyPair =
            KeyPairGenerator.getInstance("XDH").apply { initialize(NamedParameterSpec.X25519) }.genKeyPair()

        fun publicRaw(key: PublicKey): ByteArray {
            val u = (key as XECPublicKey).u
            val full = u.toByteArray()
            val out = ByteArray(32)
            var sourceIndex = full.size - 1
            var outIndex = 0
            while (outIndex < 32 && sourceIndex >= 0) out[outIndex++] = full[sourceIndex--]
            return out
        }

        fun publicFrom(raw: ByteArray): PublicKey {
            val reversed = ByteArray(32) { raw[31 - it] }
            val u = BigInteger(1, reversed)
            return KeyFactory.getInstance("XDH").generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u))
        }
    }

    /** Server-side LayerCrypto.unseal, verbatim semantics. */
    private fun serverUnseal(serverPrivate: PrivateKey, sealed: ByteArray): ByteArray {
        val ephemeralPublic = ServerX25519.publicFrom(sealed.copyOfRange(0, 32))
        val iv = sealed.copyOfRange(32, 44)
        val ciphertext = sealed.copyOfRange(44, sealed.size)
        val agreement = KeyAgreement.getInstance("XDH")
        agreement.init(serverPrivate)
        agreement.doPhase(ephemeralPublic, true)
        val shared = agreement.generateSecret()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(shared)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val info = "lacia-layer-v1".toByteArray()
        val out = java.io.ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < 32) {
            mac.reset(); mac.update(previous); mac.update(info); mac.update(counter.toByte())
            previous = mac.doFinal(); out.write(previous); counter++
        }
        val aesKey = out.toByteArray().copyOf(32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    @Test
    fun `my sealed content key opens under the server's jdk path`() {
        // server-side Layer A pair, exactly as the server makes one
        val jdkPair = ServerX25519.generate()
        val serverPrivateForUnseal = jdkPair.private
        val serverPublicWire = ServerX25519.publicRaw(jdkPair.public)

        val contentKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val blob = LayerCrypto.sealContentKey(serverPublicWire, contentKey)
        assertEquals(92, blob.size)

        val opened = serverUnseal(serverPrivateForUnseal, blob)
        assertArrayEquals(contentKey, opened)
    }
}
