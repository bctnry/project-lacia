package dev.lacia.skills

import dev.lacia.skills.impl.OpenAppSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The production skill asks the phone for its installed apps; this fixture only stands in for that
 * list so the three decisions can be checked without a device.
 */
class OpenAppSkillTest {

    private val installed = listOf(
        AppNameMatcher.Candidate("Chrome", "com.android.chrome"),
        AppNameMatcher.Candidate("Bible", "com.sirma.mobile.bible.android"),
        AppNameMatcher.Candidate("KOReader", "org.koreader.launcher"),
        AppNameMatcher.Candidate("Discord", "com.discord"),
    )

    private val skill = OpenAppSkill(object : PhoneController {
        override val available: Boolean = true
        override fun describeScreen(): String = ""
        override fun installedApps(): List<AppNameMatcher.Candidate> = installed
        override fun launch(packageName: String): Boolean = true
        override fun openApp(nameOrPackage: String): Boolean = true
        override suspend fun tap(x: Int, y: Int): Boolean = false
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
        override fun type(text: String): Boolean = false
        override suspend fun paste(x: Int, y: Int, text: String): Boolean = false
        override suspend fun pressEnter(): Boolean = false

        override suspend fun longPress(x: Int, y: Int): Boolean = false

        // The file primitives added with the screen agent's in-band file skills; this test only
        // exercises app-name matching, so every one of them is a no-op.
        override suspend fun pickDate(month: Int, day: Int, label: String?): Boolean = false
        override suspend fun alarmSet(hour: Int, minute: Int, days: String, vibrate: Boolean, ringtone: String, date: String): Boolean = false
        override suspend fun zipScan(fileName: String, mode: String): Boolean = false
        override suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean = false

        override suspend fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray? = null

        override fun boundsOfLabel(label: String): IntArray? = null
        override fun back(): Boolean = false
        override fun home(): Boolean = false
    })

    @Test
    fun `a clear name launches without asking`() {
        val decision = skill.decide("discord")
        assertTrue(decision is OpenAppSkill.Decision.Launch)
        assertEquals(
            "com.discord",
            (decision as OpenAppSkill.Decision.Launch).match.candidate.packageName,
        )
    }

    @Test
    fun `a recogniser error asks instead of guessing`() {
        val decision = skill.decide("k reader")
        assertTrue(decision is OpenAppSkill.Decision.Confirm)
        val confirm = decision as OpenAppSkill.Decision.Confirm
        assertEquals("KOReader", confirm.match.candidate.label)
        assertEquals(listOf("KOReader"), confirm.alternatives)
    }

    @Test
    fun `an unknown name is a question, not a random launch`() {
        assertTrue(skill.decide("blorp") is OpenAppSkill.Decision.Unknown)
        assertTrue(skill.decide("b") is OpenAppSkill.Decision.Unknown)
    }
}
