package dev.lacia.core.router

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LayerCrypto pinned to the RFC 5869 HKDF-SHA256 vectors and its own envelope semantics —
 * the byte-level contract with `server/KeyExchange.kt` (zero-salt extract, info
 * "lacia-layer-v1", blob = ephemeral(32) || iv(12) || ciphertext, envelope {"v":1,"iv","ct"}).
 */
class LayerCryptoTest {

    private fun hex(text: String): ByteArray =
        text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun `hkdf follows rfc 5869 test case 1`() {
        val okm = LayerCrypto.hkdfSha256(
            ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            info = hex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
            salt = hex("000102030405060708090a0b0c"),
        )
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            okm,
        )
    }

    @Test
    fun `hkdf zero salt matches rfc 5869 test case 7`() {
        // The exact shape the layer uses: empty salt (the extractor's all-zero key), empty info.
        val okm = LayerCrypto.hkdfSha256(
            ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            info = ByteArray(0),
            length = 42,
        )
        assertArrayEquals(
            hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"),
            okm,
        )
    }

    @Test
    fun `the content key envelope is ephemeral 32 and iv 12 and tag carrying`() {
        val serverPrivate = X25519Math.newScalar()
        val serverPublic = X25519Math.publicFromPrivate(serverPrivate)
        val contentKey = byteArrayOf(*ByteArray(31) { 1.toByte() }, 2.toByte())

        val blob = LayerCrypto.sealContentKey(serverPublic, contentKey)
        assertEquals(32 + 12 + 32 + 16, blob.size) // 32 ephemeral, 12 iv, 32 ct + 16 GCM tag

        val opened = LayerCrypto.openContentKey(serverPrivate, blob)
        assertArrayEquals(contentKey, opened)

        // Tampering with any ciphertext byte kills it (GCM).
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { LayerCrypto.openContentKey(serverPrivate, blob) }
    }

    @Test
    fun `sealing is randomized and the open side needs the right private key`() {
        val (devicePrivate, devicePublic) = X25519Math.newKeyPair()
        val contentKey = LayerCrypto.newContentKey()

        // The client seals; the server opens. Same content key through both seals is fine.
        val first = LayerCrypto.sealContentKey(devicePublic, contentKey)
        val second = LayerCrypto.sealContentKey(devicePublic, contentKey)
        assertNotEquals(first.toHex(), second.toHex()) // fresh ephemeral + iv per seal
        assertArrayEquals(contentKey, LayerCrypto.openContentKey(devicePrivate, first))
        assertArrayEquals(contentKey, LayerCrypto.openContentKey(devicePrivate, second))

        // A different device's private opens nothing.
        val (otherPrivate, _) = X25519Math.newKeyPair()
        assertThrows(Exception::class.java) { LayerCrypto.openContentKey(otherPrivate, first) }
    }

    @Test
    fun `the transit envelope round-trips and rejects a wrong key`() {
        val contentKey = LayerCrypto.newContentKey()
        val message = """{"system":"loop prompt","prompt":"step 3"}""".toByteArray()

        val envelope = LayerCrypto.sealBody(contentKey, message)
        val sealed = org.json.JSONObject(envelope)
        assertEquals(1, sealed.getInt("v"))
        assertEquals(12, java.util.Base64.getUrlDecoder().decode(sealed.getString("iv")).size)
        assertArrayEquals(message, LayerCrypto.openBody(contentKey, envelope))

        assertThrows(Exception::class.java) {
            LayerCrypto.openBody(LayerCrypto.newContentKey(), envelope)
        }
    }
}
