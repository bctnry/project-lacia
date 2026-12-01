package dev.lacia.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mailbox is the contract between "the user spoke into the task" and "the task read it":
 * lines are delivered exactly once, in speech order, and a chatty room must not flood the
 * prompt past what the work can read.
 */
class UtteranceMailboxTest {

    @Test
    fun `drains every line once, oldest first`() {
        val mailbox = UtteranceMailbox()
        mailbox.put("book this one")
        mailbox.put("make it below 300")
        assertEquals(listOf("book this one", "make it below 300"), mailbox.drain())
        assertEquals(emptyList<String>(), mailbox.drain())
    }

    @Test
    fun `blank lines are dropped and lines are trimmed`() {
        val mailbox = UtteranceMailbox()
        mailbox.put("   ")
        mailbox.put("  book this one  ")
        mailbox.put("")
        assertEquals(listOf("book this one"), mailbox.drain())
    }

    @Test
    fun `capacity keeps the newest lines`() {
        val mailbox = UtteranceMailbox(capacity = 2)
        mailbox.put("first")
        mailbox.put("second")
        mailbox.put("third")
        assertEquals(listOf("second", "third"), mailbox.drain())
    }

    @Test
    fun `very long speech is truncated, not refused`() {
        val mailbox = UtteranceMailbox()
        mailbox.put("book this one ".repeat(60).trim())
        val line = mailbox.drain().single()
        assertTrue(line.length <= 200)
        assertTrue(line.startsWith("book this one"))
    }
}
