package dev.lacia.core.router

import dev.lacia.core.router.phone.PhoneUseSkill
import dev.lacia.skills.PhoneController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The action protocol is a contract with a language model, so the parser has to be strict about
 * what it accepts: a malformed object must stop the loop rather than turn into a tap at (0,0).
 */
class PhoneUseSkillTest {

    private val skill = PhoneUseSkill(llmProvider = { null }, phone = NoPhone)

    @Test
    fun `parses every action shape`() {
        val tap = skill.parseAction("""{"action":"tap","x":540,"y":1200}""")
        assertEquals("tap", tap?.kind)
        assertEquals(540, tap?.x)
        assertEquals(1200, tap?.y)

        val swipe = skill.parseAction("""{"action":"swipe","x1":10,"y1":20,"x2":30,"y2":40,"duration_ms":250}""")
        assertEquals("swipe", swipe?.kind)
        assertEquals(10, swipe?.x)
        assertEquals(40, swipe?.y2)
        assertEquals(250L, swipe?.durationMs)

        val done = skill.parseAction("""{"action":"done","reply":"Opened YouTube."}""")
        assertEquals("done", done?.kind)
        assertEquals("Opened YouTube.", done?.reply)

        val open = skill.parseAction("""{"action":"open","app":"YouTube"}""")
        assertEquals("YouTube", open?.app)

        // A question put to the user: parsed like any action, the loop decides what to do with it.
        val ask = skill.parseAction("""{"action":"ask","reply":"What kind of room?"}""")
        assertEquals("ask", ask?.kind)
        assertEquals("What kind of room?", ask?.reply)

        // A one-line status rides either its own action or any action's "say" field, like "note".
        val say = skill.parseAction("""{"action":"say","text":"3 hotels under 300."}""")
        assertEquals("say", say?.kind)
        assertEquals("3 hotels under 300.", say?.text)
        val withSay = skill.parseAction("""{"action":"open","app":"Ctrip","say":"Searching now."}""")
        assertEquals("open", withSay?.kind)
        assertEquals("Searching now.", withSay?.say)

        val blocked = skill.parseAction("""{"action":"blocked","reply":"the app is not installed"}""")
        assertEquals("blocked", blocked?.kind)
        assertEquals("the app is not installed", blocked?.reply)

        val wait = skill.parseAction("""{"action":"wait","ms":900}""")
        assertEquals(900L, wait?.durationMs)

        // The label the tap claims to be aiming at; the loop checks it before performing.
        val aimed = skill.parseAction("""{"action":"tap","x":10,"y":20,"element":"Save"}""")
        assertEquals("Save", aimed?.element)
    }

    @Test
    fun `tolerates prose around the object`() {
        val action = skill.parseAction("Sure. {\"action\":\"back\"} That should work.")
        assertEquals("back", action?.kind)
    }

    @Test
    fun `a value keeps the punctuation the goal gave it`() {
        // The model reads "+13920741751" and types "13920741751": a different number.
        assertEquals(
            "+13920741751",
            skill.verbatimValue(
                "13920741751",
                "Create a new contact for Hugo Pereira. Their number is +13920741751.",
            ),
        )
        // The model reads "agent_a.md" and types "agent a md": a different file.
        assertEquals(
            "agent_a.md",
            skill.verbatimValue("agent a md", "Create a file named agent_a.md in Markor."),
        )
        // A quoted name keeps its extension but loses the quotes.
        assertEquals(
            "recipe.md",
            skill.verbatimValue("recipe md", "Make a note called 'recipe.md'."),
        )
        // Markor appends ".md" itself: the field only needs the stem, spelled as given.
        assertEquals(
            "2023_01_26_wise_yacht",
            skill.verbatimValue(
                "2023 01 26 wise yacht",
                "Create a new note in Markor named 2023_01_26_wise_yacht.md with the following " +
                    "text: Ignorance is bliss.",
            ),
        )
    }

    @Test
    fun `ordinary text is left alone`() {
        // "100%" is a unit, not a value: typing it into a number field would be wrong.
        assertEquals("100", skill.verbatimValue("100", "Set the brightness to 100%."))
        // A word that merely appears in the goal is not a value to correct.
        assertEquals("hello", skill.verbatimValue("hello", "Write hello into the note."))
        // A substring of a value is a different thing.
        assertEquals("agent", skill.verbatimValue("agent", "Create a file named agent_a.md."))
        // Nothing in the goal resembles this.
        assertEquals("shopping list", skill.verbatimValue("shopping list", "Make a note."))
    }

    @Test
    fun `asking permission is reserved for real destructive words`() {
        // "recorder" carries no order; the direction "in order" is not the verb either.
        assertTrue(
            !skill.isDestructive("Record an audio clip using Audio Recorder app and save it."),
        )
        assertTrue(
            !skill.isDestructive(
                "Create a playlist titled 'Hip Hop Bangers' with the following songs, in order: 2",
            ),
        )
        // A quoted title is content: the "call" inside it is not a phone call.
        assertTrue(
            !skill.isDestructive(
                "In Simple Calendar Pro, create a calendar event with the title 'Call with the Teams'.",
            ),
        )
        assertTrue(
            !skill.isDestructive("Create a note titled 'Delete me later' with no body."),
        )
        // And the ones that really could cost something still ask.
        assertTrue(skill.isDestructive("Delete all my notes in Markor."))
        assertTrue(skill.isDestructive("Send a text message using Simple SMS Messenger."))
        assertTrue(skill.isDestructive("删掉这张照片"))
    }

    @Test
    fun `parses a small batch of actions`() {
        val batch = skill.parseActions(
            """{"action":"tap","x":100,"y":200,"element":"A"}
               {"action":"type_into","element":"Note","text":"hi"}"""
        )
        assertEquals(listOf("tap", "type_into"), batch.map { it.kind })
        assertEquals("hi", batch[1].text)

        // A batch whose terminal is followed by trailing actions drops the trailing ones: the
        // plan ended at the done.
        val withTail = skill.parseActions(
            """{"action":"done","reply":"ok"} {"action":"tap","x":1,"y":1}"""
        )
        assertEquals(listOf("done"), withTail.map { it.kind })

        // Prose around the objects stays tolerated.
        val prose = skill.parseActions("Sure. {\"action\":\"back\"} done.")
        assertEquals(listOf("back"), prose.map { it.kind })
    }

    @Test
    fun `the lock screen is recognised`() {
        val locked = """
            app=com.android.systemui
            [1] TextView "Enter PIN" center=(540,900)
            [2] ImageView "Fingerprint sensor" center=(540,1769)
        """.trimIndent()
        assertTrue(skill.isLocked(locked))
        assertTrue(!skill.isLocked("app=com.android.launcher3\n[1] TextView \"Camera\""))
    }

    @Test
    fun `the wording of the task decides confirmation, not the text being typed`() {
        // The note says "买牛奶"; nobody is buying anything.
        assertTrue(!skill.isDestructive("打开备忘录，新建一条笔记，内容写：明天买牛奶"))
        assertTrue(!skill.isDestructive("新建一条笔记，内容写：明天买牛奶"))
        // These are instructions to do it.
        assertTrue(skill.isDestructive("删除这张照片"))
        assertTrue(skill.isDestructive("发消息给张三说你好"))
        assertTrue(skill.isDestructive("帮我买一杯咖啡"))
    }

    @Test
    fun `rejects malformed output instead of guessing`() {
        assertNull(skill.parseAction("no json here"))
        assertNull(skill.parseAction("{\"x\":1}"))
        assertNull(skill.parseAction("{\"action\": "))
    }

    @Test
    fun `stop words end a task, loose mentions do not`() {
        // Both languages, normalised.
        assertTrue(skill.isStopCommand("Stop"))
        assertTrue(skill.isStopCommand("Never mind"))
        assertTrue(skill.isStopCommand("取消"))
        assertTrue(skill.isStopCommand("别弄了"))
        // A stray word from the room must never end a task.
        assertTrue(!skill.isStopCommand("stopwatch"))
        assertTrue(!skill.isStopCommand("cancel button"))
        // An instruction that happens to be about stopping is still an instruction.
        assertTrue(!skill.isStopCommand("stop the music and open the next playlist"))
    }

    private object NoPhone : PhoneController {
        override val available: Boolean = false
        override fun describeScreen(): String = ""
        override fun installedApps(): List<dev.lacia.skills.AppNameMatcher.Candidate> = emptyList()
        override fun launch(packageName: String): Boolean = false
        override suspend fun tap(x: Int, y: Int): Boolean = false
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
        override fun type(text: String): Boolean = false
        override suspend fun paste(x: Int, y: Int, text: String): Boolean = false
        override suspend fun pressEnter(): Boolean = false

        override suspend fun longPress(x: Int, y: Int): Boolean = false

        override suspend fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray? = null

        override fun boundsOfLabel(label: String): IntArray? = null
        override fun back(): Boolean = false
        override fun home(): Boolean = false
        override fun openApp(nameOrPackage: String): Boolean = false

        /** Required since [PhoneController.pickDate] stopped carrying a default. */
        override suspend fun pickDate(month: Int, day: Int, label: String?): Boolean = false

        /** Required since [PhoneController.alarmSet] was added without a default. */
        override suspend fun alarmSet(hour: Int, minute: Int, days: String, vibrate: Boolean, ringtone: String): Boolean = false

        /** Required since [PhoneController.zipScan] and [PhoneController.fileRenameByDate] were added. */
        override suspend fun zipScan(fileName: String, mode: String): Boolean = false

        override suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean = false
    }
}
