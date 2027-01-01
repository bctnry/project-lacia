package dev.lacia.skills

/**
 * The phone's screen, as far as the assistant is allowed to touch it.
 *
 * Deliberately an interface: the implementation needs an AccessibilityService, which is Android
 * code in the app module, while the agent that drives it lives with the router and the language
 * model. Everything here is best-effort and returns false rather than throwing — a model acting on
 * a stale screen is normal, not exceptional.
 */
interface PhoneController {

    /** False until the user enables the accessibility service. */
    val available: Boolean

    /**
     * Asks the platform to reconnect the accessibility service.
     *
     * Android drops the binding when the hosting process is force-stopped and does not
     * restore it on its own. Rewriting the enabled-services setting makes the system bind
     * again. Returns false when the app cannot write secure settings or the service is not
     * listed as enabled, in which case the caller still has to send the user to Settings.
     */
    fun requestRebind(): Boolean = false

    /** A text listing of the current screen: labels, roles, and tap coordinates. */
    fun describeScreen(): String

    /**
     * The screen as a JPEG, or null when this device cannot provide one.
     *
     * Screenshots arrived in Android 11 for accessibility services, which is why the listing above
     * is still the primary source: on older devices it is the only one.
     */
    suspend fun screenshotJpeg(maxWidth: Int = 720, quality: Int = 70): ByteArray?

    suspend fun writeStepDump(step: Int, screen: String, frame: ByteArray?): Boolean = false

    /** Press and hold at a point, which is how lists expose delete, rename and share. */
    suspend fun longPress(x: Int, y: Int): Boolean

    fun longPressElement(label: String): Boolean = false

    /** Bounds of the node labelled [label] as [left, top, right, bottom], or null if absent. */
    /** Bounds of the node labelled [label], preferring the candidate that contains [x, y]. */
    fun boundsOfLabelAt(label: String, x: Int, y: Int): IntArray? = null
    fun labelledBounds(label: String): Pair<IntArray?, Int> = null to 0

    fun boundsOfLabel(label: String): IntArray?

    /**
     * Clicks the control carrying [label] through its own click action.
     *
     * Where a synthesised tap is ignored by an app, this is the path that still works. False when
     * no matching clickable node exists, in which case the agent falls back to tapping a point.
     */
    suspend fun clickElement(label: String): Boolean = false

    /** Every installed app, so a spoken name can be matched against reality instead of a list. */
    fun installedApps(): List<AppNameMatcher.Candidate>

    /** Launches an app by package name, already resolved. */
    fun launch(packageName: String): Boolean

    suspend fun tap(x: Int, y: Int): Boolean

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean

    fun type(text: String): Boolean

    /** Long-press at the coordinates and paste, for editors that ignore normal text insertion. */
    suspend fun paste(x: Int, y: Int, text: String): Boolean = false

    /**
     * Inserts text at the cursor, keeping what the field already holds.
     *
     * [phone type] replaces the field's contents, which is right for a name box and wrong for a
     * document: "add Hello at the top" typed as a replacement deletes the note.
     */
    fun insert(text: String): Boolean = false

    /**
     * Submits the focused text field (the on-screen keyboard's Enter or Go key).
     *
     * Android gives an accessibility service no key injection, so this walks the same path a
     * person does: the keyboard's own key node, or the field's input action where the platform
     * exposes one.
     */
    suspend fun pressEnter(): Boolean

    fun back(): Boolean

    fun home(): Boolean

    /** Launches an app by display name or package name. */
    fun openApp(nameOrPackage: String): Boolean

    /**
     * Opens a link in whichever app the phone uses for web pages.
     *
     * Which browser that is, is the phone's business. Naming one here would make "open this page"
     * fail on a phone that does not have it, and the assistant has no reason to care whether the
     * user prefers Chrome, Firefox or the vendor's own browser.
     */
    fun openUrl(url: String): Boolean = false

    /**
     * Apps that can open a web link, so the agent knows a browser exists without guessing a name.
     *
     * Empty on platforms that cannot enumerate them; the agent prompt then simply omits the line.
     */
    fun browsers(): List<String> = emptyList()

    /**
     * Focuses the field named [label] and types [text] in one action.
     *
     * A tap and a type are two steps in which the screen can move between them; naming the field
     * and writing into it is one intent, and the platform can resolve the label to the field.
     */
    suspend fun typeInto(label: String, text: String): Boolean = false

    /**
     * Opens a file from shared storage in whichever app handles that kind of file.
     *
     * The file manager is one way to reach a download and it is not always a reliable one: its
     * list is driven by touch events that an accessibility service cannot always inject. Handing
     * the file itself to the system is what a share sheet does, and the browser, the PDF viewer or
     * the gallery then opens it directly.
     */
    suspend fun openFile(name: String): Boolean = false

    /**
     * Scrolls the named container ("the category row", "the list") in [direction] by a third of
     * its own size. "left" is where the finger goes: a leftward swipe reveals what is further
     * along a row. Fails when the label names nothing that scrolls.
     */
    suspend fun scrollAt(label: String, direction: String): Boolean = false

    /**
     * Sets a slider (a control with "range=min..max now=X") to [percent] of its range.
     *
     * Aiming a swipe by eye is how "maximum brightness" ended at 143 out of 255. The control knows
     * its own geometry; this computes the thumb's position from it and drags exactly that far.
     */
    suspend fun setSlider(label: String, percent: Int): Boolean = false

    /**
     * Scrolls the named container ("the category row", "the list") in [direction] by a third of
     * its own size. "left" is where the finger goes: a leftward swipe reveals what is further
     * along a row. Fails when the label names nothing that scrolls.
     */


    /**
     * The full text of the field named [label] — the reading tool for documents that are longer
     * than what the screen listing shows. Null when nothing readable answers that name.
     */
    fun readText(label: String): String? = null

    /** Puts [text] on the system clipboard: the action half of [paste]. */
    fun setClipboard(text: String): Boolean = false

    /**
     * Long-presses the point and pastes whatever the system clipboard holds, without writing to
     * the clipboard first. For tasks that reference "the clipboard content": the system holds
     * text the agent cannot know, and pasting it as-is is the only way to read it.
     */
    suspend fun pasteClipboard(x: Int, y: Int): Boolean = false

    /**
     * Drives an open (or labelled) date-picker dialog to month/day and confirms with OK.
     * Picker day grids render clipped on many screens and a model wastes its budget attempting
     * to scroll at them; the month strip and day cell are handled here, header-verified.
     */
    suspend fun pickDate(month: Int, day: Int, label: String?): Boolean

    /** Deterministic Google Clock alarm write: hour 0-23, minute, a day spec
     *  ("weekend"/"weekdays"/"daily"/"once" or day names), vibrate, ringtone entry;
     *  an optional YYYY-MM-DD date schedules a one-time alarm for that date. */
    suspend fun alarmSet(
        hour: Int,
        minute: Int,
        days: String,
        vibrate: Boolean,
        ringtone: String,
        date: String = "",
    ): Boolean

    /** Downloads zip line count; the number is delivered via [lastActionText] after the call. */
    suspend fun zipScan(fileName: String, mode: String): Boolean

    /** Downloads date-ordered rename; the report is delivered via [lastActionText] after the call. */
    suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean

    /** List files under a shared-storage folder; the listing lands in [lastActionText]. */
    suspend fun fileList(path: String): Boolean = false

    /** Move or copy matching files from one shared-storage folder to another. */
    suspend fun fileTransfer(
        from: String,
        to: String,
        filesNewline: String,
        matchCsv: String,
        ext: String,
        month: String,
        copy: Boolean,
    ): Boolean = false

    /** The last file primitive's payload for the model's notes (line count/rename report). */
    fun lastActionText(): String = ""

    /** gmailclone send: to, subject, body, optional comma-separated Downloads attachments. */
    suspend fun emailSend(to: String, subject: String, body: String, attach: String = ""): Boolean = false

    /** SMS send through the Messages app: recipient number and message. */
    suspend fun smsSend(to: String, text: String): Boolean = false

    /** Delete SMS rows by sender(s), optionally only those containing [contains]. */
    suspend fun smsDelete(sendersCsv: String, contains: String): Boolean = false

    /** Calendar event via the calendar app's INSERT intent: title, description, date (YYYY-MM-DD), start/end (HH:MM). */
    suspend fun calendarAdd(title: String, date: String, start: String, end: String, description: String = ""): Boolean = false

    /** Batched form entry on the currently open form (see [PhoneUseService.formFill]). */
    suspend fun formFill(fields: String): Boolean = false

    /** Contacts provider write: add or update a contact (name/phone/email/company), optionally starred. */
    suspend fun contactAdd(
        name: String,
        phone: String,
        star: Boolean,
        email: String = "",
        company: String = "",
    ): Boolean = false

    /** Zip Downloads files older than [days] into [zipName] and delete them. */
    suspend fun zipOldFiles(days: Int, zipName: String): Boolean = false

    /** Delete named files in Downloads; the deleted/missing report lands in [lastActionText]. */
    suspend fun deleteFiles(filesNewline: String): Boolean = false

    /** Zip selected Downloads files (explicit names, oldest N, or within N days). */
    suspend fun zipFiles(
        zipName: String,
        filesNewline: String,
        oldestCount: Int,
        withinDays: Int,
        deleteOriginals: Boolean,
    ): Boolean = false

    suspend fun vlcAddToPlaylist(file: String, playlist: String): Boolean = false

    /**
     * Clicks whatever view sits directly under this point. The fallback for windows that ignore
     * an injected tap; false when there is nothing clickable there.
     */
    fun clickAt(x: Int, y: Int): Boolean = false

    /** Whether the view under this point is a text field (a place where a click would move the caret). */
    fun editableAt(x: Int, y: Int): Boolean = false
}
