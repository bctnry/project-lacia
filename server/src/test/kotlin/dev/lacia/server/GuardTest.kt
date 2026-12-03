package dev.lacia.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class GuardTest {

    @Test
    fun `the limiter blocks after ten strikes and recovers on reset`() {
        val key = "test:${System.nanoTime()}"
        repeat(9) { Guard.strike(key) }
        assertFalse("nine strikes still allowed", Guard.isBlocked(key))
        Guard.strike(key)
        assertTrue("the tenth strike blocks", Guard.isBlocked(key))
        Guard.reset(key)
        assertFalse("reset clears the block", Guard.isBlocked(key))
    }

    @Test
    fun `paths generated from hostile ids never contain them`() {
        val hostile = "../gateway/../../etc/passwd"
        val safe = EpisodeLogger.safePathComponent(hostile)
        assertFalse(safe.contains(".."))
        assertFalse(safe.contains("/"))
        EpisodeLogger.safePathComponent("legit_id-9").let {
            assertEquals("legit_id-9", it)
        }
    }

    @Test
    fun `constant time compare behaves like a compare`() {
        val a = "same-token-value"
        assertTrue(MessageDigest.isEqual(a.toByteArray(), a.toByteArray()))
        assertFalse(MessageDigest.isEqual(a.toByteArray(), "different-length".toByteArray()))
    }
}
