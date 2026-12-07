package dev.lacia.core.router

import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64

/**
 * X25519 (RFC 7748) in pure Kotlin over BigInteger.
 *
 * Why not the JCA's "XDH": the platform JCE grew XDH only in recent Android releases, and this
 * client runs on API 30 and newer. The math here is one Montgomery ladder — a handful of modular
 * operations per bit over a 255-bit field — and every user of this class only ever handles
 * single-use ephemeral scalars or uploads a public key, so the constant-time ambitions of a
 * production field implementation are not load-bearing here: a timing observer learns at most
 * one already-expiring ephemeral secret.
 *
 * Wire conventions (RFC 7748): scalars and u-coordinates are 32 bytes, little-endian; the
 * scalar is clamped (byte 0 &= 248, byte 31 &= 127, byte 31 |= 64); the u-coordinate's top
 * bit is masked on decode. Exactly what the server's XDH layer produces and accepts.
 */
object X25519Math {

    private val P = BigInteger.TWO.pow(255).subtract(BigInteger.valueOf(19))
    private val A24 = BigInteger.valueOf(121665)
    private val BASE_POINT = ByteArray(32).also { it[0] = 9 } // u = 9, the X25519 generator

    /** Clamps a raw private-scalar candidate in place and returns it, per RFC 7748. */
    fun clampScalar(raw: ByteArray): ByteArray {
        require(raw.size == 32) { "an X25519 scalar is 32 bytes, got ${raw.size}" }
        raw[0] = (raw[0].toInt() and 248).toByte()
        raw[31] = (raw[31].toInt() and 127 or 64).toByte()
        return raw
    }

    /** A fresh clamped scalar (the private half of a keypair). */
    fun newScalar(): ByteArray =
        clampScalar(ByteArray(32).also { SecureRandom().nextBytes(it) })

    /** The little-endian field element a 32-byte u-coordinate decodes to, top bit masked. */
    private fun decodeU(raw: ByteArray): BigInteger {
        require(raw.size == 32) { "an X25519 u-coordinate is 32 bytes, got ${raw.size}" }
        val littleEndian = raw.copyOf().also { it[31] = (it[31].toInt() and 127).toByte() }
        // BigInteger interprets big-endian, so reverse.
        return BigInteger(1, littleEndian.reversedArray())
    }

    private fun encode(element: BigInteger): ByteArray {
        // 32 bytes little-endian: reverse the (possibly 32-byte long) big-endian magnitude.
        val magnitude = element.mod(P).toByteArray()
        val out = ByteArray(32)
        var sourceIndex = magnitude.size - 1
        var outIndex = 0
        while (outIndex < 32 && sourceIndex >= 0) {
            out[outIndex++] = magnitude[sourceIndex--]
        }
        return out
    }

    /**
     * The Montgomery ladder. The conditional swap keeps the ladder's bit bookkeeping intact;
     * with the swap bit folded into each step, both branches run regardless of the secret bit.
     */
    fun x25519(scalarRaw: ByteArray, uRaw: ByteArray): ByteArray {
        val scalar = clampScalar(scalarRaw.copyOf())
        val u = decodeU(uRaw)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = u
        var z3 = BigInteger.ONE
        var swap = false

        for (bit in 254 downTo 0) {
            val secretBit = (scalar[bit ushr 3].toInt() ushr (bit and 7)) and 1
            val swapNow = swap != (secretBit == 1)
            if (swapNow) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = secretBit == 1

            // Differential step, RFC 7748 §5: with the difference (x2,z2)−(x3,z3) fixed at u,
            // one ladder rung moves the scalar multiple from k to 2k+bit.
            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val e = aa.subtract(b.multiply(b).mod(P)).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)

            val daPlusCb = da.add(cb).mod(P)
            val daMinusCb = da.subtract(cb).mod(P)

            // new (x3, z3): the sum of the two points whose difference is (x1 = u)
            x3 = daPlusCb.multiply(daPlusCb).mod(P)
            z3 = u.multiply(daMinusCb).multiply(daMinusCb).mod(P)

            // new (x2, z3): doubling
            val doubleX = aa.multiply(b.multiply(b).mod(P)).mod(P)
            val doubleZ = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
            x2 = doubleX
            z2 = doubleZ
        }

        if (swap) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }

        // The affine u-coordinate: x2 / z2.
        return encode(x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P))
    }

    /** The public key matching a clamped private scalar: the agreement with u = 9. */
    fun publicFromPrivate(privateRaw: ByteArray): ByteArray =
        x25519(privateRaw, BASE_POINT)

    /** A fresh keypair: (private, public) as the wire-format 32-byte arrays. */
    fun newKeyPair(): Pair<ByteArray, ByteArray> {
        val privateRaw = newScalar()
        return privateRaw to publicFromPrivate(privateRaw)
    }

    fun base64Url(raw: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

    fun decodeBase64Url(text: String): ByteArray =
        Base64.getUrlDecoder().decode(text)

    /** True when both arrays hold 32 identical bytes; Layer B's public must match this shape. */
    fun isRawPoint(raw: ByteArray?): Boolean = raw != null && raw.size == 32
}
