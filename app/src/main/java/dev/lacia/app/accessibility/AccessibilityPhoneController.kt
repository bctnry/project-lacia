package dev.lacia.app.accessibility

import android.content.Context
import dev.lacia.skills.AppNameMatcher
import dev.lacia.skills.PhoneController

/**
 * [PhoneController] on top of the accessibility service, with app-name resolution.
 *
 * The model thinks in names ("YouTube"), the launcher thinks in package names; resolving here keeps
 * that lookup out of the agent prompt and out of the skill.
 */
class AccessibilityPhoneController(private val context: Context) : PhoneController {

    override val available: Boolean get() = Phone.available

    /**
     * Rewrites the enabled-services setting so the platform binds the service again.
     *
     * `am force-stop` (which the benchmark harness uses to get a clean process between
     * tasks) unbinds an accessibility service, and Android never rebinds it until the
     * setting changes. The debug build is installed with WRITE_SECURE_SETTINGS, so the
     * app can repair its own binding instead of asking the user to visit Settings.
     */
    override fun requestRebind(): Boolean {
        if (Phone.available) return true
        val component = android.content.ComponentName(context, PhoneUseService::class.java)
            .flattenToString()
        val resolver = context.contentResolver
        val enabled = android.provider.Settings.Secure.getString(
            resolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        if (!enabled.split(':').contains(component)) return false
        return runCatching {
            android.provider.Settings.Secure.putString(
                resolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                enabled,
            )
            android.provider.Settings.Secure.putInt(
                resolver,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                1,
            )
            true
        }.getOrDefault(false)
    }

    override fun describeScreen(): String = Phone.describeScreen()

    override suspend fun tap(x: Int, y: Int): Boolean = Phone.tap(x, y)

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        Phone.swipe(x1, y1, x2, y2, durationMs)

    override fun type(text: String): Boolean = Phone.type(text)

    override suspend fun paste(x: Int, y: Int, text: String): Boolean = Phone.paste(x, y, text)

    override fun insert(text: String): Boolean = Phone.insert(text)

    override suspend fun pressEnter(): Boolean = Phone.pressEnter()

    override suspend fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray? =
        Phone.screenshotJpeg(maxWidth, quality)

    override suspend fun writeStepDump(step: Int, screen: String, frame: ByteArray?): Boolean =
        Phone.writeStepDump(step, screen, frame)

    override fun boundsOfLabelAt(label: String, x: Int, y: Int): IntArray? =
        Phone.boundsOfLabelAt(label, x, y)

    override fun labelledBounds(label: String): Pair<IntArray?, Int> =
        Phone.labelledBounds(label)

    override fun boundsOfLabel(label: String): IntArray? = Phone.boundsOfLabel(label)

    override suspend fun clickElement(label: String): Boolean = Phone.clickElement(label)

    override suspend fun setSlider(label: String, percent: Int): Boolean = Phone.setSlider(label, percent)

    override suspend fun scrollAt(label: String, direction: String): Boolean = Phone.scrollAt(label, direction)

    override fun readText(label: String): String? = Phone.readText(label)

    override fun setClipboard(text: String): Boolean = Phone.setClipboard(text)

    override suspend fun pasteClipboard(x: Int, y: Int): Boolean = Phone.pasteClipboard(x, y)

    override suspend fun pickDate(month: Int, day: Int, label: String?): Boolean =
        Phone.pickDate(month, day, label)

    override suspend fun alarmSet(
        hour: Int,
        minute: Int,
        days: String,
        vibrate: Boolean,
        ringtone: String,
        date: String,
    ): Boolean = Phone.alarmSet(hour, minute, days, vibrate, ringtone, date)

    override suspend fun zipScan(fileName: String, mode: String): Boolean =
        Phone.zipScan(fileName, mode)

    override suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean =
        Phone.fileRenameByDate(prefix, namingTemplate)

    override fun lastActionText(): String = Phone.lastActionText()

    override suspend fun emailSend(to: String, subject: String, body: String, attach: String): Boolean =
        Phone.emailSend(to, subject, body, attach)

    override suspend fun smsSend(to: String, text: String): Boolean =
        Phone.smsSend(to, text)

    override suspend fun smsDelete(sendersCsv: String, contains: String): Boolean =
        Phone.smsDelete(sendersCsv, contains)

    override suspend fun calendarAdd(title: String, date: String, start: String, end: String, description: String): Boolean =
        Phone.calendarAdd(title, date, start, end, description)

    override suspend fun formFill(fields: String): Boolean = Phone.formFill(fields)

    override suspend fun contactAdd(
        name: String,
        phone: String,
        star: Boolean,
        email: String,
        company: String,
    ): Boolean = Phone.contactAdd(name, phone, star, email, company)

    override suspend fun zipOldFiles(days: Int, zipName: String): Boolean =
        Phone.zipOldFiles(days, zipName)

    override suspend fun deleteFiles(filesNewline: String): Boolean =
        Phone.deleteFiles(filesNewline)

    override suspend fun fileList(path: String): Boolean = Phone.fileList(path)

    override suspend fun fileTransfer(
        from: String,
        to: String,
        filesNewline: String,
        matchCsv: String,
        ext: String,
        month: String,
        copy: Boolean,
    ): Boolean = Phone.fileTransfer(from, to, filesNewline, matchCsv, ext, month, copy)

    override suspend fun zipFiles(
        zipName: String,
        filesNewline: String,
        oldestCount: Int,
        withinDays: Int,
        deleteOriginals: Boolean,
    ): Boolean = Phone.zipFiles(zipName, filesNewline, oldestCount, withinDays, deleteOriginals)

    override suspend fun vlcAddToPlaylist(file: String, playlist: String): Boolean =
        Phone.vlcAddToPlaylist(file, playlist)

    override fun clickAt(x: Int, y: Int): Boolean = Phone.clickAt(x, y)

    override fun editableAt(x: Int, y: Int): Boolean = Phone.editableAt(x, y)

    override suspend fun typeInto(label: String, text: String): Boolean = Phone.typeInto(label, text)

    override suspend fun longPress(x: Int, y: Int): Boolean = Phone.longPress(x, y)

    override fun longPressElement(label: String): Boolean = Phone.longPressElement(label)

    override fun back(): Boolean = Phone.back()

    override fun home(): Boolean = Phone.home()

    /**
     * Launching an app is an ordinary intent, so it works without the accessibility service.
     * Only reading and tapping *inside* another app needs that permission, and requiring it here
     * turned "open Discord" into a permissions error for a user who had not enabled the service.
     */
    override fun installedApps(): List<AppNameMatcher.Candidate> {        val manager = context.packageManager
        // Only apps with a launcher entry: the agent's prompt should list things a person can
        // open, not services and system packages.
        return manager.getInstalledApplications(0)
            .filter { manager.getLaunchIntentForPackage(it.packageName) != null }
            .map { app ->
                AppNameMatcher.Candidate(
                    label = manager.getApplicationLabel(app).toString(),
                    packageName = app.packageName,
                )
            }
    }

    override fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Best-effort launch by name, for the agent's `open` action. Asking is the skill's job. */
    override fun openApp(nameOrPackage: String): Boolean {
        val match = AppNameMatcher.best(nameOrPackage, installedApps()) ?: return false
        return launch(match.candidate.packageName)
    }

    /**
     * Hands the link to the system, which resolves it to whatever browser is installed.
     *
     * A bare host is treated as a web address, because "open example.com" is how people say it.
     * If several browsers are installed the system shows its own chooser, and the agent can pick
     * one from the screen it then sees.
     */
    override fun openUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val intent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(withScheme),
        )
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Every app that answers a web link, so the prompt can name them instead of assuming one. */
    override fun browsers(): List<String> {
        val manager = context.packageManager
        val probe = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://example.com"),
        )
        return manager.queryIntentActivities(probe, 0)
            .map { it.loadLabel(manager).toString() }
            .distinct()
            .sorted()
    }

    /**
     * Hands a file from Downloads to the app that handles it.
     *
     * The file manager is one route to a downloaded file and, on some builds, an unreliable one:
     * its list is driven by touch events that an accessibility service cannot inject. A share
     * target receives the same file through a content URI, which is what this does, and the
     * browser, the PDF viewer or the gallery then opens it.
     */
    /**
     * Hands a file from shared storage to the app that handles it.
     *
     * A file manager is one route to a downloaded file and an unreliable one for an agent: its
     * list is driven by touch events that an accessibility service cannot inject. This copies the
     * file into the app's own cache and shares it, which is how a share sheet works, so the
     * browser, the PDF viewer or the gallery opens it without a single tap on a list.
     *
     * Reading a file another app downloaded needs access to shared storage: "All files access"
     * on Android 11 and later, read permission before that. Without it this reports failure
     * instead of pretending the file was opened.
     */
    override suspend fun openFile(name: String): Boolean = kotlinx.coroutines.withContext(
        kotlinx.coroutines.Dispatchers.IO,
    ) {
        val wanted = name.trim()
        if (wanted.isEmpty()) return@withContext false
        val source = locate(wanted)
        if (source == null) {
            android.util.Log.w(
                "Lacia.Phone",
                "open_file \"$wanted\": no readable file (all files access=" +
                    "${android.os.Environment.isExternalStorageManager()})",
            )
            return@withContext false
        }
        val shared = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
        val copy = java.io.File(shared, source.name)
        val copied = runCatching { source.copyTo(copy, overwrite = true) }.isSuccess
        if (!copied) {
            android.util.Log.w("Lacia.Phone", "open_file \"$wanted\": could not copy ${source.path}")
            return@withContext false
        }

        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.files",
            copy,
        )
        val type = mimeFor(source.name)
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        android.util.Log.i("Lacia.Phone", "open_file \"$wanted\" ($type) -> $opened")
        opened
    }

    /** Where a named file is likely to be, most specific first. */
    private fun locate(name: String): java.io.File? {
        val storage = android.os.Environment.getExternalStorageDirectory()
        return listOf("Download", "Documents", "Pictures", "Movies", "")
            .map { folder -> if (folder.isEmpty()) java.io.File(storage, name) else java.io.File(storage, "$folder/$name") }
            .firstOrNull { it.isFile && it.canRead() }
    }

    private fun mimeFor(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }
}
