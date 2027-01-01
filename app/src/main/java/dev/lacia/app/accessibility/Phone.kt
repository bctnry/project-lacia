package dev.lacia.app.accessibility

/**
 * The bridge between the assistant and the accessibility service.
 *
 * One service instance exists per process while the user has it enabled; this holder is what lets
 * the rest of the app ask whether phone control is available without binding to the service.
 */
object Phone {

    @Volatile
    private var service: PhoneUseService? = null

    val available: Boolean get() = service != null

    fun attach(instance: PhoneUseService) {
        service = instance
    }

    fun detach(instance: PhoneUseService) {
        if (service === instance) service = null
    }

    fun describeScreen(): String = service?.describeScreen() ?: "phone control is not enabled"

    suspend fun tap(x: Int, y: Int): Boolean = service?.tap(x, y) ?: false

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300): Boolean =
        service?.swipe(x1, y1, x2, y2, durationMs) ?: false

    fun type(text: String): Boolean = service?.type(text) ?: false

    suspend fun paste(x: Int, y: Int, text: String): Boolean = service?.paste(x, y, text) ?: false

    fun insert(text: String): Boolean = service?.insert(text) ?: false

    suspend fun pressEnter(): Boolean = service?.pressEnter() ?: false

    suspend fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray? =
        service?.screenshotJpeg(maxWidth, quality)

    suspend fun writeStepDump(step: Int, screen: String, frame: ByteArray?): Boolean =
        service?.writeStepDump(step, screen, frame) ?: false

    fun labelledBounds(label: String): Pair<IntArray?, Int> =
        service?.labelledBounds(label) ?: null to 0

    fun boundsOfLabelAt(label: String, x: Int, y: Int): IntArray? =
        service?.boundsOfLabelAt(label, x, y)

    fun boundsOfLabel(label: String): IntArray? = service?.boundsOfLabel(label)

    suspend fun clickElement(label: String): Boolean = service?.clickElement(label) ?: false

    suspend fun setSlider(label: String, percent: Int): Boolean =
        service?.setSlider(label, percent) ?: false

    suspend fun scrollAt(label: String, direction: String): Boolean =
        service?.scrollAt(label, direction) ?: false

    fun readText(label: String): String? = service?.readText(label)

    fun setClipboard(text: String): Boolean = service?.setClipboardText(text) ?: false

    suspend fun pasteClipboard(x: Int, y: Int): Boolean = service?.pasteClipboard(x, y) ?: false

    suspend fun pickDate(month: Int, day: Int, label: String?): Boolean = service?.pickDate(month, day, label) ?: false

    /** Deterministic Google Clock alarm write (see [PhoneUseService.alarmSet]). */
    suspend fun alarmSet(
        hour: Int,
        minute: Int,
        days: String,
        vibrate: Boolean,
        ringtone: String,
        date: String = "",
    ): Boolean = service?.alarmSet(hour, minute, days, vibrate, ringtone, date) ?: false

    /** Downloads zip line count (see [PhoneUseService.zipScan]); the number lands in [lastActionText]. */
    suspend fun zipScan(fileName: String, mode: String): Boolean =
        service?.zipScan(fileName, mode) ?: false

    /** Downloads date-ordered rename (see [PhoneUseService.fileRenameByDate]); the report lands in [lastActionText]. */
    suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean =
        service?.fileRenameByDate(prefix, namingTemplate) ?: false

    /** The last file primitive's payload for the model's notes (a count or a rename report). */
    fun lastActionText(): String = service?.lastActionText ?: ""

    /** gmailclone send (see [PhoneUseService.emailSend]). */
    suspend fun emailSend(to: String, subject: String, body: String, attach: String = ""): Boolean =
        service?.emailSend(to, subject, body, attach) ?: false

    /** SMS send (see [PhoneUseService.smsSend]). */
    suspend fun smsSend(to: String, text: String): Boolean =
        service?.smsSend(to, text) ?: false

    /** SMS provider delete by sender(s) and optional body substring (see [PhoneUseService.smsDelete]). */
    suspend fun smsDelete(sendersCsv: String, contains: String): Boolean =
        service?.smsDelete(sendersCsv, contains) ?: false

    /** Calendar event (see [PhoneUseService.calendarAdd]). */
    suspend fun calendarAdd(title: String, date: String, start: String, end: String, description: String = ""): Boolean =
        service?.calendarAdd(title, date, start, end, description) ?: false

    /** Batched form entry on the currently open form (see [PhoneUseService.formFill]). */
    suspend fun formFill(fields: String): Boolean =
        service?.formFill(fields) ?: false

    /** Contact add (see [PhoneUseService.contactAdd]). */
    suspend fun contactAdd(
        name: String,
        phone: String,
        star: Boolean,
        email: String = "",
        company: String = "",
    ): Boolean = service?.contactAdd(name, phone, star, email, company) ?: false

    /** Old-file zip (see [PhoneUseService.zipOldFiles]). */
    suspend fun zipOldFiles(days: Int, zipName: String): Boolean =
        service?.zipOldFiles(days, zipName) ?: false

    /** Named Downloads delete (see [PhoneUseService.deleteFiles]). */
    suspend fun deleteFiles(filesNewline: String): Boolean =
        service?.deleteFiles(filesNewline) ?: false

    /** List shared-storage files (see [PhoneUseService.fileList]). */
    suspend fun fileList(path: String): Boolean = service?.fileList(path) ?: false

    /** Move/copy shared-storage files (see [PhoneUseService.fileTransfer]). */
    suspend fun fileTransfer(
        from: String,
        to: String,
        filesNewline: String,
        matchCsv: String,
        ext: String,
        month: String,
        copy: Boolean,
    ): Boolean = service?.fileTransfer(from, to, filesNewline, matchCsv, ext, month, copy) ?: false

    /** Selected-file zip (see [PhoneUseService.zipFiles]). */
    suspend fun zipFiles(
        zipName: String,
        filesNewline: String,
        oldestCount: Int,
        withinDays: Int,
        deleteOriginals: Boolean,
    ): Boolean = service?.zipFiles(zipName, filesNewline, oldestCount, withinDays, deleteOriginals) ?: false

    suspend fun vlcAddToPlaylist(file: String, playlist: String): Boolean =
        service?.vlcAddToPlaylist(file, playlist) ?: false

    fun clickAt(x: Int, y: Int): Boolean = service?.clickAt(x, y) ?: false

    fun editableAt(x: Int, y: Int): Boolean = service?.editableAt(x, y) ?: false

    suspend fun typeInto(label: String, text: String): Boolean =
        service?.typeInto(label, text) ?: false

    suspend fun longPress(x: Int, y: Int): Boolean = service?.longPress(x, y) ?: false

    fun longPressElement(label: String): Boolean = service?.longPressElement(label) ?: false

    fun back(): Boolean = service?.back() ?: false

    fun home(): Boolean = service?.home() ?: false

    fun openApp(packageName: String): Boolean = service?.openApp(packageName) ?: false
}
