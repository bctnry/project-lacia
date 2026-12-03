package dev.lacia.core.router

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.XECPrivateKey
import java.security.interfaces.XECPublicKey
import java.security.spec.NamedParameterSpec
import java.security.spec.XECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * X25519Math pinned to the RFC 7748 §6.1 vectors, cross-checked against the desktop JCA's own
 * XDH. The desktop test JVM has "XDH"; the phone does not. The cross-check is what makes the
 * pure-Kotlin implementation trustworthy on the device: its public must match the JDK's for
 * the same scalar, and the shared secrets must agree.
 */
class X25519MathTest {

    private fun hex(text: String): ByteArray =
        text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** The JDK public key for an X25519 u-coordinate in the 32-byte little-endian wire form. */
    private fun jdkPublicFromWire(wire: ByteArray): java.security.PublicKey {
        val u = BigInteger(1, wire.reversedArray())
        return KeyFactory.getInstance("XDH")
            .generatePublic(XECPublicKeySpec(NamedParameterSpec.X25519, u))
    }

    /** The JDK public key as the 32-byte little-endian wire form. */
    private fun jdkPublicToWire(key: java.security.PublicKey): ByteArray {
        val bytes = (key as XECPublicKey).u.toByteArray()
        val out = ByteArray(32)
        var source = bytes.size - 1
        var target = 0
        while (target < 32 && source >= 0) out[target++] = bytes[source--]
        return out
    }

    @Test
    fun `agrees with the rfc 7748 point 6 point 1 diffie-hellman`() {
        val alicePrivate = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePublic = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPrivate = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPublic = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val shared = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        // keygen from a scalar reproduces the public halves
        assertArrayEquals(alicePublic, X25519Math.publicFromPrivate(alicePrivate))
        assertArrayEquals(bobPublic, X25519Math.publicFromPrivate(bobPrivate))
        // the shared secret agrees both directions
        assertArrayEquals(shared, X25519Math.x25519(alicePrivate, bobPublic))
        assertArrayEquals(shared, X25519Math.x25519(bobPrivate, alicePublic))
    }

    @Test
    fun `matches the rfc 7748 point 5 point 2 scalarmult vectors`() {
        assertArrayEquals(
            hex("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"),
            X25519Math.x25519(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            ),
        )
        assertArrayEquals(
            hex("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957"),
            X25519Math.x25519(
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
            ),
        )
        // The iteration vector: k and u both start at 09 followed by zeroes; one rung is exactly
        // X25519(k, u) with u being the old k.
        val starting = hex("0900000000000000000000000000000000000000000000000000000000000000")
        assertArrayEquals(
            hex("422c8e7a6227d7bca1350b3e2bb7279f7897b87bb6854b783c60e80311ae3079"),
            X25519Math.x25519(starting.copyOf(), starting),
        )
    }

    @Test
    fun `clamping follows the rfc rules`() {
        // Bits 0-2 and 255 mask off; bit 254 sets — even an all-0xff scalar clamps.
        val clamped = X25519Math.clampScalar(ByteArray(32) { 0xff.toByte() })
        assertEquals("f8", clamped.toHex().take(2))
        assertEquals("7f", clamped.toHex().takeLast(2))
        assertFalse(clamped[31] < 0)
        // Clamping is idempotent: clamping a clamp changes nothing.
        assertArrayEquals(clamped, X25519Math.clampScalar(clamped.copyOf()))
    }

    @Test
    fun `agreement matches the jdk xdh implementation`() {
        assertTrue("this test needs a JCA with XDH on the desktop", JDK_HAS_XDH)
        repeat(8) {
            val jdkPair = KeyPairGenerator.getInstance("XDH")
                .apply { initialize(NamedParameterSpec.X25519) }.genKeyPair()
            val jdkPublicWire = jdkPublicToWire(jdkPair.public)
            val jdkPrivateScalar = (jdkPair.private as XECPrivateKey).scalar.get()

            // Our ladder reproduces the JDK's public key from the JDK's private scalar.
            assertArrayEquals(jdkPublicWire, X25519Math.publicFromPrivate(jdkPrivateScalar))

            // And the shared secret agrees in both directions against our own pair.
            val (ourPrivate, ourPublic) = X25519Math.newKeyPair()
            val viaJdk = KeyAgreement.getInstance("XDH").let { agreement ->
                agreement.init(jdkPair.private)
                agreement.doPhase(jdkPublicFromWire(ourPublic), true)
                agreement.generateSecret()
            }
            assertArrayEquals(viaJdk, X25519Math.x25519(ourPrivate, jdkPublicWire))

            val viaOurs = X25519Math.x25519(jdkPrivateScalar, ourPublic)
            // Both ladders over the same two inputs: one shared secret.
            assertArrayEquals(viaJdk, viaOurs)
        }
    }

    @Test
    fun `a generated keypair is a well-formed wire point`() {
        val (privateRaw, publicRaw) = X25519Math.newKeyPair()
        assertTrue(X25519Math.isRawPoint(publicRaw))
        assertEquals(32, publicRaw.size)
        assertTrue(privateRaw.any { it != 0.toByte() })
        // The public half is deterministic in the private half.
        assertArrayEquals(publicRaw, X25519Math.publicFromPrivate(privateRaw))
    }

    private companion object {
        val JDK_HAS_XDH: Boolean = runCatching {
            KeyPairGenerator.getInstance("XDH")
        }.isSuccess
    }
}
