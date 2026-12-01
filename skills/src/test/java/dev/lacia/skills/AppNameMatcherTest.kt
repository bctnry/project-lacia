package dev.lacia.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The transcripts here are real: they are what the recogniser produced on this phone for app
 * names. Each one used to be a failed launch because the matcher wanted the exact label.
 */
class AppNameMatcherTest {

    private val installed = listOf(
        candidate("Chrome", "com.android.chrome"),
        candidate("Bible", "com.sirma.mobile.bible.android"),
        candidate("KOReader", "org.koreader.launcher"),
        candidate("ReadEra", "org.readera"),
        candidate("Discord", "com.discord"),
        candidate("Pinterest", "com.pinterest"),
        candidate("Instagram", "com.instagram.android"),
        candidate("WhatsApp", "com.whatsapp"),
        candidate("Spotify", "com.spotify.music"),
        candidate("VLC", "org.videolan.vlc"),
        candidate("Termux", "com.termux"),
    )

    @Test
    fun `recognition errors still find the app`() {
        assertEquals("Chrome", labelFor("chrom"))
        assertEquals("Chrome", labelFor("open chrom"))
        assertEquals("Bible", labelFor("the Bibleible"))
        assertEquals("Discord", labelFor("discord"))
        assertEquals("Pinterest", labelFor("pinterest"))
        assertEquals("Instagram", labelFor("instagram"))
        assertEquals("KOReader", labelFor("k reader"))
    }

    @Test
    fun `nonsense and fragments are refused`() {
        assertNull(AppNameMatcher.best("b", installed))
        assertNull(AppNameMatcher.best("without", installed))
        assertNull(AppNameMatcher.best("open", installed))
    }

    @Test
    fun `a kind word finds the app whose label is nothing like it`() {
        // "Run the stopwatch" — the real-world failure: nothing on this phone is called
        // "stopwatch", and the Clock app scores zero against it on every similarity measure.
        assertEquals("Chrome", labelFor("the browser"))
        assertEquals("Spotify", labelFor("music player"))

        val withClock = installed + candidate("Clock", "com.google.android.deskclock")
        assertEquals("Clock", AppNameMatcher.best("stopwatch", withClock)?.candidate?.label)
        assertEquals("Clock", AppNameMatcher.best("set a timer", withClock)?.candidate?.label)
    }

    private fun labelFor(query: String): String? =
        AppNameMatcher.best(query, installed)?.candidate?.label

    private fun candidate(label: String, packageName: String) =
        AppNameMatcher.Candidate(label, packageName)
}
