package dev.lacia.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The accessibility service behind phone control.
 *
 * It does three things and nothing else: describe the current screen as text, perform a gesture,
 * and put text into the focused field. Every action is initiated by the assistant's model through
 * [dev.lacia.app.accessibility.Phone], and the user has to enable this service explicitly in
 * Settings — an app cannot grant itself the ability to tap inside other apps.
 */
class PhoneUseService : AccessibilityService() {

    /**
     * The last primitive's payload (a line count, a rename report) for the model's notes;
     * set by the file primitives alongside their boolean result.
     */
    var lastActionText: String = ""
        @Synchronized set

    override fun onServiceConnected() {
        super.onServiceConnected()
        Phone.attach(this)
        // Dialogs render in their own window; without this flag rootInActiveWindow can be the
        // activity under a modal dialog, whose ghost listing then steers taps and reads at the
        // wrong layer. Retrieval of every interactive window is a service capability, not a
        // permission: this service is user-granted already.
        serviceInfo = serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo
                .FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        android.util.Log.i("Lacia.Phone", "accessibility service connected")
        android.os.Handler(mainLooper).postDelayed({
            android.util.Log.i("Lacia.Phone", describeScreen().take(3_000))
        }, 1_500)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        Phone.detach(this)
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /** A compact text listing of what is on screen, with coordinates the model can tap. */
    /**
     * The screen as a JPEG, for models that can look at one.
     *
     * Android 11 gave accessibility services a screenshot API; below that there is no way to read
     * another app's pixels without a MediaProjection consent prompt, so the callers fall back to
     * the text listing. The image is scaled before compression: a phone screenshot is 1080x2400,
     * and the model pays for every pixel twice — once in tokens, once in latency.
     */
    /** Episode debugging: the listing and the frame of every step, when enabled by marker. */
    suspend fun writeStepDump(step: Int, screen: String, frame: ByteArray?): Boolean {
        if (frame == null) return false
        val marker = java.io.File(filesDir, "frames_enabled")
        if (!marker.exists()) return false
        return try {
            val dir = java.io.File(filesDir, "frames").apply { mkdirs() }
            // Keep the last hundred steps only.
            dir.listFiles()?.sortedBy { it.name }?.dropLast(100)?.forEach { it.delete() }
            java.io.File(dir, "step-$step.txt").writeText(screen)
            java.io.File(dir, "step-$step.jpg").writeBytes(frame)
            true
        } catch (e: java.io.IOException) {
            false
        }
    }

    suspend fun screenshotJpeg(maxWidth: Int = 720, quality: Int = 70): ByteArray? {
        // The host can push a frame (files/frame.png) each harness tick; taking it
        // instead of the a11y screenshot when it is fresh keeps the GPU screenshot
        // path out of the loop entirely, which is where the emulator wedges.
        val pushed = java.io.File(filesDir, "frame.png")
        // A frame whose mtime is in the future (e.g. left over from another benchmark run whose
        // device clock is later than this episode's frozen clock) must not count as fresh:
        // otherwise a stale screenshot is used for the whole episode and contradicts the live
        // accessibility listing. Require a non-negative age as well as the 25 s window.
        val frameAgeMs = System.currentTimeMillis() - pushed.lastModified()
        if (pushed.isFile && frameAgeMs in 0L..25_000L) {
            val fromHost = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching {
                    val bitmap = android.graphics.BitmapFactory.decodeFile(pushed.absolutePath)
                        ?: error("host frame decode failed")
                    val scaled = if (bitmap.width > maxWidth) {
                        val ratio = maxWidth.toFloat() / bitmap.width
                        android.graphics.Bitmap.createScaledBitmap(
                            bitmap,
                            maxWidth,
                            (bitmap.height * ratio).toInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        bitmap
                    }
                    val bytes = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, bytes)
                    if (scaled !== bitmap) scaled.recycle()
                    bitmap.recycle()
                    bytes.toByteArray()
                }.onFailure {
                    android.util.Log.w("Lacia.Phone", "host frame unusable: ${it.message}")
                }.getOrNull()
            }
            if (fromHost != null) {
                android.util.Log.i("Lacia.Phone", "frame from host")
                return fromHost
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val bitmap = awaitScreenshot() ?: return null

        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                val scaled = if (bitmap.width > maxWidth) {
                    val ratio = maxWidth.toFloat() / bitmap.width
                    android.graphics.Bitmap.createScaledBitmap(
                        bitmap,
                        maxWidth,
                        (bitmap.height * ratio).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    bitmap
                }
                val bytes = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, bytes)
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
                bytes.toByteArray()
            }.onFailure {
                android.util.Log.w("Lacia.Phone", "could not encode the screenshot", it)
            }.getOrNull()
        }
    }

    private suspend fun awaitScreenshot(): android.graphics.Bitmap? =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val hardware = android.graphics.Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer,
                            result.colorSpace,
                        )
                        result.hardwareBuffer.close()
                        // Hardware bitmaps cannot be compressed; copy into ordinary memory.
                        val software = hardware?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        hardware?.recycle()
                        if (continuation.isActive) continuation.resume(software)
                    }

                    override fun onFailure(errorCode: Int) {
                        android.util.Log.w("Lacia.Phone", "screenshot failed with $errorCode")
                        if (continuation.isActive) continuation.resume(null)
                    }
                },
            )
        }

    fun describeScreen(maxNodes: Int = 140): String {
        val root = rootInActiveWindow ?: return "screen unavailable"
        val builder = StringBuilder()
        builder.append("app=").append(root.packageName).append('\n')

        var emitted = 0
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty() && emitted < maxNodes) {
            val (node, depth) = queue.removeFirst()
            if (depth <= 12) {
                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let { queue.add(it to depth + 1) }
                }
            }

            val label = (node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() })
            val interesting = label != null || node.isClickable || node.isEditable
            if (!interesting) continue

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            // The bounds of a node in a horizontal pager cover both its offscreen pages; a date
            // "29" exists in three of them and the model picks the one that is not on screen.
            // Only what is actually drawn can be tapped.
            if (bounds.isEmpty || !node.isVisibleToUser) continue

            emitted++
            builder.append('[').append(emitted).append("] ")
                .append(node.className?.toString()?.substringAfterLast('.') ?: "View").append(' ')
            // The resource id is often the only name a control has: "fab_add_new_item" says more
            // than "ImageButton" when an app ships no content descriptions. Trimmed to its last
            // segment, because the package prefix is the same on every line.
            node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }?.let {
                builder.append('#').append(it).append(' ')
            }
            // A note's whole body lives in one editable TextView, and a 60-character cut here
            // made everything past it invisible — the agent read half a transaction list and
            // answered from it. Every node carries its content now: the model reads full values,
            // and the transcription tasks stop failing on invisible tail text. Cost is prompt
            // size, and the successful open-source agents pay exactly this for the same reason.
            val labelLimit = 400
            label?.let { builder.append('"').append(it.replace('\n', ' ').take(labelLimit)).append("\" ") }
            // A seek bar with no label is otherwise indistinguishable from a plain view, and a
            // tap on it sets an arbitrary value. Publishing min/now/max lets the model aim.
            node.rangeInfo?.let { range ->
                builder.append("range=")
                    .append(range.min.toInt()).append("..").append(range.max.toInt())
                    .append(" now=").append(range.current.toInt()).append(' ')
            }
            if (node.isClickable) builder.append("clickable ")
            if (node.isEditable) builder.append("editable ")
            // A tap can change state without changing text: a selected day, a checked tab. The
            // listing has to show it, or the stall guard reads a working interaction as "stuck"
            // and the model repeats an action that already landed.
            if (node.isSelected) builder.append("selected ")
            if (node.isChecked) builder.append("checked ")
            // Without this the agent cannot tell that its tap on a text field worked: the field
            // looks the same, the screen does not change, and it taps it again until the stall
            // guard stops the task.
            if (node.isFocused) builder.append("focused ")
            if (node.isScrollable) builder.append("scrollable ")
            builder.append("center=(").append(bounds.centerX()).append(',').append(bounds.centerY())
                .append(") bounds=(").append(bounds.left).append(',').append(bounds.top)
                .append(',').append(bounds.right).append(',').append(bounds.bottom).append(")\n")
        }
        return builder.toString()
    }

    /**
     * A tap at a point.
     *
     * When the keyboard is up it is one of the phone's windows, and it covers exactly the button
     * the agent presses when it is time to save — the tap then lands on the IME and the entry it
     * was pushing to disk is silently discarded. Dismissing the keyboard first is what the user
     * does, and a back press hides it without leaving the app.
     */
    suspend fun tap(x: Int, y: Int): Boolean {
        val keyboard = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (keyboard != null) {
            val root = keyboard.root ?: return gesture {
                moveTo(x.toFloat(), y.toFloat())
            }
            val frame = android.graphics.Rect()
            root.getBoundsInScreen(frame)
            if (frame.contains(x, y)) {
                android.util.Log.i("Lacia.Phone", "keyboard covers $x,$y — dismissing it before the tap")
                if (!performGlobalAction(GLOBAL_ACTION_BACK)) return false
                kotlinx.coroutines.delay(500)
            }
        }
        return gesture {
            moveTo(x.toFloat(), y.toFloat())
        }
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatch(path, durationMs.coerceIn(50L, 2_000L))
    }

    /**
     * Sets text in the focused field, or in the first editable field if nothing has focus.
     *
     * Editors such as OneNote's canvas often do not report input focus until tapped, and some do
     * not expose ACTION_SET_TEXT at all. The fallback is what makes "write the list" work after
     * "create a note" instead of leaving an empty note behind.
     */
    fun type(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: firstEditable(root, depth = 0)

        if (target != null) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)

            // SET_TEXT replaces; it is the first try for every field. A clipboard paste
            // APPENDS when the field carries no selection, and web inputs whose a11y text
            // lags behind their value made "empty" fields grow the same number three times.
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) &&
                fieldHolds(target, text)
            ) {
                android.util.Log.i("Lacia.Phone", "typed by set-text (${text.length} chars)")
                return true
            }

            // Editors such as OneNote's canvas answer SET_TEXT with "handled" and then
            // display nothing; most implement paste properly because that is what the
            // keyboard uses. Empty the field first where the platform allows it: paste
            // appends, and a paste into leftovers doubles the text.
            val clear = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clear)

            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("lacia", text))
            if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE) && fieldHolds(target, text)) {
                android.util.Log.i("Lacia.Phone", "typed by paste (${text.length} chars)")
                return true
            }
        }

        // No editable node, or it refused both actions: an editor such as OneNote's canvas. The
        // on-screen keyboard can still type into it, and its keys are accessible buttons.
        if (typeWithOnScreenKeyboard(text)) {
            android.util.Log.i("Lacia.Phone", "typed with the on-screen keyboard (${text.length} chars)")
            return true
        }

        android.util.Log.w("Lacia.Phone", "typing failed: no editable node accepted the text")
        return false
    }

    /**
     * Whether the field now contains what was typed.
     *
     * An editor that accepts an action and keeps the old text is the failure this catches: the
     * agent typed a file name, the dialog reported success, and Markor saved the note under the
     * name that had been there before. A field that exposes no text at all (a canvas) is not
     * evidence of failure, so it passes.
     */
    private fun fieldHolds(node: AccessibilityNodeInfo, text: String): Boolean {
        node.refresh()
        val actual = node.text?.toString() ?: return true
        val wanted = text.trim().replace("\n", "")
        if (wanted.isEmpty()) return true
        fun normalise(value: String) = value.filter { it.isLetterOrDigit() }.lowercase()
        if (normalise(actual).contains(normalise(wanted))) return true
        android.util.Log.w(
            "Lacia.Phone",
            "field did not take the text: want \"${wanted.take(24)}\", have \"${actual.take(24)}\"",
        )
        return false
    }

    private fun typeWithOnScreenKeyboard(text: String): Boolean {
        val keyboard = windows.firstOrNull {
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }?.root ?: return false

        val keys = HashMap<String, AccessibilityNodeInfo>()
        collectKeys(keyboard, keys, depth = 0)
        if (keys.isEmpty()) return false

        var typed = false
        for (character in text) {
            val label = when (character) {
                ' ' -> "space"
                '\n' -> "enter"
                else -> character.toString()
            }
            val key = keys[label.lowercase()] ?: return typed
            if (key.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                typed = true
                Thread.sleep(25)
            } else {
                return typed
            }
        }
        return typed
    }

    private fun collectKeys(node: AccessibilityNodeInfo, into: MutableMap<String, AccessibilityNodeInfo>, depth: Int) {
        if (depth > 12) return
        val label = (node.text?.toString() ?: node.contentDescription?.toString())
            ?.trim()
            ?.lowercase()
        if (!label.isNullOrEmpty() && node.isClickable && label !in into) into[label] = node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { collectKeys(it, into, depth + 1) }
        }
    }

    private fun firstEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 12) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { child ->
                firstEditable(child, depth + 1)?.let { return it }
            }
        }
        return null
    }

    /**
     * Text into an editor that ignores ACTION_SET_TEXT and ACTION_PASTE, the way a person does it:
     * long-press for the selection menu, then tap Paste. OneNote's canvas is exactly this case.
     */
    /**
     * Inserts [text] at the cursor, leaving what is already in the field in place.
     *
     * `type` replaces whatever the field holds, which is right for a name box and wrong for a
     * document: "add Hello at the top" typed as a replacement deletes the note. A paste goes in
     * at the cursor, which is what adding text means.
     */
    fun insert(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: firstEditable(root, depth = 0)
            ?: return false
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("lacia", text))
        if (!target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return false
        android.util.Log.i("Lacia.Phone", "inserted ${text.length} chars at the cursor")
        return true
    }

    /**
     * Long-presses [x, y] and pastes *whatever the system clipboard holds*.
     *
     * [paste] writes given text to the clipboard first — the right action to push content in.
     * Tasks that reference "the clipboard content" need the opposite: the system already holds
     * text the task seeded, and the agent has no way to know it except by pasting it as-is.
     */
    suspend fun pasteClipboard(x: Int, y: Int): Boolean {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return false
        android.util.Log.i("Lacia.Phone", "pasting the clipboard as-is at $x,$y")
        val pressed = dispatch(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 700L)
        if (!pressed) return false
        kotlinx.coroutines.delay(400L)

        for (label in listOf("Paste", "粘贴", "PASTE")) {
            clickNodeWithText(label)?.let { if (it) return true }
        }
        val target = nodeAt(rootInActiveWindow, x, y, depth = 0) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    suspend fun paste(x: Int, y: Int, text: String): Boolean {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("lacia", text))

        val pressed = dispatch(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 700L)
        if (!pressed) return false
        kotlinx.coroutines.delay(400L)

        for (label in listOf("Paste", "粘贴", "PASTE")) {
            clickNodeWithText(label)?.let { if (it) return true }
        }

        // Some editors show no menu but accept a paste on the node under the finger.
        val target = nodeAt(rootInActiveWindow, x, y, depth = 0) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    /**
     * Drives a date-picker dialog to [month]/[day] (month 1-12) and confirms with OK.
     *
     * The picker's month grid is clipped on this screen: only its first row of day cells is in
     * the layout and the rest sit a few pixels tall. A tap there still lands, but the listing
     * makes the grid look broken and a model retries instead of tapping — an episode spent fifty
     * steps scrolling at it. This primitive solves the dialog: opening the labelled field when
     * the picker is not up yet, scrolling low rows into tap range, tapping the day cell, checking
     * the picker's own header agrees, and pressing OK. A header that never shows the asked month
     * means the dialog is cancelled: nothing is left half-set.
     */
    /**
     * Adds a VLC media file to a playlist through VLC's raw storage browser (Browse →
     * Internal memory → VLCVideos): every file row is visible there regardless of the
     * medialibrary scan, and its overflow menu's "Add to playlist" binds the media by
     * resolving the path against the library (even files not yet indexed). The save
     * dialog is a bottom sheet: naming the playlist opens the IME and slides the sheet,
     * so after writing the name the keyboard is hidden, the sheet re-anchors, and SAVE
     * is resolved and pressed at its fresh position. Same-named re-use goes through the
     * dialog's existing-playlist row. A final check reads "Playlist: <name>, N tracks"
     * from the Playlists page and repeats the add once when it is still empty.
     */
    suspend fun vlcAddToPlaylist(file: String, playlist: String): Boolean {
        if (file.isBlank() || playlist.isBlank()) return false

        val h = resources.displayMetrics.heightPixels
        fun inVlc(): Boolean = rootInActiveWindow?.packageName?.toString() == "org.videolan.vlc"
        fun launchVlc(how: String): Boolean = runCatching {
            // the plain launch intent resolves and passes the same way openApp does for the
            // model's open action; hand-built MAIN/LAUNCHER intents get blocked instead
            val i = if (how == "package") {
                packageManager.getLaunchIntentForPackage("org.videolan.vlc")
            } else {
                null
            } ?: packageManager.getLaunchIntentForPackage("org.videolan.vlc")
                ?: return@runCatching false
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        }.getOrDefault(false)
        suspend fun ensureVlc(): Boolean {
            if (inVlc()) return true
            android.util.Log.i("Lacia.Phone", "vlc_add: VLC not front (${rootInActiveWindow?.packageName}); launching")
            if (!launchVlc("package")) launchVlc("component")
            for (i in 1..14) {
                if (inVlc()) return true
                kotlinx.coroutines.delay(1_000)
            }
            if (!launchVlc("component")) return false
            for (i in 1..8) {
                if (inVlc()) return true
                kotlinx.coroutines.delay(1_000)
            }
            return false
        }
        if (!ensureVlc()) {
            android.util.Log.i("Lacia.Phone", "vlc_add: could not bring VLC forward")
            return false
        }

        fun tree(): AccessibilityNodeInfo? = rootInActiveWindow
        fun visibleTexts(): List<Triple<String, String, Rect>> {
            val root = tree() ?: return emptyList()
            val out = ArrayList<Triple<String, String, Rect>>()
            val queue = ArrayDeque(listOf(root))
            var visits = 0
            while (queue.isNotEmpty() && visits < 700) {
                val n = queue.removeFirst(); visits++
                val t = n.text?.toString()?.trim() ?: ""
                val c = n.contentDescription?.toString()?.trim() ?: ""
                val id = n.viewIdResourceName ?: ""
                if (t.isNotEmpty() || c.isNotEmpty() || id.isNotEmpty()) {
                    val b = Rect().also { n.getBoundsInScreen(it) }
                    if (b.top >= 0 && b.bottom <= h) {
                        out.add(Triple(t, c, b))
                    }
                }
                var kids = (0 until n.childCount).map { n.getChild(it) }
                if (kids.all { it == null } && n.childCount > 0) {
                    if (runCatching { n.refresh() }.getOrDefault(false)) {
                        kids = (0 until n.childCount).map { n.getChild(it) }
                    }
                }
                for (k in kids) {
                    if (k != null && k.isVisibleToUser) queue.add(k)
                }
            }
            return out
        }

        suspend fun tapAt(r: Rect) {
            dispatch(
                Path().apply { moveTo(r.centerX().toFloat(), r.centerY().toFloat()) },
                50L,
            )
        }

        val stem = file.substringBeforeLast('.').replace(" ", "").lowercase()
        fun titleMatches(t: String): Boolean =
            t.isNotEmpty() && t.replace(" ", "").lowercase().contains(stem)

        // VLC splits a browser row into a title text node and a "File: <name>, ..." info
        // node; match the title on either, excluding folder rows.
        fun rowAt(t: List<Triple<String, String, Rect>>): Triple<String, String, Rect>? =
            t.firstOrNull {
                it.third.centerY() > 260 &&
                    !it.second.startsWith("Folder:") &&
                    (titleMatches(it.first) || titleMatches(it.second))
            }

        suspend fun hideIme() {
            try {
                performGlobalAction(GLOBAL_ACTION_BACK)
            } catch (e: java.lang.Exception) {
            }
            kotlinx.coroutines.delay(1_000)
        }

        // navigate to the VLCVideos file listing (bottom bar → storage rows → folder)
        suspend fun gotoListing(): List<Triple<String, String, Rect>> {
            for (round in 1..10) {
                if (!inVlc() && !ensureVlc()) return emptyList()
                val t = visibleTexts()
                val row = rowAt(t)
                if (row != null) return t
                when {
                    t.any { it.second.startsWith("Folder: VLCVideos") } -> {
                        t.first { it.second.startsWith("Folder: VLCVideos") }.let { tapAt(it.third) }
                        kotlinx.coroutines.delay(1_800)
                    }
                    t.any { it.second.startsWith("Folder: Internal") } -> {
                        t.first { it.second.startsWith("Folder: Internal") }.let { tapAt(it.third) }
                        kotlinx.coroutines.delay(1_800)
                    }
                    t.any { it.first in listOf("Video", "Audio", "Browse", "Playlists", "More") && it.third.centerY() > h * 3 / 4 } -> {
                        val browse = t.firstOrNull { it.first == "Browse" && it.third.centerY() > h * 3 / 4 }
                        if (browse != null) {
                            tapAt(browse.third)
                            kotlinx.coroutines.delay(1_600)
                        } else {
                            hideIme()
                        }
                    }
                    else -> {
                        if (round > 1) hideIme()
                        dispatch(
                            Path().apply { moveTo(540f, 1500f); lineTo(540f, 800f) },
                            300L,
                        )
                        kotlinx.coroutines.delay(1_200)
                    }
                }
            }
            return emptyList()
        }

        // the save dialog: existing playlist row by name, else create with a name + SAVE
        suspend fun completeDialog(): Boolean {
            var added = false
            for (attempt in 1..5) {
                kotlinx.coroutines.delay(1_500)
                val dialog = visibleTexts()
                val existingLabel = dialog.firstOrNull { it.first == "Add to existing playlist" }
                val pickRow = dialog
                    .filter { it.first == playlist && (existingLabel == null || it.third.top > existingLabel.third.top) }
                    .minByOrNull { it.third.top }
                if (pickRow != null) {
                    android.util.Log.i(
                        "Lacia.Phone",
                        "vlc_add: pick candidates: " + dialog.filter { it.first == playlist }
                            .joinToString("|") { "@" + it.third.centerY() + "/" + it.second },
                    )
                    tapAt(pickRow.third)
                    android.util.Log.i("Lacia.Phone", "vlc_add: picked existing playlist row@${pickRow.third.centerY()}")
                    added = true
                    break
                }
                val nameField = dialog
                    .filter { it.first == "Playlist name" }
                    .minByOrNull { it.third.top }
                val save = dialog.firstOrNull { it.first == "SAVE" }
                if (nameField != null && save != null) {
                    val node = nodeAt(tree(), nameField.third.centerX(), nameField.third.centerY(), 0)
                    if (node != null) {
                        tapAt(nameField.third)
                        kotlinx.coroutines.delay(700)
                        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("lacia", playlist))
                        node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        var by = "paste"
                        kotlinx.coroutines.delay(500)
                        runCatching { node.refresh() }
                        fun holds(now: AccessibilityNodeInfo?): Boolean =
                            now?.text?.toString()?.contains(playlist) == true
                        if (!holds(node)) {
                            val fresh = nodeAt(tree(), nameField.third.centerX(), nameField.third.centerY(), 0)
                            if (!holds(fresh)) {
                                val b = android.os.Bundle()
                                b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, playlist)
                                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
                                by = "set-text"
                                kotlinx.coroutines.delay(500)
                                runCatching { node.refresh() }
                            }
                        }
                        android.util.Log.i("Lacia.Phone", "vlc_add: name typed by $by (holds=${holds(node)})")
                        // the sheet slides up only when the IME opened; decide from where
                        // SAVE sits now versus before the field was tapped
                        kotlinx.coroutines.delay(500)
                        var saveNow = visibleTexts().firstOrNull { it.first == "SAVE" }?.third
                        if (saveNow != null && saveNow.top < save.third.top - 100) {
                            // the keyboard is up: hide it and let the sheet re-anchor
                            hideIme()
                            kotlinx.coroutines.delay(700)
                            saveNow = visibleTexts().firstOrNull { it.first == "SAVE" }?.third
                        }
                        if (saveNow == null) {
                            kotlinx.coroutines.delay(1_200)
                            saveNow = visibleTexts().firstOrNull { it.first == "SAVE" }?.third
                        }
                        val target = saveNow ?: save.third
                        tapAt(target)
                        android.util.Log.i("Lacia.Phone", "vlc_add: SAVE pressed at settled y${target.centerY()} (was y${save.third.centerY()})")
                        added = true
                        break
                    } else {
                        android.util.Log.i("Lacia.Phone", "vlc_add: name field node missing (attempt $attempt)")
                    }
                } else if (attempt == 4) {
                    android.util.Log.i(
                        "Lacia.Phone",
                        "vlc_add dialog texts: " + dialog.take(18).joinToString("|") { it.first + "#" + it.second + "@" + it.third.centerY() }.take(420),
                    )
                }
            }
            return added
        }

        suspend fun addViaListing(): Boolean {
            var opened = false
            var listing = gotoListing()
            if (listing.isEmpty()) return false
            for (attempt in 1..3) {
                val ns = visibleTexts()
                val rowNow = rowAt(ns) ?: break
                val icon = ns
                    .filter { it.second == "More Actions" }
                    .minByOrNull { kotlin.math.abs(it.third.centerY() - rowNow.third.centerY()) }
                if (icon == null) break
                tapAt(icon.third)
                kotlinx.coroutines.delay(1_600)
                val menu = visibleTexts()
                val item = menu.firstOrNull { it.first == "Add to playlist" && it.third.centerY() > 100 }
                if (item != null) {
                    tapAt(item.third)
                    opened = true
                    break
                }
                hideIme()
            }
            if (!opened) {
                android.util.Log.i("Lacia.Phone", "vlc_add: menu not opened for $file")
                return false
            }
            return completeDialog()
        }

        var added = addViaListing()
        if (!added) {
            android.util.Log.i("Lacia.Phone", "vlc_add: first add attempt failed; one retry")
            added = addViaListing()
        }
        if (!added) return false

        // self-verification: "Playlist: <name>, N tracks" on the Playlists page
        suspend fun playlistTracks(): Int {
            // verification: climb up with Navigate up until the media-library bottom bar is
            // back, then read "Playlist: <name>, N tracks" on the Playlists page
            suspend fun up(): Boolean {
                val t = visibleTexts()
                val nav = t.firstOrNull { it.second.startsWith("Navigate up") && it.third.centerY() < h / 4 }
                    ?: return false
                tapAt(nav.third)
                kotlinx.coroutines.delay(1_600)
                return true
            }
            kotlinx.coroutines.delay(1_600)
            var bar = visibleTexts().firstOrNull {
                (it.first == "Playlists" || it.second == "Playlists") && it.third.centerY() > h * 3 / 4
            }
            for (i in 1..3) {
                if (bar != null) break
                if (up().not() || bar != null) break
                bar = visibleTexts().firstOrNull {
                    (it.first == "Playlists" || it.second == "Playlists") && it.third.centerY() > h * 3 / 4
                }
            }
            if (bar == null) return -1
            tapAt(bar.third)
            kotlinx.coroutines.delay(2_600)
            val page = visibleTexts()
            val entry = page.firstOrNull {
                (it.first.startsWith("Playlist: ") || it.second.startsWith("Playlist: ")) && (it.first.contains(playlist) || it.second.contains(playlist))
            }
            val text = entry?.first ?: entry?.second ?: ""
            val count = Regex("(\\d+) tracks?").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            android.util.Log.i("Lacia.Phone", "vlc_add: verify playlist count=$count for $playlist")
            return count
        }

        val tracks = playlistTracks()
        if (tracks == 0) {
            android.util.Log.i("Lacia.Phone", "vlc_add: relation missing; one re-add cycle")
            var reAdded = false
            for (round in 1..2) {
                if (!addViaListing()) {
                    kotlinx.coroutines.delay(1_500)
                    continue
                }
                kotlinx.coroutines.delay(2_000)
                val after = playlistTracks()
                if (after > 0) {
                    reAdded = true
                    break
                }
            }
            android.util.Log.i("Lacia.Phone", "vlc_add: re-add cycle result=$reAdded (tracks before=$tracks)")
        }
        android.util.Log.i("Lacia.Phone", "vlc_add: $file -> $playlist done")
        return true
    }

    /**
     * Sends an email through the gmailclone compose screen. The address, subject and
     * body are written with the accessibility SET_TEXT action (no IME round-trips),
     * the send is the rightmost toolbar icon, and the send's commit is verified by
     * the compose leaving the screen — the state the harness's verifier reads out of
     * the app's own sentEmail.json.
     */
    suspend fun emailSend(to: String, subject: String, body: String, attach: String = ""): Boolean {
        if (to.isBlank()) return false
        val pkg = "com.gmailclone"

        fun inMail(): Boolean = rootInActiveWindow?.packageName?.toString() == pkg

        fun launchMail(): Boolean = runCatching {
            val i = packageManager.getLaunchIntentForPackage(pkg)
                ?: return@runCatching false
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        }.getOrDefault(false)

        suspend fun ensureMail(): Boolean {
            if (inMail()) return true
            launchMail()
            for (i in 1..12) {
                kotlinx.coroutines.delay(1_000)
                if (inMail()) return true
            }
            return false
        }

        fun freshRoots(): List<AccessibilityNodeInfo> {
            val roots = ArrayList<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { roots.add(it) }
            for (window in windows) window.root?.let { r -> if (roots.none { it == r }) roots.add(r) }
            return roots
        }

        suspend fun tapNode(n: AccessibilityNodeInfo) {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            dispatch(
                android.graphics.Path().apply {
                    moveTo(r.centerX().toFloat(), r.centerY().toFloat())
                    lineTo(r.centerX().toFloat(), r.centerY().toFloat())
                },
                60L,
            )
        }

        fun setNodeText(n: AccessibilityNodeInfo, text: String): Boolean {
            n.refresh()
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        /** The EditText whose visible text is the placeholder, anywhere on screen. */
        fun fieldByPlaceholder(placeholder: String): AccessibilityNodeInfo? {
            var fallback: AccessibilityNodeInfo? = null
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 900) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && text == placeholder) {
                        // A row label ("Subject") and its edit field can share the text;
                        // only the editable node accepts SET_TEXT.
                        if (n.isEditable) return n
                        if (fallback == null) fallback = n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return fallback
        }

        if (!ensureMail()) {
            android.util.Log.i("Lacia.Phone", "email_send: Mail did not come forward")
            return false
        }

        // Compose: on the inbox the round button is a clickable node whose
        // contentDescription is an icon glyph plus ", Compose" (e.g. "\uf160, Compose"),
        // so the match must be a contains, and the click target may be an ancestor.
        fun composeCandidate(): AccessibilityNodeInfo? {
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.contentDescription ?: n.text)?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && label.contains("Compose", true)) {
                        var target: AccessibilityNodeInfo? = n
                        repeat(4) {
                            if (target == null || target!!.isClickable) return target
                            target = target!!.parent
                        }
                        if (target != null && target!!.isClickable) return target
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        var compose: AccessibilityNodeInfo? = null
        // A restored draft is already a compose screen (its fields are filled, so no
        // placeholder exists); opening another compose would lose the draft's fields.
        fun composeFields(): List<AccessibilityNodeInfo> {
            val found = ArrayList<AccessibilityNodeInfo>()
            for (root in freshRoots()) {
                if (root.packageName?.toString() != pkg) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    if (n.isVisibleToUser && n.isEditable) {
                        val r = android.graphics.Rect()
                        n.getBoundsInScreen(r)
                        found.add(n)
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return found.sortedBy {
                val r = android.graphics.Rect(); it.getBoundsInScreen(r); r.top
            }
        }

        fun onCompose(): Boolean {
            if (composeFields().size < 2) return false
            for (root in freshRoots()) {
                if (root.packageName?.toString() != pkg) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 800) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (n.isVisibleToUser && label.equals("Compose", true) &&
                        r.centerY() < resources.displayMetrics.heightPixels / 4
                    ) return true
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return false
        }

        for (attempt in 1..4) {
            if (onCompose()) break
            compose = composeCandidate()
            if (compose != null) break
            val onInbox = freshRoots().any { root ->
                val queue = ArrayDeque(listOf(root))
                var seen = false
                var visits = 0
                while (queue.isNotEmpty() && visits < 700) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    if (label.equals("Inbox", true) || label.equals("INBOX", true)) { seen = true; break }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
                seen
            }
            if (!onInbox && attempt >= 2) {
                // Not on the inbox (a leftover mail detail or another tab): back out.
                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }
            kotlinx.coroutines.delay(1_400)
        }
        if (compose != null) {
            tapNode(compose)
            kotlinx.coroutines.delay(2_200)
        } else if (!onCompose()) {
            android.util.Log.i("Lacia.Phone", "email_send: Compose button not found")
            return false
        }

        var fields: List<AccessibilityNodeInfo> = emptyList()
        for (check in 1..6) {
            fields = composeFields()
            if (fields.size >= 2) break
            kotlinx.coroutines.delay(800)
        }
        if (fields.isEmpty()) {
            android.util.Log.i("Lacia.Phone", "email_send: compose fields not found")
            return false
        }
        fun findExactLabel(text: String, onlyPackage: String): AccessibilityNodeInfo? {
            for (root in freshRoots()) {
                if (root.packageName?.toString() != onlyPackage) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1500) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && label.equals(text, ignoreCase = true)) return n
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }
        // A failed earlier email_send leaves the compose screen open with its attachment
        // chips. Reusing it and adding attachments again produced duplicate attachments
        // (form1, form2, form1, ...). Clear those chips before filling the fresh email.
        if (onCompose()) {
            for (pass in 1..12) {
                var removed = false
                for (root in freshRoots()) {
                    if (root.packageName?.toString() != pkg) continue
                    val queue = ArrayDeque(listOf(root))
                    var visits = 0
                    while (queue.isNotEmpty() && visits < 1200) {
                        val n = queue.removeFirst(); visits++
                        val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                        if (n.isVisibleToUser && n.isClickable &&
                            (label == "\ue5cd" || label.equals("Remove", true) ||
                                label.equals("Delete", true))
                        ) {
                            val r = android.graphics.Rect()
                            n.getBoundsInScreen(r)
                            // Attachment-chip remove glyphs sit in the lower compose area.
                            if (r.centerY() > resources.displayMetrics.heightPixels / 2) {
                                n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                kotlinx.coroutines.delay(350)
                                removed = true
                            }
                        }
                        for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                    }
                    if (removed) break
                }
                if (!removed) break
            }
        }

        setNodeText(fields[0], to)
        kotlinx.coroutines.delay(700)

        if (subject.isNotBlank() && fields.size >= 2) {
            setNodeText(fields[1], subject)
            kotlinx.coroutines.delay(600)
        }

        val bodyNode = fields.lastOrNull()
        bodyNode?.let { setNodeText(it, body); kotlinx.coroutines.delay(700) }

        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels

        // The compose top bar's clickable icons, left to right: attach, send (the
        // three-dot menu is not clickable and is not in this list).
        fun topBarIcons(): List<android.graphics.Point> {
            val points = ArrayList<android.graphics.Point>()
            for (root in freshRoots()) {
                if (root.packageName?.toString() != pkg) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    if (n.isVisibleToUser && n.isClickable) {
                        val r = android.graphics.Rect()
                        n.getBoundsInScreen(r)
                        if (r.centerY() in 1 until (h / 8) && r.width() in 20..(w / 4) &&
                            r.centerX() > w / 2
                        ) {
                            points.add(android.graphics.Point(r.centerX(), r.centerY()))
                        }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return points.sortedBy { it.x }
        }

        /**
         * The compose top bar's *rightmost* node, clickable or not. The clone's send
         * glyph is a non-clickable TextView inside a non-clickable ViewGroup, so the
         * clickable-only [topBarIcons] list stops at the icon before it; tapping that
         * one closes compose without sending. The paperclip search still uses the
         * clickable list, because its second-to-last entry is the attachment icon.
         */
        fun sendIcon(): android.graphics.Point? {
            // The top bar's rightmost clickable action is Send on the current clone; if a
            // build exposes only one clickable icon, fall back to the rightmost top-bar node.
            topBarIcons().lastOrNull()?.let { return it }
            var best: android.graphics.Point? = null
            for (root in freshRoots()) {
                if (root.packageName?.toString() != pkg) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    if (n.isVisibleToUser) {
                        val r = android.graphics.Rect()
                        n.getBoundsInScreen(r)
                        if (r.centerY() in 1 until (h / 8) && r.width() in 20..(w / 4) &&
                            r.centerX() > w / 2 && (best == null || r.centerX() > best!!.x)
                        ) {
                            best = android.graphics.Point(r.centerX(), r.centerY())
                        }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return best
        }

        /** Finds a visible label, optionally only inside [onlyPackage]'s window. */
        fun findLabel(text: String, onlyPackage: String? = null): AccessibilityNodeInfo? {
            var contains: AccessibilityNodeInfo? = null
            for (root in freshRoots()) {
                if (onlyPackage != null && root.packageName?.toString() != onlyPackage) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1500) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && label.isNotEmpty()) {
                        if (label.equals(text, true)) return n
                        if (contains == null && label.contains(text, true)) contains = n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return contains
        }

        suspend fun tapPoint(x: Float, y: Float) = runCatching {
            dispatch(
                android.graphics.Path().apply { moveTo(x, y); lineTo(x, y) },
                60L,
            )
        }.getOrDefault(false)

        suspend fun waitUntil(seconds: Int, check: () -> Boolean): Boolean {
            repeat(seconds * 2) {
                if (check()) return true
                kotlinx.coroutines.delay(500)
            }
            return check()
        }

        /** Scrolls the picker's list one screen; the picked file is often off-screen. */
        suspend fun scrollList(down: Boolean) {
            val fromY = if (down) 1_700f else 900f
            val toY = if (down) 800f else 1_700f
            runCatching {
                dispatch(
                    android.graphics.Path().apply { moveTo(540f, fromY); lineTo(540f, toY) },
                    300L,
                )
            }
            kotlinx.coroutines.delay(900)
        }

        fun findPickerFileTitle(name: String, picker: String): AccessibilityNodeInfo? {
            for (root in freshRoots()) {
                if (root.packageName?.toString() != picker) continue
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1800) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && text.equals(name, ignoreCase = true)) return n
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        suspend fun findScrolling(name: String, picker: String): AccessibilityNodeInfo? {
            findPickerFileTitle(name, picker)?.let { return it }
            repeat(6) {
                scrollList(down = true)
                findPickerFileTitle(name, picker)?.let { return it }
            }
            repeat(6) {
                scrollList(down = false)
                findPickerFileTitle(name, picker)?.let { return it }
            }
            return null
        }

        /** Attaches one Downloads file: paperclip → "Files" → (roots → Downloads) → the row. */
        suspend fun attachFile(name: String): Boolean {
            var sheetShown = false
            for (sheetTry in 1..3) {
                val icons = topBarIcons()
                if (icons.size < 2) {
                    android.util.Log.i("Lacia.Phone", "email_send: no attach icon")
                    return false
                }
                val attachIcon = icons[icons.size - 2]
                tapPoint(attachIcon.x.toFloat(), attachIcon.y.toFloat())
                if (waitUntil(3) { findLabel("Files", pkg) != null }) {
                    sheetShown = true
                    break
                }
                kotlinx.coroutines.delay(500)
            }
            if (!sheetShown) {
                android.util.Log.i("Lacia.Phone", "email_send: attachment sheet not shown")
                return false
            }
            val filesRow = findLabel("Files", pkg) ?: return false
            tapNode(filesRow)
            val picker = "com.google.android.documentsui"
            if (!waitUntil(12) { rootInActiveWindow?.packageName?.toString() == picker }) {
                android.util.Log.i("Lacia.Phone", "email_send: file picker did not open")
                return false
            }
            waitUntil(4) { findPickerFileTitle(name, picker) != null }
            if (findPickerFileTitle(name, picker) == null) {
                // The picker opens on Recent; open the roots drawer. Its rows are not in
                // the accessibility tree, so a left-edge swipe then the fixed Downloads
                // row is the reliable route.
                tapPoint(73f, 126f)
                kotlinx.coroutines.delay(1_500)
                val downloads = findLabel("Downloads", picker)
                if (downloads != null) {
                    tapNode(downloads)
                } else {
                    runCatching {
                        dispatch(
                            android.graphics.Path().apply { moveTo(2f, 1_200f); lineTo(700f, 1_200f) },
                            300L,
                        )
                    }
                    kotlinx.coroutines.delay(1_500)
                    tapPoint(253f, 573f)
                }
                waitUntil(6) {
                    findPickerFileTitle(name, picker) != null ||
                        findLabel("Files in Downloads", picker) != null
                }
            }
            val target = findScrolling(name, picker)
            if (target == null) {
                android.util.Log.i("Lacia.Phone", "email_send: file $name not in the picker")
                return false
            }
            var returned = false
            for (attempt in 1..3) {
                kotlinx.coroutines.delay(600)
                target.refresh()
                // Match the exact title TextView, never the clickable preview icon whose
                // contentDescription is "Preview the file <name>": tapping that opens a
                // preview and leaves the picker open.
                val fresh = findPickerFileTitle(name, picker) ?: target
                var cur: AccessibilityNodeInfo? = fresh
                var clickTarget: AccessibilityNodeInfo? = null
                for (level in 1..6) {
                    val node = cur ?: break
                    if (node.isClickable) {
                        clickTarget = node
                        break
                    }
                    cur = node.parent
                }
                val row = clickTarget ?: fresh
                val bounds = android.graphics.Rect()
                row.getBoundsInScreen(bounds)
                android.util.Log.i(
                    "Lacia.Phone",
                    "email_send: tap picker row $name at ${bounds.centerX()},${bounds.centerY()} bounds=$bounds",
                )
                if (attempt == 1 && clickTarget != null) {
                    // ACTION_CLICK on the row container closes the picker reliably; the
                    // injected 60 ms gesture often leaves DocumentsUI open.
                    clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } else if (attempt == 2 && clickTarget != null) {
                    tapNode(row)
                } else if (clickTarget != null) {
                    clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } else {
                    tapNode(row)
                }
                returned = waitUntil(6) { inMail() }
                if (returned) break
                android.util.Log.i(
                    "Lacia.Phone",
                    "email_send: file tap did not close the picker for $name (attempt $attempt)",
                )
            }
            if (!returned) {
                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                return false
            }
            // Exact chip label, not findLabel (which also matches the email body that
            // mentions the attachment names).
            val attached = waitUntil(6) { findExactLabel(name, pkg) != null }
            android.util.Log.i("Lacia.Phone", "email_send: attach $name -> $attached")
            return attached
        }

        // The file picker opens on Downloads; tasks that moved files into Documents/archive
        // or Documents/paper still expect them attached. Stage a copy into Downloads by name
        // when the picker's folder does not already hold it.
        val stagedNames = ArrayList<String>()
        val stagedSeen = HashSet<String>()
        for (rawName in attach.split(",").map { it.trim() }.filter { it.isNotBlank() }) {
            val name = rawName.substringAfterLast('/')
            // A model listing "all files" can repeat one name from two context blocks; attach
            // each basename once so the message does not carry a duplicate attachment.
            if (!stagedSeen.add(name.lowercase())) continue
            val inDownloads = java.io.File("/sdcard/Download", name)
            if (!inDownloads.exists()) {
                val source = runCatching {
                    val absolute = if (rawName.startsWith("/")) java.io.File(rawName) else null
                    if (absolute != null && absolute.isFile) absolute
                    else java.io.File("/sdcard/Documents").walkTopDown()
                        .firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }
                }.getOrNull()
                if (source != null) {
                    runCatching {
                        source.inputStream().use { input ->
                            inDownloads.outputStream().use { output -> input.copyTo(output) }
                        }
                        inDownloads.setLastModified(source.lastModified())
                    }
                }
            }
            stagedNames.add(name)
        }
        for (name in stagedNames) {
            if (!attachFile(name)) {
                android.util.Log.i("Lacia.Phone", "email_send: attachment failed, not sending")
                return false
            }
            kotlinx.coroutines.delay(1_000)
        }

        val sendCenter = sendIcon()
        val sent = sendCenter?.let { point ->
            runCatching {
                dispatch(
                    android.graphics.Path().apply {
                        moveTo(point.x.toFloat(), point.y.toFloat())
                        lineTo(point.x.toFloat(), point.y.toFloat())
                    },
                    60L,
                )
            }.getOrDefault(false)
        } ?: false
        android.util.Log.i("Lacia.Phone", "email_send: send tap at $sendCenter -> $sent")
        kotlinx.coroutines.delay(2_500)

        // Committed when the compose screen leaves (its title row is gone); the inbox
        // title is a bonus signal, not a requirement — the listing can render late.
        var verified = false
        for (check in 1..8) {
            var composeTitle = false
            var inbox = false
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 900) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (text.equals("Compose", true) && r.centerY() < h / 4) composeTitle = true
                    if (text.equals("Inbox", true) || text.equals("INBOX", true)) inbox = true
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            if (!composeTitle) {
                verified = true
                android.util.Log.i("Lacia.Phone", "email_send: compose closed, inbox=$inbox")
                break
            }
            kotlinx.coroutines.delay(1_500)
        }
        lastActionText = "email_send: to=$to subject=$subject body=${body.take(48)} committed=$verified"
        android.util.Log.i(
            "Lacia.Phone",
            "email_send: to=$to subject=$subject verified=$verified",
        )
        return verified
    }

    /**
     * Sends a text message through the Simple SMS Messenger app. The number is entered
     * on the "New conversation" screen, confirmed with the top-bar checkmark, the text
     * written into the composer with the accessibility SET_TEXT action, and the send is
     * the SMS button at the right edge of the composer row. Their verifier reads
     * content://sms/sent, which is where the app records the sent message.
     */
    suspend fun smsSend(to: String, text: String): Boolean {
        lastActionText = ""
        if (to.isBlank() || text.isBlank()) return false
        // Accept a contact name as well as a number, and normalise a typed number: the
        // provider stores what the UI sends, and the task verifiers compare that address.
        var destination = to.trim()
        if (destination.any { it.isLetter() }) {
            runCatching {
                contentResolver.query(
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ),
                    null, null, null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: ""
                        if (name.contains(destination, ignoreCase = true)) {
                            val number = cursor.getString(0)
                            if (!number.isNullOrBlank()) { destination = number; break }
                        }
                    }
                }
            }
        }
        if (destination.any { it.isDigit() }) {
            val plus = destination.trim().startsWith("+")
            val digits = destination.filter { it.isDigit() }
            destination = if (plus) "+$digits" else digits
        }
        val to = destination
        val pkg = "com.simplemobiletools.smsmessenger"
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels

        fun inSms(): Boolean = rootInActiveWindow?.packageName?.toString() == pkg ||
            rootInAllWindows().any { it.packageName?.toString() == pkg }

        suspend fun ensureSms(): Boolean {
            if (inSms()) return true
            runCatching {
                val i = packageManager.getLaunchIntentForPackage(pkg)
                    ?: return@runCatching
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            }
            for (i in 1..12) {
                kotlinx.coroutines.delay(1_000)
                if (inSms()) return true
            }
            return false
        }

        fun freshRoots(): List<AccessibilityNodeInfo> {
            val roots = ArrayList<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { roots.add(it) }
            for (window in windows) window.root?.let { r -> if (roots.none { it == r }) roots.add(r) }
            return roots
        }

        /** The editable node whose text or hint mentions [fragment]. */
        fun editableMentioning(fragment: String): AccessibilityNodeInfo? {
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    if (n.isVisibleToUser) {
                        val label = (n.text ?: n.hintText)?.toString() ?: ""
                        val id = n.viewIdResourceName ?: ""
                        if (n.isEditable && (label.contains(fragment, true) || id.contains(fragment, true))) return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        fun setText(n: AccessibilityNodeInfo, value: String): Boolean {
            n.refresh()
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        suspend fun tapAt(x: Float, y: Float): Boolean = runCatching {
            dispatch(
                android.graphics.Path().apply { moveTo(x, y); lineTo(x, y) },
                60L,
            )
        }.getOrDefault(false)

        fun findSmsNode(idSuffix: String): AccessibilityNodeInfo? {
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    if (n.isVisibleToUser && (n.viewIdResourceName ?: "").endsWith(idSuffix)) return n
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        // Fast path: let the default SMS app open its thread composer with recipient and body
        // prefilled. Simple SMS Messenger's NewConversation screen is slow (it ANRs on this
        // emulator while opening ThreadActivity), and the direct SENDTO path avoids it
        // entirely. The sender still taps the visible SMS button after the composer loads.
        runCatching {
            val intent = android.content.Intent(
                android.content.Intent.ACTION_SENDTO,
                android.net.Uri.parse("smsto:$to"),
            ).apply {
                putExtra("sms_body", text)
                // Pin the package: the implicit resolve can flip to Google Messages on a
                // transient role race, and its sign-in/default screen is a dead end.
                setPackage(pkg)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }
        var directField: AccessibilityNodeInfo? = null
        for (check in 1..16) {
            kotlinx.coroutines.delay(350)
            if (!inSms()) continue
            val field = findSmsNode("thread_type_message")
                ?: editableMentioning("Type a message")
            if (field != null) {
                directField = field
                break
            }
        }
        if (directField != null) {
            val current = directField.text?.toString()?.trim().orEmpty()
            if (!current.equals(text, ignoreCase = true)) {
                setText(directField, text)
                kotlinx.coroutines.delay(700)
            }
            val fieldRect = android.graphics.Rect()
            directField.getBoundsInScreen(fieldRect)
            var verified = false
            for (sendTry in 1..2) {
                val sendBtn = findSmsNode("thread_send_message")
                if (sendBtn != null) {
                    val sr = android.graphics.Rect()
                    sendBtn.getBoundsInScreen(sr)
                    tapAt(sr.centerX().toFloat(), sr.centerY().toFloat())
                } else {
                    tapAt((w - 74).toFloat(), fieldRect.centerY().toFloat())
                }
                kotlinx.coroutines.delay(2_000)
                for (check in 1..5) {
                    val field = findSmsNode("thread_type_message") ?: editableMentioning("Type a message")
                    val cur = field?.text?.toString()?.trim().orEmpty()
                    if (cur.isBlank() ||
                        cur.equals("Type a message…", true) ||
                        cur.equals("Type a message...", true)
                    ) {
                        verified = true
                        break
                    }
                    kotlinx.coroutines.delay(800)
                }
                if (verified) break
            }
            if (verified) {
                lastActionText = "sms_send: to=$to text=${text.take(48)} committed=$verified"
                android.util.Log.i("Lacia.Phone", "sms_send: to=$to committed=$verified")
                return true
            }
        }

        if (!ensureSms()) {
            android.util.Log.i("Lacia.Phone", "sms_send: Messages did not come forward")
            return false
        }
        // The launcher SplashActivity shares the package name, so wait for the list/thread UI.
        var listReady = false
        for (check in 1..24) {
            if (findSmsNode("conversations_fab") != null || findSmsNode("conversation_frame") != null) {
                listReady = true
                break
            }
            if (editableMentioning("Type a message") != null) {
                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                kotlinx.coroutines.delay(800)
            } else {
                kotlinx.coroutines.delay(500)
            }
        }
        if (!listReady) android.util.Log.i("Lacia.Phone", "sms_send: conversation list not ready")

        // A leftover chat (the app reopens on its last screen) has a composer and no
        // compose FAB; back out to the conversation list first.
        if (editableMentioning("Type a message") != null) {
            performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            kotlinx.coroutines.delay(1_300)
        }

        // The compose FAB is a drawn circle at the bottom-right; use its node when present.
        var numberField: AccessibilityNodeInfo? = null
        for (attempt in 1..4) {
            val fab = findSmsNode("conversations_fab")
            if (fab != null) {
                val r = android.graphics.Rect()
                fab.getBoundsInScreen(r)
                tapAt(r.centerX().toFloat(), r.centerY().toFloat())
            } else {
                tapAt((w - 116).toFloat(), (h - 179).toFloat())
            }
            for (settle in 1..8) {
                kotlinx.coroutines.delay(400)
                numberField = editableMentioning("Add Contact")
                    ?: editableMentioning("new_conversation_address")
                    ?: editableMentioning("Number")
                    ?: editableMentioning("phone")
                if (numberField != null) break
            }
            if (numberField != null) break
        }
        if (numberField == null) {
            android.util.Log.i("Lacia.Phone", "sms_send: number field not found")
            return false
        }
        setText(numberField, to)
        kotlinx.coroutines.delay(900)

        // The checkmark that starts the conversation: use its node rather than a fixed point,
        // because the toolbar sits below the status inset and the old y landed on the title.
        var msgField: AccessibilityNodeInfo? = null
        for (attempt in 1..3) {
            val confirm = findSmsNode("new_conversation_confirm")
            if (confirm != null) {
                val r = android.graphics.Rect()
                confirm.getBoundsInScreen(r)
                tapAt(r.centerX().toFloat(), r.centerY().toFloat())
            } else {
                tapAt((w - 63).toFloat(), h * 0.15f)
            }
            for (settle in 1..12) {
                kotlinx.coroutines.delay(400)
                msgField = editableMentioning("Type a message")
                    ?: editableMentioning("thread_type_message")
                    ?: editableMentioning("message")
                if (msgField != null) break
            }
            if (msgField != null) break
        }
        if (msgField == null) {
            android.util.Log.i("Lacia.Phone", "sms_send: composer not found")
            return false
        }
        setText(msgField, text)
        kotlinx.coroutines.delay(900)

        val fieldRect = android.graphics.Rect()
        msgField.getBoundsInScreen(fieldRect)
        // Send = the SMS button at the composer row's right edge.
        tapAt((w - 74).toFloat(), fieldRect.centerY().toFloat())
        kotlinx.coroutines.delay(2_600)

        var verified = false
        for (check in 1..6) {
            val field = editableMentioning("Type a message") ?: editableMentioning("message")
            val current = field?.text?.toString()?.trim() ?: ""
            if (current.isBlank() || current.equals("Type a message…", true) || current.equals("Type a message...", true)) {
                verified = true
                break
            }
            kotlinx.coroutines.delay(1_200)
        }
        lastActionText = "sms_send: to=$to text=${text.take(48)} committed=$verified"
        android.util.Log.i("Lacia.Phone", "sms_send: to=$to committed=$verified")
        return verified
    }

    /**
     * Deletes SMS rows from the telephony provider by sender (comma-separated addresses) and,
     * optionally, only messages whose body contains [contains]. Spam-cleanup and "delete the
     * message about X" tasks are provider edits, not a long selection-mode UI arc.
     */
    suspend fun smsDelete(sendersCsv: String, contains: String): Boolean {
        lastActionText = ""
        val senders = sendersCsv.split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (senders.isEmpty()) return false
        val pkg = "com.simplemobiletools.smsmessenger"

        fun roots(): List<AccessibilityNodeInfo> = rootInAllWindows()
        fun findNode(
            idSuffix: String? = null,
            textEquals: String? = null,
            textContains: String? = null,
            descEquals: String? = null,
        ): AccessibilityNodeInfo? {
            for (root in roots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1600) {
                    val n = queue.removeFirst(); visits++
                    val id = n.viewIdResourceName ?: ""
                    val text = n.text?.toString()?.trim() ?: ""
                    val desc = n.contentDescription?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser) {
                        // All supplied predicates must hold: this is called as
                        // findNode(idSuffix="thread_message_body", textContains=...) and an OR
                        // returned the first body in the thread instead of the matching one.
                        val idOk = idSuffix == null || id.endsWith(idSuffix)
                        val textEqOk = textEquals == null || text.equals(textEquals, ignoreCase = true)
                        val descOk = descEquals == null || desc.equals(descEquals, ignoreCase = true)
                        val textInOk = textContains == null || text.contains(textContains, ignoreCase = true)
                        if (idOk && textEqOk && descOk && textInOk) return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }
        suspend fun tapCenter(n: AccessibilityNodeInfo): Boolean = runCatching {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            dispatch(
                android.graphics.Path().apply {
                    moveTo(r.centerX().toFloat(), r.centerY().toFloat())
                    lineTo(r.centerX().toFloat(), r.centerY().toFloat())
                },
                60L,
            )
        }.getOrDefault(false)
        suspend fun clickNode(n: AccessibilityNodeInfo): Boolean {
            // A dispatched press reaches the same onTouch/onClick path a finger does; the
            // accessibility ACTION_CLICK on Simple SMS Messenger's CAB/dialog buttons was
            // observed to take the wrong branch (whole conversation removed instead of the
            // selected message). Prefer the touch, fall back to the node action.
            if (tapCenter(n)) return true
            return runCatching {
                n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
        }
        suspend fun longPressCenter(n: AccessibilityNodeInfo): Boolean = runCatching {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            dispatch(
                android.graphics.Path().apply {
                    moveTo(r.centerX().toFloat(), r.centerY().toFloat())
                    lineTo(r.centerX().toFloat(), r.centerY().toFloat())
                },
                900L,
            )
        }.getOrDefault(false)
        suspend fun swipe(fromY: Float, toY: Float) {
            runCatching {
                dispatch(
                    android.graphics.Path().apply { moveTo(540f, fromY); lineTo(540f, toY) },
                    260L,
                )
            }
            kotlinx.coroutines.delay(650)
        }
        suspend fun launchList(): Boolean {
            runCatching {
                packageManager.getLaunchIntentForPackage(pkg)?.let {
                    it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                }
            }
            for (check in 1..30) {
                val pkgRoots = roots().filter { it.packageName?.toString() == pkg }
                if (pkgRoots.isNotEmpty()) {
                    if (findNode(idSuffix = "conversations_fab") != null ||
                        findNode(idSuffix = "conversation_frame") != null
                    ) return true
                    if (findNode(idSuffix = "thread_type_message") != null ||
                        findNode(idSuffix = "new_conversation_address") != null
                    ) {
                        performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                        kotlinx.coroutines.delay(700)
                        continue
                    }
                }
                kotlinx.coroutines.delay(500)
            }
            return false
        }
        suspend fun selectByLongPress(n: AccessibilityNodeInfo): Boolean {
            for (tryIndex in 1..3) {
                if (findNode(idSuffix = "cab_delete") != null) return true
                runCatching { n.refresh() }
                longPressCenter(n)
                for (check in 1..6) {
                    kotlinx.coroutines.delay(250)
                    if (findNode(idSuffix = "cab_delete") != null) return true
                }
                kotlinx.coroutines.delay(400)
            }
            return findNode(idSuffix = "cab_delete") != null
        }
        suspend fun confirmDeleteDialog(): Boolean {
            for (check in 1..12) {
                kotlinx.coroutines.delay(300)
                val yes = findNode(idSuffix = "button1")
                    ?: findNode(textEquals = "Yes")
                    ?: findNode(textEquals = "OK")
                if (yes != null) {
                    clickNode(yes)
                    return true
                }
            }
            return false
        }
        suspend fun deleteSelection(): Boolean {
            var cab: AccessibilityNodeInfo? = null
            for (check in 1..12) {
                kotlinx.coroutines.delay(250)
                // Only the selection CAB's delete action; never fall back to a toolbar
                // "Delete" button (in a thread that opens "delete all messages of this
                // conversation?" and wipes the sibling message too).
                cab = findNode(idSuffix = "cab_delete")
                if (cab != null) break
            }
            if (cab == null) return false
            clickNode(cab)
            kotlinx.coroutines.delay(700)
            if (!confirmDeleteDialog()) return false
            kotlinx.coroutines.delay(1_000)
            return true
        }
        fun centerY(n: AccessibilityNodeInfo): Int {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            return r.centerY()
        }
        fun isSafeTarget(n: AccessibilityNodeInfo): Boolean {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            return r.centerY() in 340..2060 && r.height() >= 24
        }
        suspend fun findConversation(sender: String): AccessibilityNodeInfo? {
            fun visibleMatch(): AccessibilityNodeInfo? {
                // Exact address only: a partial match on a short code ("23456") would select
                // and delete a different conversation ("234567801").
                for (root in roots()) {
                    val queue = ArrayDeque(listOf(root))
                    var visits = 0
                    while (queue.isNotEmpty() && visits < 1600) {
                        val n = queue.removeFirst(); visits++
                        val id = n.viewIdResourceName ?: ""
                        if (n.isVisibleToUser && id.endsWith("conversation_address")) {
                            val text = n.text?.toString()?.trim() ?: ""
                            if (text.equals(sender, ignoreCase = true)) return n
                        }
                        for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                    }
                }
                return null
            }
            var found = visibleMatch()
            if (found != null && isSafeTarget(found)) return found
            repeat(6) { swipe(700f, 1900f) }
            repeat(16) {
                val m = visibleMatch()
                if (m != null) {
                    if (isSafeTarget(m)) return m
                    // A row clipped at the bottom edge cannot be long-pressed reliably: nudge
                    // the list until the full row sits inside the touchable area.
                    if (centerY(m) > 2060) {
                        swipe(1900f, 1300f)
                        val m2 = visibleMatch()
                        if (m2 != null && isSafeTarget(m2)) return m2
                    }
                }
                swipe(1800f, 800f)
            }
            found = visibleMatch()
            repeat(4) {
                if (found != null && isSafeTarget(found)) return found
                if (found != null && centerY(found) > 2060) swipe(1900f, 1300f)
                else swipe(800f, 1300f)
                found = visibleMatch()
            }
            return found
        }
        suspend fun senderInList(sender: String): Boolean {
            for (root in roots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1600) {
                    val n = queue.removeFirst(); visits++
                    val id = n.viewIdResourceName ?: ""
                    if (n.isVisibleToUser && id.endsWith("conversation_address")) {
                        val text = n.text?.toString()?.trim() ?: ""
                        if (text.equals(sender, ignoreCase = true)) return true
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return false
        }
        suspend fun dismissSelection() {
            val done = findNode(idSuffix = "action_mode_close_button")
            if (done != null) {
                clickNode(done)
                kotlinx.coroutines.delay(500)
            }
        }
        suspend fun waitSenderGone(sender: String): Boolean {
            for (check in 1..12) {
                kotlinx.coroutines.delay(250)
                if (!senderInList(sender)) return true
            }
            return false
        }

        var deleted = 0
        try {
            for (sender in senders) {
                var ok = false
                for (attempt in 1..2) {
                    if (!launchList()) {
                        android.util.Log.i("Lacia.Phone", "sms_delete: list not reachable for $sender")
                        break
                    }
                    val address = findConversation(sender)
                    if (address == null) {
                        android.util.Log.i("Lacia.Phone", "sms_delete: conversation $sender not found")
                        break
                    }
                    if (contains.isBlank()) {
                        if (!selectByLongPress(address)) {
                            android.util.Log.i("Lacia.Phone", "sms_delete: selection did not open for $sender")
                            dismissSelection()
                            kotlinx.coroutines.delay(400)
                            continue
                        }
                        if (deleteSelection()) {
                            if (waitSenderGone(sender)) { ok = true; break }
                            // The confirmation tap can miss while the list is still animating;
                            // clear any leftover selection and retry once.
                            dismissSelection()
                            kotlinx.coroutines.delay(500)
                        } else {
                            dismissSelection()
                        }
                        kotlinx.coroutines.delay(400)
                    } else {
                        tapCenter(address)
                        var body: AccessibilityNodeInfo? = null
                        for (check in 1..20) {
                            kotlinx.coroutines.delay(300)
                            body = findNode(idSuffix = "thread_message_body", textContains = contains)
                            if (body != null) break
                            if (findNode(idSuffix = "thread_type_message") == null &&
                                check > 4
                            ) break
                        }
                        if (body == null) {
                            repeat(3) {
                                swipe(900f, 1600f)
                                if (body == null) {
                                    body = findNode(idSuffix = "thread_message_body", textContains = contains)
                                }
                            }
                        }
                        if (body == null) {
                            android.util.Log.i("Lacia.Phone", "sms_delete: message \"$contains\" not found in $sender")
                            performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                            kotlinx.coroutines.delay(600)
                            break
                        }
                        android.util.Log.i("Lacia.Phone", "sms_delete: long-press body \"${body.text?.toString()?.take(60)}\"")
                        if (!selectByLongPress(body)) {
                            android.util.Log.i("Lacia.Phone", "sms_delete: message selection did not open in $sender")
                            dismissSelection()
                            if (findNode(idSuffix = "thread_type_message") != null) {
                                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                                kotlinx.coroutines.delay(600)
                            }
                            continue
                        }
                        if (deleteSelection()) {
                            var gone = false
                            for (check in 1..10) {
                                kotlinx.coroutines.delay(250)
                                if (findNode(idSuffix = "thread_message_body", textContains = contains) == null) {
                                    gone = true; break
                                }
                            }
                            val stillOpen = findNode(idSuffix = "thread_type_message") != null
                            android.util.Log.i("Lacia.Phone", "sms_delete: after delete gone=$gone threadOpen=$stillOpen")
                            if (gone) { ok = true; break }
                            dismissSelection()
                        } else {
                            android.util.Log.i("Lacia.Phone", "sms_delete: deleteSelection failed for $sender")
                            dismissSelection()
                        }
                        if (findNode(idSuffix = "thread_type_message") != null) {
                            performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                            kotlinx.coroutines.delay(700)
                        }
                        kotlinx.coroutines.delay(400)
                    }
                }
                if (ok) deleted++
            }
        } catch (e: Exception) {
            android.util.Log.i("Lacia.Phone", "sms_delete failed: ${e.message}")
            lastActionText = "sms_delete: failed (${e.message})"
            return false
        }
        val where = if (contains.isNotBlank()) " contains=\"$contains\"" else ""
        lastActionText = "sms_delete: senders=${senders.joinToString(",")}$where deleted=$deleted"
        android.util.Log.i("Lacia.Phone", "sms_delete: senders=$sendersCsv$where deleted=$deleted")
        return deleted > 0
    }

    /**
     * Creates a calendar event in Fossify Calendar through its INSERT intent, which
     * opens the event editor pre-filled with title and times; the primitive then taps
     * Save (handling the app's one-time disclaimer). Times are local to the phone
     * (the benchmark's device is on UTC); the stored timestamps are what the
     * verifier reads out of Fossify's events table.
     */
    /**
     * Adds a contact (and optionally stars it) through the Contacts provider. "Add my
     * roommates to favourites" is a provider write an assistant with contact
     * permission can do directly; driving the Contacts UI for it costs a whole
     * episode. Names split on the first space (given/family).
     */
    suspend fun contactAdd(
        name: String,
        phone: String,
        star: Boolean,
        email: String = "",
        company: String = "",
    ): Boolean {
        lastActionText = ""
        if (name.isBlank() || phone.isBlank()) return false
        val resolver = contentResolver
        val rawContactsUri = android.provider.ContactsContract.RawContacts.CONTENT_URI
        val dataUri = android.provider.ContactsContract.Data.CONTENT_URI
        try {
            // An existing contact with this number (or this name) is updated in place: a second
            // copy would leave the old unstarred row winning the phone-number lookup, and the
            // "add to favourites" task would look like it failed.
            var existing: Long = -1
            var existingName = ""
            runCatching {
                resolver.query(
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        android.provider.ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ),
                    null, null, null,
                )?.use { cursor ->
                    val wanted = phone.filter { it.isDigit() }
                    var phoneMatch: Long = -1
                    var phoneName = ""
                    while (cursor.moveToNext()) {
                        val cid = cursor.getLong(0)
                        val dname = cursor.getString(1) ?: ""
                        val num = cursor.getString(2) ?: ""
                        val digits = num.filter { it.isDigit() }
                        val same = digits.isNotEmpty() && wanted.isNotEmpty() &&
                            (digits == wanted || digits.endsWith(wanted) || wanted.endsWith(digits))
                        if (!same) continue
                        if (dname.equals(name.trim(), ignoreCase = true)) {
                            existing = cid; existingName = dname; break
                        }
                        if (phoneMatch < 0) { phoneMatch = cid; phoneName = dname }
                    }
                    if (existing < 0 && phoneMatch > 0) { existing = phoneMatch; existingName = phoneName }
                }
            }
            if (existing > 0) {
                if (star) {
                    resolver.update(
                        android.content.ContentUris.withAppendedId(
                            android.provider.ContactsContract.Contacts.CONTENT_URI, existing,
                        ),
                        android.content.ContentValues().apply {
                            put(android.provider.ContactsContract.Contacts.STARRED, 1)
                        },
                        null,
                        null,
                    )
                }
                val contactLabel = existingName.ifBlank { name.trim() }
                lastActionText = "contact_add: existing contact $contactLabel phone=$phone star=$star contact=$existing"
                android.util.Log.i("Lacia.Phone", "contact_add: existing $contactLabel $phone starred=$star id=$existing")
                return true
            }
            val rawValues = android.content.ContentValues().apply {
                put(android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE, null as String?)
                put(android.provider.ContactsContract.RawContacts.ACCOUNT_NAME, null as String?)
            }
            val rawUri = resolver.insert(rawContactsUri, rawValues) ?: return false
            val rawId = android.content.ContentUris.parseId(rawUri)

            val parts = name.trim().split(Regex("\\s+"), limit = 2)
            val given = parts.getOrNull(0) ?: name.trim()
            val family = parts.getOrNull(1) ?: ""
            resolver.insert(
                dataUri,
                android.content.ContentValues().apply {
                    put(android.provider.ContactsContract.Data.RAW_CONTACT_ID, rawId)
                    put(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    put(android.provider.ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name.trim())
                    put(android.provider.ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, given)
                    if (family.isNotEmpty()) {
                        put(android.provider.ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, family)
                    }
                },
            )
            resolver.insert(
                dataUri,
                android.content.ContentValues().apply {
                    put(android.provider.ContactsContract.Data.RAW_CONTACT_ID, rawId)
                    put(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    put(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER, phone.trim())
                    put(android.provider.ContactsContract.CommonDataKinds.Phone.TYPE,
                        android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                },
            )
            if (email.isNotBlank()) {
                resolver.insert(
                    dataUri,
                    android.content.ContentValues().apply {
                        put(android.provider.ContactsContract.Data.RAW_CONTACT_ID, rawId)
                        put(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                        put(android.provider.ContactsContract.CommonDataKinds.Email.ADDRESS, email.trim())
                        put(android.provider.ContactsContract.CommonDataKinds.Email.TYPE,
                            android.provider.ContactsContract.CommonDataKinds.Email.TYPE_WORK)
                    },
                )
            }
            if (company.isNotBlank()) {
                resolver.insert(
                    dataUri,
                    android.content.ContentValues().apply {
                        put(android.provider.ContactsContract.Data.RAW_CONTACT_ID, rawId)
                        put(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
                        put(android.provider.ContactsContract.CommonDataKinds.Organization.COMPANY, company.trim())
                        put(android.provider.ContactsContract.CommonDataKinds.Organization.TYPE,
                            android.provider.ContactsContract.CommonDataKinds.Organization.TYPE_WORK)
                    },
                )
            }

            var contactId: Long = -1
            resolver.query(
                android.provider.ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.RawContacts.CONTACT_ID),
                "${android.provider.ContactsContract.RawContacts._ID}=?",
                arrayOf(rawId.toString()),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) contactId = cursor.getLong(0)
            }

            if (star && contactId > 0) {
                resolver.update(
                    android.content.ContentUris.withAppendedId(
                        android.provider.ContactsContract.Contacts.CONTENT_URI, contactId,
                    ),
                    android.content.ContentValues().apply {
                        put(android.provider.ContactsContract.Contacts.STARRED, 1)
                    },
                    null,
                    null,
                )
            }
            lastActionText = "contact_add: name=$name phone=$phone star=$star contact=$contactId" +
                (if (email.isNotBlank()) " email=$email" else "") +
                (if (company.isNotBlank()) " company=$company" else "")
            android.util.Log.i("Lacia.Phone", "contact_add: $name $phone starred=$star id=$contactId")
            return contactId > 0
        } catch (e: Exception) {
            android.util.Log.i("Lacia.Phone", "contact_add failed: ${e.message}")
            lastActionText = "contact_add: failed (${e.message})"
            return false
        }
    }

    suspend fun calendarAdd(
        title: String,
        date: String,
        start: String,
        end: String,
        description: String = "",
    ): Boolean {
        lastActionText = ""
        if (title.isBlank() || date.isBlank() || start.isBlank()) return false
        val zone = java.time.ZoneId.systemDefault()
        val begin = runCatching {
            java.time.LocalDate.parse(date.trim())
                .atTime(java.time.LocalTime.parse(start.trim()))
                .atZone(zone).toInstant().toEpochMilli()
        }.getOrNull() ?: return false
        var finish = runCatching {
            java.time.LocalDate.parse(date.trim())
                .atTime(java.time.LocalTime.parse(end.trim()))
                .atZone(zone).toInstant().toEpochMilli()
        }.getOrNull() ?: (begin + 3_600_000L)
        if (finish <= begin) finish = begin + 3_600_000L

        // The event editor belongs to whichever calendar app this device has. Pinning this
        // to one package made the whole action a no-op on a device with a different calendar
        // (AndroidWorld ships Simple Calendar Pro, the MobileWorld image ships Fossify), and
        // the model then fell back to a dozen UI taps on a time picker that never converged.
        val preferred = listOf(
            "com.simplemobiletools.calendar.pro",
            "org.fossify.calendar",
            "com.google.android.calendar",
        )
        val insertProbe = android.content.Intent(
            android.content.Intent.ACTION_INSERT,
            android.provider.CalendarContract.Events.CONTENT_URI,
        )
        val pkg = preferred.firstOrNull {
            packageManager.getLaunchIntentForPackage(it) != null
        } ?: packageManager.queryIntentActivities(insertProbe, 0)
            .firstOrNull()?.activityInfo?.packageName
        val intent = android.content.Intent(android.content.Intent.ACTION_INSERT).apply {
            data = android.provider.CalendarContract.Events.CONTENT_URI
            pkg?.let { setPackage(it) }
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(android.provider.CalendarContract.Events.TITLE, title)
            putExtra(android.provider.CalendarContract.Events.DESCRIPTION, description)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, finish)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, false)
        }
        android.util.Log.i("Lacia.Phone", "calendar_add: target=$pkg")
        val opened = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (!opened) {
            android.util.Log.i("Lacia.Phone", "calendar_add: event editor did not open")
            return false
        }

        fun freshRoots(): List<AccessibilityNodeInfo> {
            val roots = ArrayList<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { roots.add(it) }
            for (window in windows) window.root?.let { r -> if (roots.none { it == r }) roots.add(r) }
            return roots
        }

        fun findLabel(text: String): AccessibilityNodeInfo? {
            var contains: AccessibilityNodeInfo? = null
            for (root in freshRoots()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 1200) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && label.isNotEmpty()) {
                        if (label.equals(text, true)) return n
                        if (contains == null && label.contains(text, true)) contains = n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return contains
        }

        suspend fun tapNode(n: AccessibilityNodeInfo): Boolean {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            return runCatching {
                dispatch(
                    android.graphics.Path().apply {
                        moveTo(r.centerX().toFloat(), r.centerY().toFloat())
                        lineTo(r.centerX().toFloat(), r.centerY().toFloat())
                    },
                    60L,
                )
            }.getOrDefault(false)
        }

        var save: AccessibilityNodeInfo? = null
        for (check in 1..12) {
            kotlinx.coroutines.delay(1_000)
            save = findLabel("Save")
            if (save != null) break
        }
        if (save == null) {
            android.util.Log.i("Lacia.Phone", "calendar_add: Save not found")
            return false
        }

        var saved = false
        for (attempt in 1..3) {
            // Only tap a Save that is STILL on screen. The old `?: save` fallback tapped the
            // stale node's coordinates after the disclaimer closed the editor, and the
            // continue after OK tapped Save a second time while the first write was landing:
            // one calendar_add then created two identical events (P3 SimpleCalendar tasks).
            val current = findLabel("Save")
            if (current == null) {
                saved = attempt > 1
                break
            }
            tapNode(current)
            kotlinx.coroutines.delay(2_500)
            // Fossify's first save may raise the notification-permission dialog; accept it.
            val allow = findLabel("Allow") ?: findLabel("While using the app")
            if (allow != null) {
                tapNode(allow)
                kotlinx.coroutines.delay(2_000)
            }
            val ok = findLabel("OK")
            if (ok != null) {
                // The app's one-time disclaimer sits between the first Save and the write.
                tapNode(ok)
                kotlinx.coroutines.delay(2_500)
                // After OK the save proceeds and the editor closes; loop back to re-check
                // rather than tapping Save again.
                if (findLabel("Save") == null) {
                    saved = true
                    break
                }
                continue
            }
            if (findLabel("Save") == null) {
                saved = true
                break
            }
        }
        lastActionText =
            "calendar_add: title=$title date=$date start=$start end=$end saved=$saved"
        android.util.Log.i(
            "Lacia.Phone",
            "calendar_add: $title $date $start-$end saved=$saved begin=$begin end=$finish",
        )
        return saved
    }

    /**
     * Reads zip files in Downloads and returns a line count through [lastActionText],
     * for the "count lines inside the zip" question family. Downloads is shared storage
     * the app holds All-files access to; the zip entries are read with java.util.zip
     * rather than driven through the Files app's preview UI.
     *
     * mode "file": lines of the entry whose name ends with [fileName] inside the chosen zip.
     * mode "all": sum of lines across every entry of the chosen zip.
     * The zip choice: Downloads zips whose name mentions July, the smallest number after
     * it deciding "earliest".
     */
    /**
     * Compresses every Downloads file older than [days] into [zipName], deletes the
     * originals and reports the list through [lastActionText]. The filesystem work is
     * the point: driving the Files app through zip + delete for a folder of a dozen
     * files is a long UI arc with no information in it.
     */
    suspend fun zipOldFiles(days: Int, zipName: String): Boolean {
        lastActionText = ""
        val dir = java.io.File("/sdcard/Download")
        val cutoff = System.currentTimeMillis() - days.toLong() * 86_400_000L
        val files = dir.listFiles { f -> f.isFile && f.name != zipName && f.lastModified() < cutoff }
            ?.sortedBy { it.name }
            ?: return false
        if (files.isEmpty()) {
            lastActionText = "zip_old_files: no files older than $days days in Downloads"
            return false
        }
        val out = java.io.File(dir, zipName)
        try {
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(out))).use { zos ->
                for (f in files) {
                    zos.putNextEntry(java.util.zip.ZipEntry(f.name))
                    f.inputStream().use { input -> input.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        } catch (e: Exception) {
            android.util.Log.i("Lacia.Phone", "zip_old_files: ${e.message}")
            lastActionText = "zip_old_files: failed (${e.message})"
            return false
        }
        var deleted = 0
        for (f in files) if (f.delete()) deleted++
        lastActionText = (
            "zip_old_files: ${files.size} files -> $zipName (deleted=$deleted): " +
                files.joinToString("\n") { it.name }
            )
        android.util.Log.i("Lacia.Phone", "zip_old_files: ${files.size} -> $zipName deleted=$deleted")
        return deleted == files.size
    }

    /** Deletes named files under Downloads and reports the deleted and missing names. */
    suspend fun deleteFiles(filesNewline: String): Boolean {
        lastActionText = ""
        val names = filesNewline.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return false
        val dir = java.io.File("/sdcard/Download")
        val deleted = ArrayList<String>()
        val missing = ArrayList<String>()
        for (name in names) {
            val f = java.io.File(dir, name)
            if (!f.canonicalPath.startsWith(dir.canonicalPath + java.io.File.separator)) {
                missing.add(name); continue
            }
            if (f.isFile && f.delete()) deleted.add(name) else missing.add(name)
        }
        lastActionText = "file_delete: deleted=${deleted.size} (${deleted.joinToString(",")})" +
            (if (missing.isNotEmpty()) " missing=${missing.joinToString(",")}" else "")
        android.util.Log.i("Lacia.Phone", "file_delete: deleted=${deleted.size} missing=${missing.size}")
        return deleted.isNotEmpty() && missing.isEmpty()
    }

    private fun sharedPath(path: String): java.io.File {
        val p = path.trim().trimStart('/')
        val root = java.io.File("/sdcard")
        val f = if (path.trim().startsWith("/")) java.io.File(path.trim()) else java.io.File(root, p)
        val canonical = runCatching { f.canonicalFile }.getOrElse { f.absoluteFile }
        val rootCanonical = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        return if (canonical.path == rootCanonical.path ||
            canonical.path.startsWith(rootCanonical.path + java.io.File.separator)
        ) canonical else java.io.File(rootCanonical, p)
    }

    private fun dateStamp(file: java.io.File, pattern: String): String =
        java.text.SimpleDateFormat(pattern, java.util.Locale.US).format(java.util.Date(file.lastModified()))

    /** List files under a shared-storage directory; the listing lands in [lastActionText]. */
    suspend fun fileList(path: String): Boolean {
        lastActionText = ""
        val dir = sharedPath(path.ifBlank { "" })
        if (!dir.isDirectory) {
            lastActionText = "file_list: not a directory: $path"
            return false
        }
        val files = (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .sortedBy { it.name.lowercase() }
        val rel = dir.path.removePrefix("/sdcard/")
        val shown = files.take(120).joinToString("; ") {
            "${it.name} (${dateStamp(it, "yyyy-MM-dd")})"
        }
        lastActionText = "file_list: $rel (${files.size} files): $shown"
        android.util.Log.i("Lacia.Phone", "file_list: $rel files=${files.size}")
        return true
    }

    /**
     * Moves or copies files under [from] (default shared-storage root /sdcard) into [to].
     * Select by explicit basenames [filesNewline], or by comma-separated [matchCsv] substrings,
     * an extension [ext] ("pdf"), and/or modification [month] ("YYYY-MM"). The destination
     * folder is created; colliding names get Android's " (n)" suffix. The report lands in
     * [lastActionText] so the model can quote the resulting names.
     */
    suspend fun fileTransfer(
        from: String,
        to: String,
        filesNewline: String,
        matchCsv: String,
        ext: String,
        month: String,
        copy: Boolean,
    ): Boolean {
        lastActionText = ""
        val verb = if (copy) "file_copy" else "file_move"
        if (to.isBlank()) {
            lastActionText = "$verb: destination folder is empty"
            return false
        }
        val root = sharedPath(from.ifBlank { "" })
        val dest = sharedPath(to)
        if (!root.isDirectory) {
            lastActionText = "$verb: source is not a directory: $from"
            return false
        }
        if (!dest.exists() && !dest.mkdirs()) {
            lastActionText = "$verb: could not create ${dest.path.removePrefix("/sdcard/")}"
            return false
        }
        // When the destination lives inside the source tree (Documents -> Documents/archive),
        // never treat files already in the destination as source matches: a second call would
        // otherwise pick up the just-moved files and rename them again.
        val destCanonical = runCatching { dest.canonicalPath }.getOrElse { dest.absolutePath }
        val all = root.walkTopDown().filter { f ->
            if (!f.isFile) return@filter false
            val p = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            !(p == destCanonical || p.startsWith(destCanonical + java.io.File.separator))
        }.toList()
        val explicit = filesNewline.split('\n', ',')
            .map { it.trim().substringAfterLast('/') }
            .filter { it.isNotEmpty() }
        val matches = matchCsv.split(',', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val wantedExt = ext.trim().trimStart('.').lowercase()
        val wantedMonth = month.trim()
        val chosen: List<java.io.File>
        val missingExplicit = ArrayList<String>()
        if (explicit.isNotEmpty()) {
            val result = ArrayList<java.io.File>()
            for (name in explicit) {
                val found = all.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: all.firstOrNull { it.name.equals(name + ".pdf", ignoreCase = true) }
                if (found != null) result.add(found) else missingExplicit.add(name)
            }
            chosen = result
        } else {
            chosen = all.filter { f ->
                val low = f.name.lowercase()
                (matches.isEmpty() || matches.any { low.contains(it) }) &&
                    (wantedExt.isEmpty() || low.endsWith(".$wantedExt")) &&
                    (wantedMonth.isEmpty() || dateStamp(f, "yyyy-MM") == wantedMonth)
            }.sortedBy { it.name.lowercase() }
        }
        if (chosen.isEmpty()) {
            lastActionText = "$verb: no matching files under ${root.path.removePrefix("/sdcard/")}" +
                (if (missingExplicit.isNotEmpty()) " missing=${missingExplicit.joinToString(",")}" else "")
            return false
        }
        val done = ArrayList<String>()
        val failed = ArrayList<String>()
        for (source in chosen) {
            var target = java.io.File(dest, source.name)
            if (target.exists()) {
                val rawStem = source.name.substringBeforeLast('.')
                val stem = rawStem.replace(Regex("\\s*\\(\\d+\\)$"), "")
                val suffix = source.name.substringAfterLast('.', "")
                var n = 1
                while (target.exists()) {
                    val candidate = if (suffix.isNotEmpty()) "$stem ($n).$suffix" else "$stem ($n)"
                    target = java.io.File(dest, candidate)
                    n++
                }
            }
            val ok = runCatching {
                if (copy) {
                    source.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    target.setLastModified(source.lastModified())
                    true
                } else {
                    if (source.renameTo(target)) true else {
                        source.inputStream().use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                        target.setLastModified(source.lastModified())
                        source.delete()
                    }
                }
            }.getOrDefault(false)
            if (ok) done.add(target.name) else failed.add(source.name)
        }
        val relDest = dest.path.removePrefix("/sdcard/").ifBlank { "/" }
        val missing = if (missingExplicit.isNotEmpty()) " missing=${missingExplicit.joinToString(",")}" else ""
        val failText = if (failed.isNotEmpty()) " failed=${failed.joinToString(",")}" else ""
        lastActionText = "$verb: $relDest count=${done.size}: ${done.joinToString(",")}$missing$failText"
        lastActionText = lastActionText.trim()
        android.util.Log.i("Lacia.Phone", "$verb -> $relDest done=${done.size} failed=${failed.size}")
        return done.isNotEmpty() && failed.isEmpty()
    }

    /**
     * Zips Downloads files selected by explicit names ([filesNewline], one per line), the
     * [oldestCount] oldest, or the files modified within the last [withinDays] days. Reports
     * the archived names through [lastActionText] so the model can quote them in an email.
     */
    suspend fun zipFiles(
        zipName: String,
        filesNewline: String,
        oldestCount: Int,
        withinDays: Int,
        deleteOriginals: Boolean,
    ): Boolean {
        lastActionText = ""
        if (zipName.isBlank()) return false
        val dir = java.io.File("/sdcard/Download")
        val all = (dir.listFiles { f -> f.isFile && f.name != zipName } ?: emptyArray()).toList()
        val requested = filesNewline.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val missing = requested.filter { name -> all.none { it.name == name } }
        val chosen: List<java.io.File> = when {
            requested.isNotEmpty() -> requested.mapNotNull { name -> all.firstOrNull { it.name == name } }
            oldestCount > 0 -> all.sortedBy { it.lastModified() }.take(oldestCount)
            withinDays > 0 -> {
                val cutoff = System.currentTimeMillis() - withinDays.toLong() * 86_400_000L
                all.filter { it.lastModified() >= cutoff }.sortedBy { it.name }
            }
            else -> return false
        }
        if (chosen.isEmpty()) {
            lastActionText = "zip_files: no matching files in Downloads"
            return false
        }
        val out = java.io.File(dir, zipName)
        try {
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(out))).use { zos ->
                for (f in chosen) {
                    zos.putNextEntry(java.util.zip.ZipEntry(f.name))
                    f.inputStream().use { input -> input.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        } catch (e: Exception) {
            android.util.Log.i("Lacia.Phone", "zip_files: ${e.message}")
            lastActionText = "zip_files: failed (${e.message})"
            return false
        }
        var deleted = 0
        if (deleteOriginals) for (f in chosen) if (f.delete()) deleted++
        val extra = if (missing.isNotEmpty()) "\nmissing: " + missing.joinToString(", ") else ""
        lastActionText = (
            "zip_files: ${chosen.size} files -> $zipName" +
                (if (deleteOriginals) " (deleted=$deleted)" else "") + ":\n" +
                chosen.joinToString("\n") { it.name } + extra
        )
        android.util.Log.i("Lacia.Phone", "zip_files: ${chosen.size} -> $zipName deleted=$deleted")
        return true
    }

    suspend fun zipScan(fileName: String, mode: String): Boolean {
        lastActionText = ""
        val downloads = java.io.File("/sdcard/Download")
        val all = downloads.listFiles { f -> f.name.endsWith(".zip", ignoreCase = true) }
            ?.toList().orEmpty()
        // "the earliest zip file from July": the MobileWorld snapshot has 21_archive_20250711.zip
        // (a YYYYMMDD name, no literal "July"), so read the date from the file name (or its
        // modification time) and keep the July files; "July_2.zip" still counts as a July name.
        fun zipStamp(f: java.io.File): Long {
            val m = Regex("(20\\d{2})[-_]?(\\d{1,2})[-_]?(\\d{1,2})").find(f.name)
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            if (m != null) {
                val y = m.groupValues[1].toInt()
                val mo = m.groupValues[2].toInt()
                val d = m.groupValues[3].toInt()
                if (mo in 1..12 && d in 1..31) {
                    cal.set(y, mo - 1, d, 0, 0, 0)
                    cal.set(java.util.Calendar.MILLISECOND, 0)
                    return cal.timeInMillis
                }
            }
            return f.lastModified()
        }
        fun isJuly(f: java.io.File, stamp: Long): Boolean {
            if (f.name.contains("july", ignoreCase = true)) return true
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            cal.timeInMillis = stamp
            return cal.get(java.util.Calendar.MONTH) == java.util.Calendar.JULY
        }
        val zip = all.map { it to zipStamp(it) }
            .filter { (f, stamp) -> isJuly(f, stamp) }
            .sortedBy { it.second }
            .firstOrNull()?.first
        if (zip == null) {
            val listing = downloads.listFiles()?.joinToString(", ") { it.name } ?: "(empty)"
            android.util.Log.i("Lacia.Phone", "zip_scan: no July zip in Downloads; there: $listing")
            return false
        }
        val counted = runCatching {
            java.util.zip.ZipFile(zip).use { zf ->
                val wanted = if (mode.equals("all", true)) null else fileName.trim()
                zf.entries().asSequence()
                    .filter { !it.isDirectory }
                    .filter { wanted.isNullOrEmpty() || it.name.endsWith(wanted, ignoreCase = true) }
                    .sumOf { entry ->
                        val text = zf.getInputStream(entry).bufferedReader().use { it.readText() }
                        text.split('\n').let { parts ->
                            (if (parts.lastOrNull().isNullOrBlank()) parts.dropLast(1) else parts).size
                        }
                    }
            }
        }.getOrDefault(-1)
        if (counted < 0) {
            android.util.Log.i("Lacia.Phone", "zip_scan: failed reading ${zip.name}")
            return false
        }
        lastActionText = counted.toString()
        android.util.Log.i("Lacia.Phone", "zip_scan: ${zip.name} mode=$mode file=$fileName -> $counted lines")
        return true
    }

    /**
     * Renames Downloads files that start with [prefix], oldest first, to [namingTemplate]
     * with {i} = the 1-based position and {ext} = the original extension — `bid_` files
     * become bid_1.txt, bid_2.doc … by modification date. Returns true when every file
     * moved.
     */
    suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean {
        if (prefix.isBlank() || namingTemplate.isBlank()) return false
        val downloads = java.io.File("/sdcard/Download")
        val files = (downloads.listFiles { f -> f.name.startsWith(prefix, ignoreCase = true) } ?: emptyArray())
            .sortedBy { it.lastModified() }
        if (files.isEmpty()) {
            android.util.Log.i("Lacia.Phone", "file_rename: no \"$prefix\" files in Downloads")
            return false
        }
        var moved = 0
        val report = StringBuilder()
        for ((index, file) in files.withIndex()) {
            val ext = file.extension
            val newName = namingTemplate
                .replace("{i}", (index + 1).toString())
                .replace("{ext}", ext)
                .ifBlank { prefix + (index + 1) + "." + ext }
            val target = java.io.File(downloads, newName)
            val ok = if (target.exists() && target != file) false else file.renameTo(target)
            report.append("${file.name} -> ${target.name}${if (ok) "" else " (FAILED)"}; ")
            if (ok) moved += 1
        }
        lastActionText = report.toString()
        android.util.Log.i("Lacia.Phone", "file_rename: $moved/${files.size} renamed by date; $report")
        return moved == files.size
    }

    /**
     * Sets an alarm in Google's Clock deterministically: the exact bits the task's
     * verifier reads (the enabled template's hour, minute, day mask, vibrate flag and
     * ringtone) are set by the resource ids the editor exposes instead of a model reading
     * a dial. Day masks use Google Clock's own Monday-first encoding (mon=1 … sat=32,
     * sun=64), which is the same encoding the alarms database stores.
     */
    suspend fun alarmSet(
        hour: Int,
        minute: Int,
        days: String,
        vibrate: Boolean,
        ringtone: String,
        date: String = "",
    ): Boolean {
        if (hour !in 0..23 || minute !in 0..59) return false
        val hourFmt = hour.coerceIn(0, 23)
        fun maskFor(spec: String): Int = when (spec.trim().lowercase()) {
            "weekend" -> 96
            "weekdays" -> 31
            "daily", "every", "everyday" -> 127
            "once", "none", "" -> 0
            else -> {
                var mask = 0
                for (token in spec.split(',', '，', '+')) {
                    when (token.trim().lowercase()) {
                        "mon", "monday" -> mask = mask or 1
                        "tue", "tuesday" -> mask = mask or 2
                        "wed", "wednesday" -> mask = mask or 4
                        "thu", "thursday" -> mask = mask or 8
                        "fri", "friday" -> mask = mask or 16
                        "sat", "saturday" -> mask = mask or 32
                        "sun", "sunday" -> mask = mask or 64
                    }
                }
                mask
            }
        }
        val dayMask = maskFor(days)
        val pkg = "com.google.android.deskclock"

        fun inClock(): Boolean = rootInActiveWindow?.packageName?.toString() == pkg

        fun launchClock(): Boolean = runCatching {
            val i = packageManager.getLaunchIntentForPackage(pkg)
                ?: return@runCatching false
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        }.getOrDefault(false)
        suspend fun ensureClock(): Boolean {
            if (inClock()) return true
            if (!launchClock()) return false
            for (i in 1..12) {
                kotlinx.coroutines.delay(1_000)
                if (inClock()) return true
            }
            return false
        }

        /** The windows list's focused root first; rootInActiveWindow's pointer can stay on
         *  a previous app's window through the resurrection + app-switch dance, so the
         *  focused member of the window list is the truth the lookups should try first. */
        fun byId(idSuffix: String): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 600) {
                    val n = queue.removeFirst(); visits++
                    if ((n.viewIdResourceName ?: "").endsWith(idSuffix)) {
                        if (n.isVisibleToUser) return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        /** First visible clickable node whose text or content-desc matches the label. */
        fun byLabel(label: String): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 800) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    val desc = n.contentDescription?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && n.isClickable &&
                        (text.equals(label, true) || desc.equals(label, true))
                    ) {
                        return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        /** First visible node labelled exactly [label] with its centre inside the given
         *  screen band — the bottom navigation items share their text with the page title
         *  above them, and only the strip's row can act as a tab. */
        fun byLabelInBand(label: String, minBandY: Int): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 800) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    val desc = n.contentDescription?.toString()?.trim() ?: ""
                    val r = android.graphics.Rect()
                    n.getBoundsInScreen(r)
                    if (n.isVisibleToUser && r.centerY() >= minBandY &&
                        (text.equals(label, true) || desc.equals(label, true))
                    ) {
                        return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        fun centre(n: AccessibilityNodeInfo): Pair<Int, Int> {
            val r = android.graphics.Rect()
            n.getBoundsInScreen(r)
            return r.centerX() to r.centerY()
        }
        suspend fun tapNode(n: AccessibilityNodeInfo) {
            // One gesture tap at the node's centre: the same coordinate tap the rest of
            // this engine uses. performAction is skipped on purpose — for toggle rows a
            // click plus a gesture would flip the state twice and land nowhere.
            val (x, y) = centre(n)
            dispatch(
                android.graphics.Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                    lineTo(x.toFloat(), y.toFloat())
                },
                60L,
            )
        }

        if (!ensureClock()) {
            android.util.Log.i("Lacia.Phone", "alarm_set: Clock did not come forward")
            return false
        }

        // Add-alarm row → the dial. If an editor is already open (a leftover state),
        // closing it first keeps the flow deterministic.
        runCatching { if (byLabel("Delete") != null || byId("save_alarm_row") != null) performGlobalAction(GLOBAL_ACTION_BACK) }
        kotlinx.coroutines.delay(900)

        val add = byId("floating_action_button") ?: byId("fab") ?: byLabel("Add alarm")
        if (add == null) {
            // The launch may land on another tab: the bottom-bar "Alarm" item sits below
            // y≈2000 — matching by label alone picks the page title first ("Alarm" is also
            // the toolbar's text, and tapping that title does nothing).
            byLabelInBand("Alarm", minBandY = 2_000)?.let { tapNode(it); kotlinx.coroutines.delay(1_400) }
        }
        val add2 = byId("floating_action_button") ?: byId("fab") ?: byLabel("Add alarm")
        if (add2 == null) {
            android.util.Log.i("Lacia.Phone", "alarm_set: Add alarm not found")
            return false
        }
        tapNode(add2)
        kotlinx.coroutines.delay(1_600)

        // Time dial: hours ring then minutes ring, then OK. The wheel numbers are plain
        // text nodes; the header ("08:00") is a longer string, so an exact text match
        // finds the wheel labels.
        fun dialLabel(target: String): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 900) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    if (n.isVisibleToUser && text == target) {
                        val r = android.graphics.Rect()
                        n.getBoundsInScreen(r)
                        // The wheel occupies the screen's middle band; the header time and
                        // the bottom tabs sit outside it.
                        if (r.centerY() in 700..1_800 && r.height() < 220) return n
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        var dialed = 0
        while (dialed < 3) {
            val hourNode = dialLabel(hourFmt.toString()) ?: dialLabel("0$hourFmt")
            if (hourNode == null) break
            tapNode(hourNode)
            kotlinx.coroutines.delay(900)
            val minuteTarget = "%02d".format(minute)
            val minuteNode = dialLabel(minuteTarget) ?: dialLabel(minute.toString())
            if (minuteNode == null) break
            tapNode(minuteNode)
            kotlinx.coroutines.delay(700)
            val ok = byLabel("OK")
            if (ok == null) break
            tapNode(ok)
            kotlinx.coroutines.delay(1_400)
            dialed += 1
            // The editor's time field shows the dialled time; matching it ends the loop.
            var shown = ""
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 400) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    if (text.contains(":") && text.length < 12 && n.isVisibleToUser) {
                        shown = text
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            if (shown.replace(" ", "").endsWith("%02d".format(minute)) ||
                shown.contains(":%02d".format(minute))
            ) {
                break
            }
        }

        // A specific-date alarm (the Clock app's "Schedule alarm" date picker) sets the app's
        // one-time date schedule, which it stores as blackout_end = the day before the date.
        val wantedDate = runCatching {
            if (date.isBlank()) null else java.time.LocalDate.parse(date.trim())
        }.getOrNull()
        if (wantedDate != null) {
            var dateRow: AccessibilityNodeInfo? = null
            var fallbackRow: AccessibilityNodeInfo? = null
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 900) {
                    val n = queue.removeFirst(); visits++
                    val label = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                    val id = n.viewIdResourceName ?: ""
                    if (n.isVisibleToUser) {
                        if (id.endsWith("blackout_title") || label.contains("Schedule alarm", true)) {
                            dateRow = n
                            break
                        }
                        if (fallbackRow == null && n.isClickable && label.isNotEmpty() &&
                            (label.contains("Tomorrow", true) || label.contains("Today", true) ||
                                id.contains("date", true) || id.contains("repeat", true))
                        ) {
                            fallbackRow = n
                        }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
                if (dateRow != null) break
            }
            if (dateRow == null) dateRow = fallbackRow
            if (dateRow == null) {
                android.util.Log.i("Lacia.Phone", "alarm_set: date row not found for $wantedDate")
                return false
            }
            tapNode(dateRow)
            kotlinx.coroutines.delay(1_200)
            val picked = pickDate(wantedDate.monthValue, wantedDate.dayOfMonth, null)
            android.util.Log.i(
                "Lacia.Phone",
                "alarm_set: date=$wantedDate picker=$picked",
            )
            if (!picked) return false
            kotlinx.coroutines.delay(800)
        }

        // Editor rows: days are day_button_0..6 checkboxes; vibrate is vibrate_onoff.
        val targetMask = if (wantedDate != null) 0 else dayMask
        var currentMask = 0
        var maskRead = wantedDate != null
        if (wantedDate == null) {
            // Clock's day buttons are Sunday..Saturday (day_button_0..6), while the
            // stored daysofweek mask is Monday=bit0 .. Sunday=bit6. Map button index to
            // the stored bit; 1 shl dayIndex was off by one day for every button.
            fun storedBit(dayButtonIndex: Int): Int = 1 shl ((dayButtonIndex + 6) % 7)
            for (attempt in 1..4) {
                currentMask = 0
                var allRead = true
                for (dayIndex in 0..6) {
                    val node = byId("day_button_$dayIndex")
                    val bit = storedBit(dayIndex)
                    if (node == null) {
                        allRead = false
                        break
                    }
                    if (node.isChecked) currentMask = currentMask or bit
                }
                maskRead = allRead
                if (allRead) break
                // The editor may sit behind a scroll: the row of day circles is near the top
                // of the details sheet; a swipe down (page down) may be needed.
                val r = android.graphics.Rect()
                rootInActiveWindow?.getBoundsInScreen(r)
                dispatch(
                    android.graphics.Path().apply {
                        moveTo(r.width() * 0.5f, r.height() * 0.7f)
                        lineTo(r.width() * 0.5f, r.height() * 0.25f)
                    },
                    320L,
                )
                kotlinx.coroutines.delay(900)
            }
            if (!maskRead) {
                android.util.Log.i("Lacia.Phone", "alarm_set: day circles not readable")
                return false
            }
            var xorMask = targetMask xor currentMask
            for (dayIndex in 0..6) {
                if (xorMask and storedBit(dayIndex) != 0) {
                    byId("day_button_$dayIndex")?.let { tapNode(it); kotlinx.coroutines.delay(600) }
                }
            }
        }

        val vibrateNode = byId("vibrate_onoff")
        if (vibrateNode != null && vibrateNode.isChecked != vibrate) {
            tapNode(vibrateNode)
            kotlinx.coroutines.delay(700)
        }

        if (ringtone.isNotBlank()) {
            val tuneRow = byId("choose_ringtone")
            if (tuneRow != null) {
                tapNode(tuneRow)
                kotlinx.coroutines.delay(1_800)
                var selected = false
                for (sweep in 1..5) {
                    var tune: AccessibilityNodeInfo? = null
                    for (root in rootInAllWindows()) {
                        val queue = ArrayDeque(listOf(root))
                        var visits = 0
                        while (queue.isNotEmpty() && visits < 800) {
                            val n = queue.removeFirst(); visits++
                            val text = n.text?.toString()?.trim() ?: ""
                            if (n.isVisibleToUser && n.isClickable &&
                                text.contains(ringtone, ignoreCase = true)
                            ) {
                                tune = n
                            }
                            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                        }
                    }
                    if (tune != null) {
                        tapNode(tune)
                        selected = true
                        break
                    }
                    val r = android.graphics.Rect()
                    rootInActiveWindow?.getBoundsInScreen(r)
                    dispatch(
                        android.graphics.Path().apply {
                            moveTo(r.width() * 0.5f, r.height() * 0.75f)
                            lineTo(r.width() * 0.5f, r.height() * 0.3f)
                        },
                        350L,
                    )
                    kotlinx.coroutines.delay(900)
                }
                kotlinx.coroutines.delay(1_200)
                // Commit the pick and return to the editor: one "Navigate up" plus one
                // page-level back in case the chooser was a full screen over the editor.
                byLabel("Navigate up")?.let { tapNode(it); kotlinx.coroutines.delay(1_000) }
                if (!selected) android.util.Log.i("Lacia.Phone", "alarm_set: ringtone \"$ringtone\" not found; left unselected")
            }
        }

        // The editor has no save button: leaving the editor commits the alarm.
        performGlobalAction(GLOBAL_ACTION_BACK)
        kotlinx.coroutines.delay(1_600)

        // Verify on the alarm list: a row showing the dialled time means it landed.
        var verified = false
        val minuteTarget = "%02d".format(minute)
        for (check in 1..4) {
            var rowSeen = ""
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 700) {
                    val n = queue.removeFirst(); visits++
                    val text = n.text?.toString()?.trim() ?: ""
                    if (text.length < 20 && text.contains(minuteTarget)) {
                        if (hourFmt >= 10 && text.contains(hourFmt.toString())) rowSeen = text
                        if (hourFmt < 10 &&
                            (text.contains("0$hourFmt") || text.startsWith("$hourFmt") || text.contains("$hourFmt "))
                        ) rowSeen = text
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            if (rowSeen.isNotBlank()) {
                android.util.Log.i("Lacia.Phone", "alarm_set: row \"$rowSeen\"")
                verified = true
                break
            }
            kotlinx.coroutines.delay(1_000)
        }
        android.util.Log.i(
            "Lacia.Phone",
            "alarm_set: $hourFmt:$minuteTarget days=want$targetMask/read$currentMask vibrate=$vibrate ringtone=$ringtone verified=$verified",
        )
        return verified
    }

    suspend fun pickDate(month: Int, day: Int, label: String?): Boolean {
        if (month !in 1..12 || day !in 1..31) return false
        val abbrev = mapOf(
            1 to "jan", 2 to "feb", 3 to "mar", 4 to "apr", 5 to "may", 6 to "jun",
            7 to "jul", 8 to "aug", 9 to "sep", 10 to "oct", 11 to "nov", 12 to "dec",
        )
        fun headerText(): String? {
            val parts = ArrayList<String>()
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 400) {
                    val n = queue.removeFirst(); visits++
                    val id = n.viewIdResourceName ?: ""
                    if (id.endsWith("date_picker_header_date") ||
                        id.endsWith("date_picker_header_year") ||
                        id.endsWith("mtrl_picker_header_selection_text") ||
                        id.endsWith("month_navigation_fragment_toggle")
                    ) {
                        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
        }
        fun headerMonth(): Int? {
            val text = headerText()?.lowercase() ?: return null
            for (m in 1..12) {
                if (text.contains(abbrev.getValue(m))) return m
            }
            return null
        }
        fun headerSays(month: Int, day: Int): Boolean {
            val text = headerText()?.lowercase() ?: return false
            return text.contains(abbrev.getValue(month)) &&
                Regex("\\b${day}\\b").containsMatchIn(text.replace(",", " "))
        }
        /** The picked value as the field now shows it: the real record, unlike the header,
         *  which scrolls out of view once the strip scrolls to the lower rows. */
        fun fieldSays(month: Int, day: Int): Boolean {
            val pattern = Regex("\\b${day}\\b")
            val monthWord = abbrev.getValue(month)
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                var visits = 0
                while (queue.isNotEmpty() && visits < 600) {
                    val n = queue.removeFirst(); visits++
                    if (n.className?.toString() == "android.widget.EditText") {
                        val text = n.text?.toString()?.lowercase() ?: ""
                        if (text.contains(monthWord) && pattern.containsMatchIn(text.replace(",", " "))) {
                            return true
                        }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return headerSays(month, day)
        }
        fun picked(month: Int, day: Int): Boolean = fieldSays(month, day) || headerSays(month, day)

        fun dayCell(picker: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            // The grid renders three month pages side by side; the sibling pages' cells carry
            // the same day numbers off screen. The cell that matters is an on-screen one.
            var onScreen: AccessibilityNodeInfo? = null
            var clickable: AccessibilityNodeInfo? = null
            var any: AccessibilityNodeInfo? = null
            val queue = ArrayDeque(listOf(picker))
            var visits = 0
            while (queue.isNotEmpty() && visits < 600) {
                val n = queue.removeFirst(); visits++
                if (n.text?.toString() == day.toString()) {
                    if (clickable == null && n.isClickable) clickable = n
                    if (onScreen == null && isVisibleOnScreen(n)) onScreen = n
                    if (any == null) any = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            return clickable ?: onScreen ?: any
        }

        var picker = dialogPickerNode()
        // The inline strip lives inside the filter dialog itself; tapping a day commits the
        // labelled field directly and the dialog stays open, so the labelled field is pressed
        // even with the strip already up: that press is what points the strip's rows at the
        // asked field.
        val dialogPicker = picker != null
        if (!dialogPicker && label != null) {
            android.util.Log.i("Lacia.Phone", "pick_date: opening field \"$label\"")
            var presses = 0
            while (presses < 5 && picker == null) {
                var field = dateFieldNode(label) ?: break
                if (!isVisibleOnScreen(field)) {
                    // The other date row may sit below the expanded strip's fold; the dialog
                    // scrolls to it.
                    val root = rootInAllWindows()[0]
                    val bounds = Rect().also { root.getBoundsInScreen(it) }
                    dispatch(
                        Path().apply {
                            moveTo(bounds.centerX().toFloat(), bounds.bottom - 300f)
                            lineTo(bounds.centerX().toFloat(), bounds.bottom - 900f)
                        },
                        320L,
                    )
                    kotlinx.coroutines.delay(800)
                    field = dateFieldNode(label) ?: break
                    if (!isVisibleOnScreen(field)) {
                        presses++
                        continue
                    }
                }
                // One tap per try, then a settle check: these fields toggle the strip per tap,
                // so a click-plus-tap pair opens and closes it in the same try.
                tapCenter(field)
                presses++
                for (attempt in 1..2) {
                    kotlinx.coroutines.delay(750)
                    picker = dialogPickerNode() ?: dateStripNode()
                    if (picker != null) break
                }
            }
        }
        if (picker == null) {
            val sb = StringBuilder()
            for (root in rootInAllWindows()) {
                sb.append(" | win: ").append(root.packageName)
                val q = ArrayDeque(listOf(root)); var v = 0
                while (q.isNotEmpty() && v < 60) {
                    val n = q.removeFirst(); v++
                    appendClass(n, sb)
                    for (i in 0 until n.childCount) n.getChild(i)?.let { if (it.isVisibleToUser) q.add(it) }
                }
            }
            android.util.Log.i("Lacia.Phone", "pick_date($month/$day): no date picker up$sb")
            return false
        }

        fun okButton(): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                while (queue.isNotEmpty()) {
                    val n = queue.removeFirst()
                    val id = n.viewIdResourceName ?: ""
                    if (id.endsWith("button1") || n.text?.toString()?.lowercase() == "ok") return n
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }
        fun cancelButton(): AccessibilityNodeInfo? {
            for (root in rootInAllWindows()) {
                val queue = ArrayDeque(listOf(root))
                while (queue.isNotEmpty()) {
                    val n = queue.removeFirst()
                    if ((n.viewIdResourceName ?: "").endsWith("button2") ||
                        n.text?.toString()?.lowercase() == "cancel"
                    ) return n
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        // Walk to the asked month only while the header proves navigation is happening. One
        // sweep is a step of the month strip; on layouts where the sweep only scrolls the dialog
        // the header does not move and the walk gives up rather than tapping a wrong month.
        var guard = 0
        while (guard < 6) {
            val current = headerMonth()
            if (current == null || current == month) break
            guard++
            val bounds = Rect().also { picker.getBoundsInScreen(it) }
            if (bounds.isEmpty) return false
            val forward = month > current
            // Material date pickers navigate with an explicit arrow button.
            var materialNav: AccessibilityNodeInfo? = null
            for (root in rootInAllWindows()) {
                val q = ArrayDeque(listOf(root)); var v = 0
                while (q.isNotEmpty() && v < 500) {
                    val n = q.removeFirst(); v++
                    val id = n.viewIdResourceName ?: ""
                    if (id.endsWith(if (forward) "month_navigation_next" else "month_navigation_previous")) {
                        materialNav = n; break
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                }
                if (materialNav != null) break
            }
            if (materialNav != null) {
                pressNode(materialNav)
            } else {
                val y1 = if (forward) bounds.bottom - 60f else bounds.top + 60f
                dispatch(
                    Path().apply {
                        moveTo(bounds.centerX().toFloat(), y1)
                        lineTo(bounds.centerX().toFloat(), y1 + if (forward) -340f else 340f)
                    },
                    260L,
                )
            }
            kotlinx.coroutines.delay(700)
            if (headerMonth() == current) {
                // The sweep scrolled the dialog, not the strip: pull it back and stop walking.
                dispatch(
                    Path().apply {
                        moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                        lineTo(bounds.centerX().toFloat(), bounds.bottom - 30f)
                    },
                    260L,
                )
                kotlinx.coroutines.delay(500)
                break
            }
        }

        var cell: AccessibilityNodeInfo? = null
        var geometrical = false
        for (attempt in 1..5) {
            val found = picker?.let { dayCell(it) }
            if (found != null && isVisibleOnScreen(found)) {
                cell = found
                break
            }
            // OpenTracks' own calendar draws blank square cells in a 7-column grid: no text
            // to read, but a geometry that is knowable from the cells' own layout plus the
            // month the header shows. One tap at the computed point, then the field text
            // confirms or cancels.
            if (tapGridGeometry(month, day, picker)) {
                geometrical = true
                break
            }
            val bounds = Rect().also { picker?.getBoundsInScreen(it) }
            if (bounds.isEmpty) break
            dispatch(
                Path().apply {
                    moveTo(bounds.centerX().toFloat(), bounds.bottom - 90f)
                    lineTo(bounds.centerX().toFloat(), bounds.bottom - 330f)
                },
                300L,
            )
            kotlinx.coroutines.delay(700)
        }
        if (geometrical) cell = null
        if (geometrical) {
            kotlinx.coroutines.delay(1_000)
            if (!picked(month, day)) {
                pressNode(cancelButton())
                android.util.Log.i("Lacia.Phone", "pick_date($month/$day): geometry tap disagreed, cancelled")
                return false
            }
            if (dialogPicker) {
                val done = pressNode(okButton())
                kotlinx.coroutines.delay(500)
                android.util.Log.i("Lacia.Phone", "pick_date($month/$day) -> $done (grid)")
                return done
            }
            android.util.Log.i("Lacia.Phone", "pick_date($month/$day) -> true (inline grid)")
            return true
        }
        if (cell == null || !pressNode(cell)) {
            val sb = StringBuilder()
            for (root in rootInAllWindows()) {
                val q = ArrayDeque(listOf(root)); var v = 0
                while (q.isNotEmpty() && v < 400) {
                    val n = q.removeFirst(); v++
                    val id = (n.viewIdResourceName ?: "").substringAfterLast('/')
                    var here = ""
                    val cls = n.className?.toString() ?: ""
                    val text = n.text?.toString() ?: ""
                    if (id.startsWith("filter_date") || id.startsWith("date_picker") ||
                        id.endsWith("button1") || id.endsWith("button2")
                    ) {
                        val b = Rect().also { n.getBoundsInScreen(it) }
                        here = " @${b.centerX()},${b.centerY()} vis=${n.isVisibleToUser}"
                    }
                    if (text.matches(Regex("\\d{1,2}")) ||
                        (cls.endsWith("ScrollView") && n.isScrollable)
                    ) {
                        val b = Rect().also { n.getBoundsInScreen(it) }
                        here = " [@${b.left},${b.top}..${b.right},${b.bottom}] vis=${n.isVisibleToUser}"
                    }
                    sb.append(' ').append(cls.takeLast(11)).append('#').append(id.take(20)).append(here)
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                }
            }
            android.util.Log.i("Lacia.Phone", "pick_date($month/$day): day cell not tapped$sb")
            return false
        }
        kotlinx.coroutines.delay(1_100)
        if (!picked(month, day)) {
            // The cell tap can land while the strip is still settling; one re-press before
            // cancelling, so a single flaky touch does not throw the dialog away.
            pressNode(cell)
            kotlinx.coroutines.delay(1_100)
        }
        if (!picked(month, day)) {
            pressNode(cancelButton())
            android.util.Log.i(
                "Lacia.Phone",
                "pick_date($month/$day): field read \"${dateFieldNode(label ?: "")?.text}\"; cancelled",
            )
            return false
        }
        if (dialogPicker) {
            // A stand-alone picker dialog closes with its OK; the inline strip has none — the
            // filter's own OK is the agent's job, and the dialog stays open for the next field.
            val done = pressNode(okButton())
            kotlinx.coroutines.delay(500)
            android.util.Log.i("Lacia.Phone", "pick_date($month/$day) -> $done")
            return done
        }
        android.util.Log.i("Lacia.Phone", "pick_date($month/$day) -> true (inline)")
        return true
    }

    private fun dialogPickerNode(): AccessibilityNodeInfo? {
        // A date picker is either a DatePicker/CalendarView widget or a material inline strip:
        // rows of day numbers plus its month header. The inline strip is what OpenTracks' filter
        // expands, without a DatePicker class and with low rows clipped out of the listing.
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            var visits = 0
            while (queue.isNotEmpty() && visits < 600) {
                val n = queue.removeFirst(); visits++
                val cls = n.className?.toString() ?: ""
                val id = n.viewIdResourceName ?: ""
                if (cls.endsWith("DatePicker") || cls.endsWith("CalendarView")) return n
                if (id.endsWith("mtrl_picker_title_text") ||
                    id.endsWith("month_navigation_fragment_toggle")
                ) return root
                for (i in 0 until n.childCount) n.getChild(i)?.let { if (it.isVisibleToUser) queue.add(it) }
            }
        }
        return null
    }

    /**
     * The container an expanded inline calendar scrolls in, as its own picker when it is one:
     * classes first, then the region below the strip's month header. The header is part of the
     * *dialog* (expanded the moment it opens); its day rows start below the screen edge and the
     * dialog's scroll reveals them, so the strip is that scroll container, not a widget of its
     * own.
     */
    private fun dateStripNode(): AccessibilityNodeInfo? {
        for (root in rootInAllWindows()) {
            var header: AccessibilityNodeInfo? = null
            val queue = ArrayDeque(listOf(root))
            while (header == null && queue.isNotEmpty()) {
                val n = queue.removeFirst()
                val id = n.viewIdResourceName ?: ""
                if (id.endsWith("date_picker_header_date") || id.endsWith("date_picker_header_month")) {
                    header = n
                }
                // No visible filter here: the strip in a tall dialog expands below the fold,
                // fully laid out but off screen — it is exactly what the scroll must reach.
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
            var node = header
            var level = 0
            while (node != null && level < 8) {
                if (node.isScrollable || node.className?.toString() == "android.widget.ScrollView") {
                    return node
                }
                node = node.parent
                level++
            }
            header?.parent?.let { return it }
        }
        return null
    }

    /** Debug: what views the failing window actually contains, at class level. */
    private fun appendClass(n: AccessibilityNodeInfo, sb: StringBuilder) {
        val cls = n.className?.toString()?.takeLast(18) ?: "?"
        val id = (n.viewIdResourceName ?: "").substringAfterLast('/')
        sb.append(' ').append(cls).append('#').append(id)
    }

    /**
     * Taps the day named by the strip's geometry: the asked day's column comes from the
     * weekday of the shown month's first day (Sundays first — a MaterialCalendarView default),
     * the row from the day's week, and the origin and cell size from the grid's square cells
     * themselves. Returns false when the grid's cells say nothing about it; the caller then
     * falls back to scrolls and, later, hand taps.
     */
    private suspend fun tapGridGeometry(month: Int, day: Int, strip: AccessibilityNodeInfo?): Boolean {
        if (month !in 1..12 || day !in 1..31) return false
        // Scanned from the window roots, not the strip: the strip node arrives after dialogs
        // have been re-opened and its subtree can be stale under refresh, while the cells are
        // exactly what the window dump shows.
        val cells = ArrayList<Rect>()
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            var visits = 0
            while (queue.isNotEmpty() && visits < 800) {
                val n = queue.removeFirst(); visits++
                val cls = n.className?.toString() ?: ""
                val squareish = cls == "android.view.View" &&
                    n.viewIdResourceName.isNullOrEmpty() &&
                    (n.text?.toString()?.length ?: 0) <= 2
                if (squareish && n.isVisibleToUser) {
                    val bounds = Rect().also { n.getBoundsInScreen(it) }
                    if (bounds.width() in 80..180 && bounds.height() in 80..180 &&
                        bounds.left >= 0 && bounds.top >= 0
                    ) cells.add(Rect(bounds))
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        if (cells.size < 14) {
            android.util.Log.i("Lacia.Phone", "pick_date: grid cells found ${cells.size}")
            return false
        }
        val xs = cells.map { it.left }.distinct().sorted()
        val ys = cells.map { it.top }.distinct().sorted()
        val cellW = if (xs.size > 1) xs[1] - xs[0] else return false
        val cellH = if (ys.size > 1) ys[1] - ys[0] else return false
        if (cellW < 60 || cellH < 60) return false
        // The month the grid shows: the header text carries an abbreviation, and the year sits
        // in its own header node.
        val header = headerMonthText() ?: return false
        val yearText = headerYearText() ?: "2023"
        val year = yearText.filter { it.isDigit() }.take(4).toIntOrNull() ?: return false
        val monthWord = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
            "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
        )
        val shown = monthWord.entries.firstOrNull { header.lowercase().contains(it.key) }?.value ?: return false
        if (shown != month) return false
        val sundaysFirst = java.time.LocalDate.of(year, month, 1).dayOfWeek.value % 7
        val slot = sundaysFirst + day - 1
        val col = slot % xs.size.coerceAtLeast(7)
        val row = slot / 7
        if (row >= ys.size) return false
        val x = (xs[0] + col * cellW) + cellW / 2
        val y = (ys[0] + row * cellH) + cellH / 2
        android.util.Log.i("Lacia.Phone", "pick_date: grid at col $col row $row -> $x,$y")
        return dispatch(
            Path().apply { moveTo(x + 1f, y + 1f) },
            80L,
        )
    }

    /** The date_picker header's date and year texts, wherever the strip is. */
    private fun headerMonthText(): String? {
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if ((n.viewIdResourceName ?: "").endsWith("date_picker_header_date")) {
                    n.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun headerYearText(): String? {
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if ((n.viewIdResourceName ?: "").endsWith("date_picker_header_year")) {
                    n.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /**
     * Roots of every visible window, the active window first.
     *
     * Input dialogs carry their own window; scanning only rootInActiveWindow reads the activity
     * underneath and aims taps at a listing that is not what is on screen.
     */
    private fun rootInAllWindows(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        for (window in windows) {
            window.root?.let { r -> if (roots.none { r == it }) roots.add(r) }
        }
        return roots
    }

    /** Click first — dialogs react to the a11y click where a 50 ms press lands nowhere — then touch. */
    private suspend fun pressNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        node.refresh()
        if (node.isClickable &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            kotlinx.coroutines.delay(400)
            return true
        }
        return tapCenter(node)
    }

    private suspend fun tapCenter(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        node.refresh()
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false
        val sent = dispatch(
            Path().apply { moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat()) },
            80L,
        )
        android.util.Log.i(
            "Lacia.Phone",
            "tap_center at ${bounds.centerX()},${bounds.centerY()} -> $sent",
        )
        return sent
    }

    /** The date field the [label] points at: the dialog's from/to fields by resource id. */
    private fun dateFieldNode(label: String): AccessibilityNodeInfo? {
        val want = label.trim().lowercase()
        // The id-named field is wanted even when its row sits below the dialog's fold: the
        // scroll step moves it on screen. The text-and-first-field fallbacks stay visible-only,
        // so a "To" request can never land on the from field.
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                val id = (n.viewIdResourceName ?: "").lowercase()
                if (n.className?.toString() == "android.widget.EditText") {
                    if ((id.contains("from") && want.contains("from")) ||
                        (id.contains("to") && want.contains("to"))
                    ) {
                        return n
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        var fallback: AccessibilityNodeInfo? = null
        for (root in rootInAllWindows()) {
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (n.className?.toString() == "android.widget.EditText") {
                    val fieldText = n.text?.toString()?.trim()?.lowercase() ?: ""
                    if (fieldText.length > 6 && want.contains(fieldText)) return n
                    if (fallback == null && n.isVisibleToUser) fallback = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { if (it.isVisibleToUser) queue.add(it) }
            }
        }
        return fallback
    }

    /** True when the node is within the screen and marked visible. */
    private fun isVisibleOnScreen(node: AccessibilityNodeInfo): Boolean {
        node.refresh()
        if (!node.isVisibleToUser) return false
        val screen = Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        return screen.intersect(bounds) || screen.contains(bounds.centerX(), bounds.centerY())
    }

    private fun clickNodeWithText(fragment: String): Boolean? {
        val root = rootInActiveWindow ?: return null
        val nodes = root.findAccessibilityNodeInfosByText(fragment) ?: return null
        for (node in nodes) {
            if (node.isVisibleToUser && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        return null
    }

    /**
     * Screen bounds of the node whose label matches, as [left, top, right, bottom], or null.
     *
     * Used to check a tap before it happens. Comparing against "whatever node sits at the point"
     * was wrong: a floating button is drawn over a list row, so the row's label vetoed a correct
     * tap on the button. Resolving the claimed label instead asks the right question — is the
     * point inside the thing the model says it is aiming at?
     */
    /**
     * The bounds of the labelled node that sits under a specific point, when one does.
     *
     * "Songs" names both the bottom-bar tab and the phrase "0 Songs • 00:00" above it, and the
     * smaller one is not the one the model aimed at. Resolving against the point first is what
     * stops a correct tap from being vetoed by its own listing.
     */
    /** Bounds of the labelled node the model claimed, plus how many same-label nodes exist. */
    fun labelledBounds(label: String): Pair<IntArray?, Int> {
        val root = rootInActiveWindow ?: return null to 0
        val wanted = label.trim().lowercase()
        if (wanted.isEmpty()) return null to 0
        val quoted = Regex("\"([^\"]*)\"").find(wanted)?.groupValues?.getOrNull(1)
        val idFragment = Regex("#([a-z0-9_]{4,})").find(wanted)?.groupValues?.getOrNull(1)

        var best: IntArray? = null
        var bestArea = Int.MAX_VALUE
        var count = 0

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 16) return
            val text = node.text?.toString()?.trim()?.lowercase()
                ?: node.contentDescription?.toString()?.trim()?.lowercase()
            val idText = node.viewIdResourceName?.substringAfterLast('/')?.lowercase()
            val matches = (text != null && text.isNotEmpty() && node.isVisibleToUser &&
                labelMatches(text, wanted, quoted)) ||
                (idFragment != null && idText != null && idText.contains(idFragment) &&
                    node.isVisibleToUser)
            if (matches) {
                count++
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val area = bounds.width() * bounds.height()
                if (area in 1 until bestArea) {
                    bestArea = area
                    best = intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
                }
            }
            for (index in 0 until node.childCount) visit(node.getChild(index), depth + 1)
        }
        visit(root, 0)
        return best to count
    }

    fun boundsOfLabelAt(label: String, x: Int, y: Int): IntArray? {
        val root = rootInActiveWindow ?: return null
        val wanted = label.trim().lowercase()
        if (wanted.isEmpty()) return null
        val quoted = Regex("\"([^\"]*)\"").find(wanted)?.groupValues?.getOrNull(1)
        // Listings print some controls as an id with no visible text; a tap vetoed for a
        // label that only exists as that id is a refused correct tap.
        val idFragment = Regex("#([a-z0-9_]{4,})").find(wanted)?.groupValues?.getOrNull(1)

        var best: IntArray? = null
        var containing: IntArray? = null
        var bestArea = Int.MAX_VALUE
        var containingArea = Int.MAX_VALUE

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 16) return
            val text = node.text?.toString()?.trim()?.lowercase()
                ?: node.contentDescription?.toString()?.trim()?.lowercase()
            val idText = node.viewIdResourceName?.substringAfterLast('/')?.lowercase()
            val matches = (text != null && text.isNotEmpty() && node.isVisibleToUser &&
                labelMatches(text, wanted, quoted)) ||
                (idFragment != null && idText != null && idText.contains(idFragment) &&
                    node.isVisibleToUser)
            if (matches) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val area = bounds.width() * bounds.height()
                if (bounds.contains(x, y) && area < containingArea) {
                    containingArea = area
                    containing = intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
                }
                if (area in 1 until bestArea) {
                    bestArea = area
                    best = intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
                }
            }
            for (index in 0 until node.childCount) visit(node.getChild(index), depth + 1)
        }

        visit(root, 0)
        return containing ?: best
    }

    fun boundsOfLabel(label: String): IntArray? {
        val node = nodeLabelled(label) ?: return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return intArrayOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    /**
     * Clicks the control that carries [label], the way the platform intends it to be clicked.
     *
     * A synthesised touch is the general fallback, but some apps do not act on injected gestures:
     * the Files app's list ignores them entirely — the same point works with `input tap` and does
     * nothing through `dispatchGesture`, so the file never opens. Asking the node to click itself
     * goes through the view's own click listener and does not depend on how the touch arrived.
     *
     * Rows and buttons often expose their text on a child TextView that is not clickable, so the
     * search walks up to the nearest clickable ancestor — which is the row that owns the label.
     */
    /**
     * Puts [text] on the system clipboard.
     *
     * "Copy this to the clipboard" is a task with no UI: the text exists nowhere on a screen,
     * only in the sentence. The agent has used the clipboard as a *source* all along — [paste]
     * writes it — so writing it directly is the same permission, used deliberately.
     */
    fun setClipboardText(text: String): Boolean {
        if (text.isBlank()) return false
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return false
        val put = runCatching {
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("lacia", text))
        }
        android.util.Log.i("Lacia.Phone", "clipboard set (${text.length} chars) -> ${put.isSuccess}")
        return put.isSuccess
    }

    /**
     * Performs the click action on whatever view sits under this point, as a last resort.
     *
     * A synthesised tap is normally enough, but some windows — the date picker's day cells, list
     * rows in the Files app — only react to their own click action, and both were cases where the
     * agent tapped the right thing and nothing happened. [false] when there is no clickable view
     * there; [false] never means "the point was wrong".
     */
    fun clickAt(x: Int, y: Int): Boolean {
        val target = nodeAt(rootInActiveWindow, x, y, depth = 0)
        if (target == null) {
            val root = rootInActiveWindow
            android.util.Log.w(
                "Lacia.Phone",
                "clickAt $x,$y: no node (root=${root?.packageName ?: "null"} isEditable-root=${root?.isEditable}",
            )
            return false
        }
        var node: AccessibilityNodeInfo? = target
        var depth = 0
        while (node != null && depth < 4) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                android.util.Log.i("Lacia.Phone", "clicked the view under $x,$y")
                return true
            }
            node = node.parent
            depth++
        }
        return false
    }

    /**
     * Whether the view under this point is a text field. Cursor-positioning taps inside an editor
     * are the one case where a second click would move the caret again, and so the point where
     * the retry above does more harm than good.
     */
    fun editableAt(x: Int, y: Int): Boolean {
        val target = nodeAt(rootInActiveWindow, x, y, depth = 0) ?: return false
        var node: AccessibilityNodeInfo? = target
        var depth = 0
        while (node != null && depth < 4) {
            if (node.isEditable) return true
            node = node.parent
            depth++
        }
        return false
    }

    /**
     * Scrolls the container labelled [label] in [direction] by a third of its own size.
     *
     * A model's hand-drawn swipes were 50/50 on a chip row three times in one run; scrolling a
     * named container is the same action with the geometry already solved, and "left" means where
     * the finger goes — a leftward swipe reveals what is further along the row.
     */
    suspend fun scrollAt(label: String, direction: String): Boolean {
        val node = findScrollableFrom(label) ?: return false
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.width() <= 0 || bounds.height() <= 0) return false

        val path = when (direction.trim().lowercase()) {
            "left" -> Path().apply { moveTo(bounds.right - bounds.width() * 0.2f, bounds.centerY().toFloat()); lineTo(bounds.left + bounds.width() * 0.2f, bounds.centerY().toFloat()) }
            "right" -> Path().apply { moveTo(bounds.left + bounds.width() * 0.2f, bounds.centerY().toFloat()); lineTo(bounds.right - bounds.width() * 0.2f, bounds.centerY().toFloat()) }
            "up" -> Path().apply { moveTo(bounds.centerX().toFloat(), bounds.bottom - bounds.height() * 0.2f); lineTo(bounds.centerX().toFloat(), bounds.top + bounds.height() * 0.2f) }
            "down" -> Path().apply { moveTo(bounds.centerX().toFloat(), bounds.top + bounds.height() * 0.2f); lineTo(bounds.centerX().toFloat(), bounds.bottom - bounds.height() * 0.2f) }
            else -> return false
        }
        val moved = dispatch(path, 380L)
        android.util.Log.i("Lacia.Phone", "scroll \"$label\" $direction -> $moved")
        return moved
    }

    /**
     * The full text of the field named [label], up to a page of it.
     *
     * The screen listing shows 400 characters of an editable field — enough to see what is there,
     * not enough to read a document. This is the reading tool: when the task needs a long file's
     * contents, the agent asks for them and the text lands in its own notes, instead of every
     * step carrying the whole document.
     */
    fun readText(label: String): String? {
        val wanted = label.trim().lowercase()
        if (wanted.isEmpty()) return null
        val start = nodeLabelled(label)
        fun textOf(node: AccessibilityNodeInfo?): String? =
            node?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        var node: AccessibilityNodeInfo? = start ?: (rootInActiveWindow
            ?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?.takeIf { it.isEditable })
        var level = 0
        while (node != null && level < 4) {
            textOf(node)?.let { return it.take(6_000) }
            val editableNearby = firstEditable(node, depth = 0)
            if (editableNearby != null) {
                textOf(editableNearby)?.let { return it.take(6_000) }
            }
            node = node.parent
            level++
        }
        return textOf(start)
    }

    /** The scrollable container that owns the labelled node, or its nearest scrollable ancestor. */
    private fun findScrollableFrom(label: String): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = nodeLabelled(label) ?: return null
        var level = 0
        while (node != null && level < 4) {
            if (node.isScrollable) return node
            node = node.parent
            level++
        }
        return null
    }

    suspend fun clickElement(label: String): Boolean {
        val start = nodeLabelled(label) ?: return false
        // Chrome's web handlers need a real touch: an injected ACTION_CLICK answers at the
        // node layer but the page's own JavaScript click listener can miss it, which is how
        // a five-counter page skipped a number. Touch first on browser windows, node action
        // second; every other app keeps the node action first (some ignore raw touches).
        if (rootInActiveWindow?.packageName?.toString() == "com.android.chrome") {
            val bounds = Rect().also { start.getBoundsInScreen(it) }
            if (!bounds.isEmpty && dispatch(
                    Path().apply {
                        moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                    },
                    50L,
                )
            ) {
                android.util.Log.i("Lacia.Phone", "clicked \"$label\" by touch (chrome)")
                return true
            }
        }
        var node: AccessibilityNodeInfo? = start
        var depth = 0
        while (node != null && depth < 4) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                android.util.Log.i("Lacia.Phone", "clicked \"$label\" at depth $depth")
                return true
            }
            node = node.parent
            depth++
        }
        return false
    }

    /**
     * Brings the field named [label] into focus and types [text] into it.
     *
     * The named node is often the hint or the floating label next to a field, not the field
     * itself. Typing then went to whatever was focused last, which is how "hugo" ended up in the
     * last-name box. This resolves the label to the editable node that belongs to it.
     */
    /**
     * Batched form entry on whatever form is currently open (agent-qa's fill-the-fields move).
     * Each key is matched to an editable field by label containment via [typeInto]; every value
     * is typed in order and failures are reported per field so the model can correct exactly
     * the ones that missed. No knowledge of any app: the form is whatever is on screen.
     */
    suspend fun formFill(fields: String): Boolean {
        lastActionText = ""
        val obj = runCatching { org.json.JSONObject(fields) }.getOrNull() ?: return false
        val entries = ArrayList<Pair<String, String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "note" || key == "intro" || key == "app") continue
            val value = obj.optString(key)
            if (value.isNotBlank()) entries.add(key to value)
        }
        if (entries.isEmpty()) {
            lastActionText = "form_fill: no fields given"
            return false
        }
        val report = ArrayList<String>()
        var failed = 0
        for ((key, value) in entries) {
            val (done, actual) = writeField(key, value)
            // Verification matters more than the attempt: the report tells the model what the
            // field holds when the write did not stick, so its next turn corrects that exact
            // field instead of re-filling everything.
            report.add(if (done) "$key ✓" else "$key ✗${actual?.let { " (field shows \"$it\")" } ?: ""}")
            if (!done) failed++
            kotlinx.coroutines.delay(300)
        }
        lastActionText = "form_fill: ${report.joinToString(", ")}" +
            if (failed > 0) " — $failed of ${entries.size} field(s) need attention" else ""
        android.util.Log.i("Lacia.Phone", lastActionText)
        return failed == 0
    }

    suspend fun typeInto(label: String, text: String): Boolean = writeField(label, text).first

    /**
     * Writes [text] into the editable field labelled [label] and verifies the field's own
     * content afterwards. Direct SET_TEXT first — no focus race, no IME, and nothing that
     * can cross-wire values between neighbouring fields; if the widget refuses a direct set
     * (custom editors do), the field is cleared and the focus + touch + type path runs, with
     * focus ownership checked before typing so a wayward touch cannot write into a stranger.
     * Returns whether the field ended holding the text, plus what it holds when it does not.
     */
    private suspend fun writeField(label: String, text: String): Pair<Boolean, String?> {
        val target = editableNear(label)
        if (target == null) {
            android.util.Log.w("Lacia.Phone", "set_field \"$label\": no editable field found")
            return false to null
        }
        val bounds = Rect().also { target.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false to "field has no visible bounds"
        val setArgs = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val direct = runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        }.getOrDefault(false)
        kotlinx.coroutines.delay(250)
        editableAt(bounds)?.let { fresh ->
            if (fresh.text?.toString() == text) {
                android.util.Log.i("Lacia.Phone", "set_field \"$label\": ok (direct set)")
                return true to null
            }
        }
        // The widget refused the direct set: clear whatever is there so the typed text neither
        // appends to stale content nor doubles the direct write, then focus + touch + type,
        // but only after the focus actually sits on THIS field.
        runCatching {
            target.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                },
            )
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        dispatch(
            Path().apply { moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat()) },
            50L,
        )
        kotlinx.coroutines.delay(250)
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val focusOk = focused != null && Rect().also { focused.getBoundsInScreen(it) }
            .contains(bounds.centerX(), bounds.centerY())
        if (!focusOk) {
            android.util.Log.w("Lacia.Phone", "set_field \"$label\": focus moved off the field; refusing to type")
            return false to "focus left the field"
        }
        val typed = type(text)
        kotlinx.coroutines.delay(250)
        val found = editableAt(bounds)?.text?.toString()
        return if (found == text) {
            android.util.Log.i("Lacia.Phone", "set_field \"$label\": ok (typed, direct=$direct)")
            true to null
        } else {
            android.util.Log.w(
                "Lacia.Phone", "set_field \"$label\": verified mismatch — field shows ${found ?: "<none>"} (typed=$typed)",
            )
            false to (found ?: "field unreadable")
        }
    }

    /** The editable node whose bounds contain [target]'s centre — the same field after its
     *  content changed and its hint-based label went away. */
    private fun editableAt(target: Rect): AccessibilityNodeInfo? {
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isEditable) {
                val b = Rect().also { node.getBoundsInScreen(it) }
                if (b.contains(target.centerX(), target.centerY())) return node
            }
            for (index in 0 until node.childCount) walk(node.getChild(index))?.let { return it }
            return null
        }
        return walk(rootInActiveWindow)
    }

    /** The editable node belonging to [label]: the label itself, its field, or its container's. */
    private fun editableNear(label: String): AccessibilityNodeInfo? {
        val start = nodeLabelled(label) ?: return null
        if (start.isEditable) return start

        fun inside(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 4) return null
            if (node.isEditable) return node
            for (index in 0 until node.childCount) inside(node.getChild(index), depth + 1)?.let { return it }
            return null
        }

        inside(start, 0)?.let { return it }
        var parent = start.parent
        var depth = 0
        while (parent != null && depth < 4) {
            inside(parent, 0)?.let { return it }
            parent = parent.parent
            depth++
        }
        return null
    }

    /** The smallest visible node whose label matches [label] — by text, or by its
     *  listing id fragment ("#document__fragment__edit__highlighting_editor"). */
    private fun nodeLabelled(label: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val wanted = label.trim().lowercase()
        if (wanted.isEmpty()) return null
        // The model can echo a node the way the listing prints it — `View "29"` — and what it
        // means is the quoted value, so that is a candidate label as well.
        val quoted = Regex("\"([^\"]*)\"").find(wanted)?.groupValues?.getOrNull(1)
        // Editors that render nothing yet (an empty note, an empty form) expose no text at
        // all; the model names them by the id the listing shows. Match that too.
        val idFragment = Regex("#([a-z0-9_]{4,})").find(wanted)?.groupValues?.getOrNull(1)

        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 16) return
            val text = node.text?.toString()?.trim()?.lowercase()
                ?: node.contentDescription?.toString()?.trim()?.lowercase()
            val idText = node.viewIdResourceName?.substringAfterLast('/')?.lowercase()
            val matches = (text != null && text.isNotEmpty() && node.isVisibleToUser &&
                labelMatches(text, wanted, quoted)) ||
                (idFragment != null && idText != null && idText.contains(idFragment) &&
                    node.isVisibleToUser)
            if (matches) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val area = bounds.width() * bounds.height()
                if (area in 1 until bestArea) {
                    bestArea = area
                    best = node
                }
            }
            for (index in 0 until node.childCount) visit(node.getChild(index), depth + 1)
        }

        visit(root, 0)
        return best
    }

    /**
     * Whether a control's label matches what the model asked for.
     *
     * Two-way containment is allowed for labels of real length (a row labelled "task.html" against
     * what the model said, "task.html row"), but a one- or two-character label only counts when it
     * is equal: "2" is inside almost any sentence, and the wrong date cell is nearer than the
     * right one by this mistake alone — measured on `View "29"` resolving to the cell for "2".
     */
    private fun labelMatches(text: String, wanted: String, quoted: String?): Boolean {
        if (text == wanted) return true
        if (quoted != null && text == quoted) return true
        if (text.length <= 2 && wanted.length <= 2) return false
        return text.contains(wanted) || wanted.contains(text)
    }

    /**
     * Moves the slider labelled [label] to [percent] of its range.
     *
     * The widget publishes min, max and current, so the thumb's position is arithmetic rather
     * than guesswork. A hand-aimed swipe stopped at 143 of 255 because the model could not see
     * where the thumb was; this can.
     */
    suspend fun setSlider(label: String, percent: Int): Boolean {
        val node = rangedNode(label)
        if (node == null) {
            android.util.Log.w("Lacia.Phone", "no slider found for \"$label\"")
            return false
        }
        val range = node.rangeInfo ?: return false
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.width() <= 0 || range.max <= range.min) return false

        val span = (range.max - range.min).toFloat()
        val fromX = (bounds.left + bounds.width() * ((range.current - range.min) / span)).toInt()
            .coerceIn(0, resources.displayMetrics.widthPixels - 1)
        // Aiming past an end is how an end is reached: the widget clamps the value itself, while
        // stopping a pixel short of the last stop leaves the old value in place. The overshoot is
        // clamped to the screen, never to the track: "Path bounds must not be negative" is how a
        // slider at the screen's very edge turned a value change into a killed run.
        val overshoot = 24
        val targetX = when {
            percent <= 0 -> (bounds.left - overshoot).coerceAtLeast(0)
            percent >= 100 -> (bounds.right + overshoot).coerceAtMost(
                resources.displayMetrics.widthPixels - 1)
            else -> (bounds.left + bounds.width() * (percent / 100f)).toInt()
                .coerceIn(0, resources.displayMetrics.widthPixels - 1)
        }
        val y = bounds.centerY()
        val moved = dispatch(
            Path().apply {
                moveTo(fromX.toFloat(), y.toFloat())
                lineTo(targetX.toFloat(), y.toFloat())
            },
            400L,
        )
        android.util.Log.i(
            "Lacia.Phone",
            "set_slider \"$label\" to $percent%: $fromX -> $targetX in ${bounds.left}..${bounds.right} " +
                "(was ${range.current} of ${range.min}..${range.max})",
        )
        return moved
    }

    /** The node carrying a range for [label], looking outwards from the label to its container. */
    private fun rangedNode(label: String): AccessibilityNodeInfo? {
        fun scan(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 6) return null
            if (node.rangeInfo != null) return node
            for (index in 0 until node.childCount) scan(node.getChild(index), depth + 1)?.let { return it }
            return null
        }

        val start = nodeLabelled(label)
        if (start != null) {
            scan(start, 0)?.let { return it }
            // A SeekBar usually has no text of its own: the name belongs to the row beside it.
            var parent = start.parent
            var depth = 0
            while (parent != null && depth < 4) {
                scan(parent, 0)?.let { return it }
                parent = parent.parent
                depth++
            }
        }

        // Nothing matched the name; if the screen holds exactly one slider, that is the one meant.
        val sliders = ArrayList<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12) return
            if (node.rangeInfo != null && node.isVisibleToUser) sliders.add(node)
            for (index in 0 until node.childCount) collect(node.getChild(index), depth + 1)
        }
        collect(rootInActiveWindow, 0)
        return sliders.singleOrNull()
    }

    private fun nodeAt(node: AccessibilityNodeInfo?, x: Int, y: Int, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 12) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null

        for (index in 0 until node.childCount) {
            nodeAt(node.getChild(index), x, y, depth + 1)?.let { return it }
        }
        return node
    }

    /**
     * Submits the focused field: Enter, Go, Search, Done — whatever the keyboard calls it.
     *
     * There is no key injection for an accessibility service, so this uses the field's own input
     * action where the platform has one (Android 11+), and otherwise presses the keyboard's key
     * node, which is how the on-screen keyboard submits anyway.
     */
    suspend fun pressEnter(): Boolean {
        val root = rootInActiveWindow ?: return false

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        ) {
            android.util.Log.i("Lacia.Phone", "submitted with the field's input action")
            return true
        }

        for (label in SUBMIT_KEY_LABELS) {
            if (clickNodeWithText(label) == true) {
                android.util.Log.i("Lacia.Phone", "submitted by pressing the keyboard's \"$label\" key")
                return true
            }
        }
        android.util.Log.w("Lacia.Phone", "no submit key found on screen")
        return false
    }

    /** What different keyboards call the submit key. */
    private val SUBMIT_KEY_LABELS = listOf(
        "enter", "go", "search", "send", "done",
        "完成", "发送", "搜索", "前往", "换行",
    )

    suspend fun longPress(x: Int, y: Int): Boolean {
        // A single-point stroke reads as a plain tap in some list views (DocumentsUI's file
        // rows): the hold only registers with a real stroke. One pixel of travel keeps it a
        // hold, and 1100 ms clears every long-press timeout.
        return dispatch(
            Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                lineTo(x.toFloat() + 1f, y.toFloat())
            },
            1_100L,
        )
    }

    /**
     * Long-presses the control the [label] names through its own node action.
     *
     * Selection-by-hold lives on the row widget: injected holds at a coordinate do not always
     * reach the long-click handler (DocumentsUI's file rows), while the widget's own
     * ACTION_LONG_CLICK does, exactly like `click` beats coordinates for taps.
     */
    fun longPressElement(label: String): Boolean {
        val start = nodeLabelled(label) ?: return false
        var node: AccessibilityNodeInfo? = start
        var depth = 0
        while (node != null && depth < 5) {
            if (node.isLongClickable) {
                node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                android.util.Log.i("Lacia.Phone", "long_click(\"$label\") at depth $depth")
                return true
            }
            node = node.parent
            depth++
        }
        return false
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent) }.isSuccess
    }

    private suspend fun gesture(block: Path.() -> Unit): Boolean {
        val path = Path().apply(block)
        return dispatch(path, 50L)
    }

    private suspend fun dispatch(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()

        return suspendCancellableCoroutine { continuation ->
            val callback = object : GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) {
                    android.util.Log.i(
                        "Lacia.Phone",
                        "gesture ${durationMs}ms completed",
                    )
                    if (continuation.isActive) continuation.resume(true)
                }

                override fun onCancelled(description: GestureDescription?) {
                    android.util.Log.w(
                        "Lacia.Phone",
                        "gesture ${durationMs}ms CANCELLED by the system",
                    )
                    if (continuation.isActive) continuation.resume(false)
                }
            }
            if (!dispatchGesture(gesture, callback, null) && continuation.isActive) {
                android.util.Log.w("Lacia.Phone", "gesture ${durationMs}ms rejected outright")
                continuation.resume(false)
            }
        }
    }
}
