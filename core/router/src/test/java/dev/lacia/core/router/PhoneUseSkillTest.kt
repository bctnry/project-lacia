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
    fun `parses the real harness goal exactly`() {
        // Copied verbatim from the 2026-12-10 probe logs (run_20261210T013548078926).
        val goal = "Add the following recipes into the Broccoli app:\n" +
            "Recipe: Chicken Alfredo Pasta\n" +
            " description: A delicious and healthy choice for any time of the day.\n" +
            " servings: 2 servings\n" +
            " preparationTime: 10 mins\n" +
            " ingredients: as desired\n" +
            " directions: Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. " +
            "Serve with a sprinkle of Parmesan cheese. Try adding a pinch of your favorite spices " +
            "for extra flavor.\n" +
            "Recipe: Quinoa Salad with Vegetables\n" +
            " description: A quick and easy meal, perfect for busy weekdays.\n" +
            " servings: 8 servings\n" +
            " preparationTime: 30 mins\n" +
            " ingredients: to your liking\n" +
            " directions: Mix cooked quinoa with diced vegetables, feta cheese, and a lemon olive " +
            "oil dressing. Try adding a pinch of your favorite spices for extra flavor.\n" +
            "\n" +
            "Recipe: Butternut Squash Soup\n" +
            " description: A delicious and healthy choice for any time of the day.\n" +
            " servings: 1 serving\n" +
            " preparationTime: 45 mins\n" +
            " ingredients: per individual taste\n" +
            " directions: Sauté onions and garlic, add cubed butternut squash and broth. Puree " +
            "until smooth and season with nutmeg, salt, and pepper."
        val items = skill.parseGoalItems(goal)
        assertEquals(3, items.size)
        assertEquals(
            "Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. " +
                "Serve with a sprinkle of Parmesan cheese. Try adding a pinch of your favorite " +
                "spices for extra flavor.",
            items[0].fields["directions"],
        )
    }

    @Test
    fun `goal gold replaces case-variant plan fields`() {
        val model = listOf(
            PhoneUseSkill.PlanItem(
                "Chicken Alfredo Pasta",
                mapOf("Directions" to "Cook fettuccine pasta, toss with Alfredo sauce."),
            ),
        )
        val gold = skill.parseGoalItems(
            "Recipe: Chicken Alfredo Pasta\n" +
                " directions: Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. " +
                "Serve with a sprinkle of Parmesan cheese.\n" +
                " servings: 2 servings",
        )
        val merged = skill.mergeGoalGold(model, gold)
        assertEquals(1, merged.size)
        val fields = merged[0].fields
        assertEquals(1, fields.keys.filter { it.equals("Directions", ignoreCase = true) }.size)
        assertEquals(
            "Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. " +
                "Serve with a sprinkle of Parmesan cheese.",
            fields["directions"],
        )
    }

    @Test
    fun `goal item blocks parse with complete fields`() {
        val goal = """
            Add the following recipes into the Broccoli app:
            Recipe: Chicken Alfredo Pasta
             description: A delicious and healthy choice for any time of the day.
             servings: 2 servings
             preparationTime: 10 mins
             directions: Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. Serve with a sprinkle of Parmesan cheese.
            Recipe: Quinoa Salad with Vegetables
             description: A quick and easy meal, perfect for busy weekdays.
             servings: 8 servings
             preparationTime: 30 mins
             directions: Mix cooked quinoa with diced vegetables, feta cheese, and a lemon olive oil dressing.
        """.trimIndent()
        val items = skill.parseGoalItems(goal)
        assertEquals(listOf("Chicken Alfredo Pasta", "Quinoa Salad with Vegetables"), items.map { it.name })
        assertEquals(2, items.size)
        val alfredo = items[0].fields
        assertEquals("A delicious and healthy choice for any time of the day.", alfredo["description"])
        assertEquals("2 servings", alfredo["servings"])
        assertEquals("10 mins", alfredo["preparationtime"])
        assertEquals(
            "Cook fettuccine pasta, toss with Alfredo sauce and grilled chicken strips. Serve with a sprinkle of Parmesan cheese.",
            alfredo["directions"],
        )
    }

    @Test
    fun `single-line numbered goal parses items and inline fields`() {
        val goal = "Add the following expenses into the Pro Expense app: " +
            "1) Expense: Social Club Dues, amount: $67.41, category: Social, note: Monthly recurring. " +
            "2) Expense: Legal Fees, amount: $10.14, category: Others, note: Monthly recurring. " +
            "3) Expense: Stationery, amount: $118.93, category: Others, note: Remember to transfer funds."
        val items = skill.parseGoalItems(goal)
        assertEquals(listOf("Social Club Dues", "Legal Fees", "Stationery"), items.map { it.name })
        assertEquals("$67.41", items[0].fields["amount"])
        assertEquals("Social", items[0].fields["category"])
        assertEquals("Monthly recurring", items[0].fields["note"])
        assertEquals("Remember to transfer funds", items[2].fields["note"])
    }

    @Test
    fun `space-separated inline fields and quoted values parse`() {
        val goal = "Add these expenses into Pro Expense:\n" +
            "1) Expense: Social Club Dues, amount $67.41, category Social, note \"Monthly recurring\"\n" +
            "2) Expense: Legal Fees, amount $10.14, category Others, note \"One time\""
        val items = skill.parseGoalItems(goal)
        assertEquals(listOf("Social Club Dues", "Legal Fees"), items.map { it.name })
        assertEquals("$67.41", items[0].fields["amount"])
        assertEquals("Social", items[0].fields["category"])
        assertEquals("Monthly recurring", items[0].fields["note"])
        assertEquals("One time", items[1].fields["note"])
    }

    @Test
    fun `single-item expense goal parses from the prod goal text`() {
        val goal = "Add the following expenses into the pro expense:\n" +
            "Expense: Therapy Sessions\n" +
            " amount_dollars: $307.01\n" +
            " category_name: Health Care\n" +
            " note: I may repeat this\n"
        val items = skill.parseGoalItems(goal)
        assertEquals(1, items.size)
        assertEquals("Therapy Sessions", items[0].name)
        assertEquals("$307.01", items[0].fields["amount_dollars"])
        assertEquals("Health Care", items[0].fields["category_name"])
        assertEquals("I may repeat this", items[0].fields["note"])
    }

    @Test
    fun `single-item expense goal parses from the quoted mid-line shape`() {
        val goal = "Add this expense in the Pro Expense app: Expense \"Therapy Sessions\", " +
            "amount $307.01, category \"Health Care\", note \"I may repeat this\""
        val items = skill.parseGoalItems(goal)
        assertEquals(1, items.size)
        assertEquals("Therapy Sessions", items[0].name)
        assertEquals("$307.01", items[0].fields["amount"])
        assertEquals("Health Care", items[0].fields["category"])
        assertEquals("I may repeat this", items[0].fields["note"])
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

        // A reply with more objects than the per-turn cap keeps the FRONT (the order the model
        // wrote them in), not the tail.
        val many = (1..14).joinToString(" ") { """{"action":"tap","x":$it,"y":$it}""" }
        val clipped = skill.parseActions(many)
        assertEquals(12, clipped.size)
        assertEquals(1, clipped.first().x)
        assertEquals(12, clipped.last().x)

        // The terminal still bounds a reply within the cap: nothing after the done survives.
        // A done beyond the cap is part of the clipped tail and is re-issued by the model, so
        // the kept window here ends with the twelfth tap.
        val headThenDone = (1..14).joinToString(" ") { """{"action":"tap","x":$it,"y":$it}""" } +
            " {\"action\":\"done\",\"reply\":\"ok\"}"
        val bounded = skill.parseActions(headThenDone)
        assertEquals(12, bounded.size)
        assertEquals("tap", bounded.last().kind)
        assertEquals(1, bounded.first().x)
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
        override suspend fun alarmSet(hour: Int, minute: Int, days: String, vibrate: Boolean, ringtone: String, date: String): Boolean = false

        /** Required since [PhoneController.zipScan] and [PhoneController.fileRenameByDate] were added. */
        override suspend fun zipScan(fileName: String, mode: String): Boolean = false

        override suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean = false
    }
}
