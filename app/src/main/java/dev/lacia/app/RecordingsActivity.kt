package dev.lacia.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.lacia.app.peripheral.PeripheralManager
import dev.lacia.app.peripheral.PeripheralStore
import dev.lacia.app.peripheral.PublishedRecordings
import dev.lacia.app.peripheral.RemoteSession
import dev.lacia.app.peripheral.SessionFiles
import dev.lacia.app.peripheral.SpeechEnhancer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The sidecar's sessions on top (sync on demand), the copies already on this
 * phone below (offline, tappable). Both are scrolling RecyclerViews with fixed
 * extents, so a day of recordings never stretches the page.
 */
class RecordingsActivity : ComponentActivity() {

    private val manager: PeripheralManager by lazy {
        (application as LaciaApplication).peripherals
    }
    private val files: SessionFiles by lazy { SessionFiles(this) }
    private val published: PublishedRecordings by lazy { PublishedRecordings(this) }

    private lateinit var deviceLine: TextView
    private lateinit var emptyView: TextView
    private lateinit var hintView: TextView
    private lateinit var sessionList: RecyclerView
    private lateinit var localList: RecyclerView
    private lateinit var localEmpty: TextView

    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var localAdapter: LocalAdapter

    private val store: PeripheralStore by lazy { PeripheralStore(this) }
    private lateinit var captureSwitch: android.widget.Switch
    private var syncingCapture = false
    private lateinit var denoiseSwitch: android.widget.Switch
    private lateinit var modelGtcrn: Button
    private lateinit var modelDpdfnet: Button
    private lateinit var enhanceNote: TextView

    private val density: Float by lazy { resources.displayMetrics.density }
    /** True while a transfer is running, so completion can refresh the local list. */
    private var downloadActive = false

    // ---- multi-select ----

    /** Only one list at a time; a second long-press elsewhere switches lists. */
    private enum class SelectionTarget { DEVICE, LOCAL }

    private var selecting: SelectionTarget? = null
    private val selectedSessions = LinkedHashSet<Long>()
    /** Local rows are keyed by their MediaStore URI, which is stable across reloads. */
    private val selectedFiles = LinkedHashSet<String>()

    private lateinit var deviceSelectionBar: View
    private lateinit var localSelectionBar: View
    private lateinit var deviceSelectionCount: TextView
    private lateinit var localSelectionCount: TextView
    private lateinit var deviceSelectAll: Button
    private lateinit var localSelectAll: Button

    /** Last list handed to the local adapter, so bulk delete can resolve a URI. */
    private var localItems: List<PublishedRecordings.LocalRecording> = emptyList()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recordings)
        DisplayInsets.applyToRoot(this, findViewById(R.id.recordings_root))

        deviceLine = findViewById(R.id.recordings_device)
        emptyView = findViewById(R.id.recordings_empty)
        hintView = findViewById(R.id.recordings_hint)
        sessionList = findViewById(R.id.recordings_sessions_list)
        localList = findViewById(R.id.recordings_local_list)
        localEmpty = findViewById(R.id.recordings_local_empty)

        sessionAdapter = SessionAdapter(
            this,
            onSync = { address, sessionId -> manager.syncSession(address, sessionId) },
            onToggle = { sessionId -> toggleSession(sessionId) },
        )
        sessionList.layoutManager = LinearLayoutManager(this)
        sessionList.adapter = sessionAdapter
        sessionList.itemAnimator = null

        localAdapter = LocalAdapter(
            this,
            nameFor = { address -> manager.displayName(address) },
            onOpen = { uri ->
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "audio/wav")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                }
            },
            onDelete = { recording -> confirmDelete(recording) },
            onToggle = { key -> toggleFile(key) },
        )
        localList.layoutManager = LinearLayoutManager(this)
        localList.adapter = localAdapter
        localList.itemAnimator = null

        deviceSelectionBar = findViewById(R.id.recordings_device_selection)
        localSelectionBar = findViewById(R.id.recordings_local_selection)
        deviceSelectionCount = deviceSelectionBar.findViewById(R.id.selection_count)
        localSelectionCount = localSelectionBar.findViewById(R.id.selection_count)
        deviceSelectAll = deviceSelectionBar.findViewById(R.id.selection_all)
        localSelectAll = localSelectionBar.findViewById(R.id.selection_all)
        deviceSelectAll.setOnClickListener { toggleSelectAll(SelectionTarget.DEVICE) }
        localSelectAll.setOnClickListener { toggleSelectAll(SelectionTarget.LOCAL) }
        deviceSelectionBar.findViewById<View>(R.id.selection_delete).setOnClickListener {
            confirmDeleteSessions()
        }
        localSelectionBar.findViewById<View>(R.id.selection_delete).setOnClickListener {
            confirmDeleteFiles()
        }
        deviceSelectionBar.findViewById<View>(R.id.selection_cancel).setOnClickListener { exitSelection() }
        localSelectionBar.findViewById<View>(R.id.selection_cancel).setOnClickListener { exitSelection() }

        captureSwitch = findViewById(R.id.recordings_capture_switch)
        captureSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingCapture) return@setOnCheckedChangeListener
            connectedDevice()?.let { manager.setCapture(it.address, checked) }
        }

        denoiseSwitch = findViewById(R.id.recordings_denoise_switch)
        modelGtcrn = findViewById(R.id.recordings_model_gtcrn)
        modelDpdfnet = findViewById(R.id.recordings_model_dpdfnet)
        enhanceNote = findViewById(R.id.recordings_enhance_note)

        denoiseSwitch.isChecked = store.denoiseRecordings
        denoiseSwitch.setOnCheckedChangeListener { _, checked ->
            store.denoiseRecordings = checked
            renderEnhancement()
        }
        modelGtcrn.setOnClickListener { chooseModel(SpeechEnhancer.Model.GTCRN) }
        modelDpdfnet.setOnClickListener { chooseModel(SpeechEnhancer.Model.DPDFNET) }
        renderEnhancement()

        findViewById<View>(R.id.recordings_back).setOnClickListener { finish() }
        findViewById<View>(R.id.recordings_refresh).setOnClickListener {
            connectedDevice()?.let { manager.requestSessionList(it.address) }
        }
        findViewById<View>(R.id.recordings_sync_all).setOnClickListener {
            connectedDevice()?.let { manager.syncPending(it.address) }
        }

        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { manager.devices.collect { render() } }
                launch {
                    manager.sessionState.collect { state ->
                        val active = state.values.any { it.download != null }
                        if (downloadActive && !active) {
                            // A transfer just finished and was published; show it below.
                            loadLocal()
                        }
                        downloadActive = active
                        render()
                    }
                }
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        loadLocal()
    }

    /** Paints the two model chips and says when the chosen one is not installed. */
    private fun renderEnhancement() {
        val selected = manager.enhancementModel()
        paintChip(modelGtcrn, selected == SpeechEnhancer.Model.GTCRN)
        paintChip(modelDpdfnet, selected == SpeechEnhancer.Model.DPDFNET)
        val enabled = store.denoiseRecordings
        modelGtcrn.isEnabled = enabled
        modelDpdfnet.isEnabled = enabled
        modelGtcrn.alpha = if (enabled) 1f else 0.45f
        modelDpdfnet.alpha = if (enabled) 1f else 0.45f

        val available = manager.enhancementAvailable(selected)
        enhanceNote.isVisible = enabled && !available
        enhanceNote.text = getString(R.string.recordings_denoise_unavailable)
    }

    private fun paintChip(chip: Button, selected: Boolean) {
        if (selected) {
            chip.setBackgroundResource(R.drawable.onb_button)
            chip.setTextColor(ContextCompat.getColor(this, R.color.onb_on_primary))
        } else {
            chip.setBackgroundResource(R.drawable.onb_button_outline)
            chip.setTextColor(ContextCompat.getColor(this, R.color.onb_text_primary))
        }
    }

    private fun chooseModel(model: SpeechEnhancer.Model) {
        if (store.enhancementModel == model.wire) return
        store.enhancementModel = model.wire
        renderEnhancement()
    }

    private fun confirmDelete(recording: PublishedRecordings.LocalRecording) {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.recordings_delete_title)
            .setMessage(
                getString(
                    R.string.recordings_delete_message,
                    recording.displayName.removeSuffix(".wav"),
                ),
            )
            .setPositiveButton(R.string.recordings_delete_confirm) { _, _ ->
                lifecycleScope.launch {
                    val gone = withContext(Dispatchers.IO) { published.delete(recording.uri) }
                    if (gone) {
                        // The private raw copy belongs to this recording only; its
                        // reason to exist went with the published file.
                        manager.forgetRawCopy(recording.address, recording.sessionId)
                        loadLocal()
                    }
                }
            }
            .setNegativeButton(R.string.recordings_delete_cancel, null)
            .show()
    }

    // ---- multi-select ----

    /**
     * Enters or extends a selection. Long-press opens the bar with that row
     * already picked; taps afterwards toggle. A selection that empties itself
     * leaves the mode, because an empty bar with a Delete button is a trap.
     */
    private fun toggleSession(sessionId: Long) {
        if (selecting != SelectionTarget.DEVICE) {
            selecting = SelectionTarget.DEVICE
            selectedFiles.clear()
            selectedSessions.clear()
            selectedSessions.add(sessionId)
            renderSelection()
            return
        }
        if (!selectedSessions.remove(sessionId)) selectedSessions.add(sessionId)
        if (selectedSessions.isEmpty()) selecting = null
        renderSelection()
    }

    private fun toggleFile(key: String) {
        if (selecting != SelectionTarget.LOCAL) {
            selecting = SelectionTarget.LOCAL
            selectedSessions.clear()
            selectedFiles.clear()
            selectedFiles.add(key)
            renderSelection()
            return
        }
        if (!selectedFiles.remove(key)) selectedFiles.add(key)
        if (selectedFiles.isEmpty()) selecting = null
        renderSelection()
    }

    private fun exitSelection() {
        if (selecting == null && selectedSessions.isEmpty() && selectedFiles.isEmpty()) return
        selecting = null
        selectedSessions.clear()
        selectedFiles.clear()
        renderSelection()
    }

    /** Sessions that may be erased: everything listed except the one in flight. */
    private fun selectableSessions(): List<RemoteSession> {
        val device = connectedDevice() ?: return emptyList()
        val snapshot = manager.sessionState.value[device.address] ?: return emptyList()
        val inFlight = snapshot.download?.sessionId
        return snapshot.sessions.filter { it.id != inFlight }
    }

    private fun toggleSelectAll(target: SelectionTarget) {
        when (target) {
            SelectionTarget.DEVICE -> {
                val all = selectableSessions().map { it.id }
                if (all.isNotEmpty() && selectedSessions.containsAll(all)) {
                    selectedSessions.clear()
                } else {
                    selectedSessions.clear()
                    selectedSessions.addAll(all)
                }
            }
            SelectionTarget.LOCAL -> {
                val all = localItems.map { it.uri.toString() }
                if (all.isNotEmpty() && selectedFiles.containsAll(all)) {
                    selectedFiles.clear()
                } else {
                    selectedFiles.clear()
                    selectedFiles.addAll(all)
                }
            }
        }
        if (selecting == target && selectedSessions.isEmpty() && selectedFiles.isEmpty()) {
            // "Select all" on an empty list is the same as cancelling.
            selecting = null
        }
        renderSelection()
    }

    /** The whole bar's state, adapters included; cheap, so it runs on every toggle. */
    private fun renderSelection() {
        val target = selecting
        deviceSelectionBar.isVisible = target == SelectionTarget.DEVICE
        localSelectionBar.isVisible = target == SelectionTarget.LOCAL
        if (target == SelectionTarget.DEVICE) {
            deviceSelectionCount.text =
                getString(R.string.recordings_selection_count, selectedSessions.size)
            val all = selectableSessions().map { it.id }
            val every = all.isNotEmpty() && selectedSessions.containsAll(all)
            deviceSelectAll.text = getString(
                if (every) R.string.recordings_select_none else R.string.recordings_select_all,
            )
        }
        if (target == SelectionTarget.LOCAL) {
            localSelectionCount.text =
                getString(R.string.recordings_selection_count, selectedFiles.size)
            val all = localItems.map { it.uri.toString() }
            val every = all.isNotEmpty() && selectedFiles.containsAll(all)
            localSelectAll.text = getString(
                if (every) R.string.recordings_select_none else R.string.recordings_select_all,
            )
        }
        sessionAdapter.submitSelection(target == SelectionTarget.DEVICE, selectedSessions)
        localAdapter.submitSelection(target == SelectionTarget.LOCAL, selectedFiles)
    }

    /** Deletes the picked session files from the phone (and their raw copies). */
    private fun confirmDeleteFiles() {
        val picked = localItems.filter { selectedFiles.contains(it.uri.toString()) }
        if (picked.isEmpty()) {
            exitSelection()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.recordings_delete_multi_title)
            .setMessage(getString(R.string.recordings_delete_multi_message, picked.size))
            .setPositiveButton(R.string.recordings_delete_confirm) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        picked.forEach { recording ->
                            if (published.delete(recording.uri)) {
                                // The private raw copy belongs to this recording
                                // only; its reason to exist went with it.
                                manager.forgetRawCopy(recording.address, recording.sessionId)
                            }
                        }
                    }
                    exitSelection()
                    loadLocal()
                }
            }
            .setNegativeButton(R.string.recordings_delete_cancel, null)
            .show()
    }

    /** Erases the picked sessions from the sidecar's card; phones copies stay. */
    private fun confirmDeleteSessions() {
        val device = connectedDevice()
        val ids = selectedSessions.toList()
        if (device == null || ids.isEmpty()) {
            exitSelection()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.recordings_delete_device_title)
            .setMessage(
                getString(
                    R.string.recordings_delete_device_message,
                    ids.size,
                    device.name.ifEmpty { device.address },
                ),
            )
            .setPositiveButton(R.string.recordings_delete_confirm) { _, _ ->
                ids.forEach { manager.deleteRemoteSession(device.address, it) }
                exitSelection()
            }
            .setNegativeButton(R.string.recordings_delete_cancel, null)
            .show()
    }

    private fun connectedDevice(): PeripheralManager.DeviceView? =
        manager.devices.value.firstOrNull { it.link == PeripheralManager.Link.CONNECTED }

    private fun render() {
        val device = connectedDevice()
        val refresh = findViewById<View>(R.id.recordings_refresh)
        val syncAll = findViewById<View>(R.id.recordings_sync_all)
        if (device == null) {
            // Nothing to select from once the link is gone.
            if (selecting == SelectionTarget.DEVICE) exitSelection()
            deviceLine.text = getString(R.string.recordings_no_device)
            hintView.isVisible = true
            refresh.isEnabled = false
            syncAll.isEnabled = false
            refresh.alpha = 0.45f
            syncAll.alpha = 0.45f
            captureSwitch.isChecked = false
            captureSwitch.isEnabled = false
            sessionAdapter.submit(emptyList(), null, emptySet(), emptySet(), "")
            emptyView.isVisible = true
            emptyView.text = getString(R.string.device_recordings_waiting)
            return
        }
        captureSwitch.isEnabled = true
        refresh.isEnabled = true
        syncAll.isEnabled = true
        refresh.alpha = 1f
        syncAll.alpha = 1f
        hintView.isVisible = false

        val snapshot = manager.sessionState.value[device.address]
        val capture = snapshot?.capture
        // The switch mirrors the device's own REC state, so it cannot drift.
        val listening = capture == null || capture.state != "off"
        syncingCapture = true
        captureSwitch.isChecked = listening
        syncingCapture = false
        deviceLine.text = buildString {
            append(device.name.ifEmpty { device.address })
            if (capture != null) {
                append(" · ")
                append(
                    getString(
                        R.string.device_capture_line,
                        captureStateText(capture.state),
                        formatBytes(capture.freeKb * 1024),
                    ),
                )
            }
        }

        val sessions = snapshot?.sessions.orEmpty()
        // One MediaStore query for the device folder beats one per row; the
        // private file check stays as the fallback for in-flight copies.
        val publishedSizes = published.sizesFor(device.address)
        val local = sessions
            .filter { session ->
                val publishedSize = publishedSizes[session.id]
                (publishedSize != null && publishedSize >= session.bytes) ||
                    files.isComplete(device.address, session.id, session.bytes)
            }
            .map { it.id }
            .toSet()

        sessionAdapter.submit(
            sessions, snapshot?.download, local, snapshot?.skipped.orEmpty(), device.address,
        )
        emptyView.isVisible = sessions.isEmpty()
        emptyView.text = getString(
            if (snapshot?.listed == true) R.string.device_recordings_empty else R.string.device_recordings_waiting,
        )
        snapshot?.lastError?.let {
            emptyView.isVisible = true
            emptyView.text = getString(R.string.device_recordings_failed, it)
        }

        // A session that vanished (deleted, evicted) must not stay selected, or
        // the count would promise a deletion that can no longer happen.
        val listed = sessions.map { it.id }.toSet()
        if (selectedSessions.retainAll(listed) && selecting == SelectionTarget.DEVICE) {
            if (selectedSessions.isEmpty()) selecting = null
        }
        renderSelection()
    }

    /** MediaStore recordings, shown even with no device connected. */
    private fun loadLocal() {
        lifecycleScope.launch {
            val recordings = withContext(Dispatchers.IO) { published.all() }
            localItems = recordings
            localAdapter.submit(recordings)
            localEmpty.isVisible = recordings.isEmpty()
            if (selecting == SelectionTarget.LOCAL) {
                selectedFiles.retainAll(recordings.map { it.uri.toString() }.toSet())
                if (selectedFiles.isEmpty()) selecting = null
            }
            renderSelection()
        }
    }

    private fun captureStateText(state: String): String = when (state) {
        "listening" -> getString(R.string.device_capture_listening)
        "recording" -> getString(R.string.device_capture_recording)
        "fault" -> getString(R.string.device_capture_fault)
        else -> getString(R.string.device_capture_off)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> "%.1f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000L -> "%.0f KB".format(bytes / 1_000.0)
        else -> "$bytes B"
    }

    private fun formatWhen(startUtc: Long): String {
        if (startUtc <= 0) return getString(R.string.device_recordings_unknown_time)
        val format = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        return format.format(java.util.Date(startUtc * 1000))
    }

    // ---- rows ----

    /**
     * A row's root. It carries explicit MATCH_PARENT width because
     * RecyclerView 1.3's default is WRAP_CONTENT, which sized each row to its
     * own text — that is why the Sync buttons landed at a different x per row
     * instead of forming a column at the right edge.
     */
    private fun rowContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (56 * density).toInt()
        setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT,
            RecyclerView.LayoutParams.WRAP_CONTENT,
        )
    }

    /**
     * The fixed box every row's trailing control (Sync / Delete / check) sits in.
     * The height is the touch target, so the text-only Delete gets a taller one
     * than the outlined Sync button; both are centred, so their edges still line
     * up as a column.
     */
    private fun trailingSlot(heightDp: Int = 34) =
        LinearLayout.LayoutParams((76 * density).toInt(), (heightDp * density).toInt())

    /** The check mark shown in the trailing slot while a row is picked. */
    private fun selectionMark(): TextView = TextView(this).apply {
        text = "\u2713"
        textSize = 18f
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(context, R.color.onb_primary))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }

    private fun selectedBackground(row: View, selected: Boolean) {
        if (selected) {
            row.setBackgroundResource(R.drawable.config_row_selected)
            val pad = (8 * density).toInt()
            row.setPadding(pad, 0, pad, 0)
        } else {
            row.setBackgroundColor(Color.TRANSPARENT)
            row.setPadding(0, 0, 0, 0)
        }
    }

    private fun twoLines(titleText: String, subtitleText: String): Triple<LinearLayout, TextView, TextView> {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = TextView(this).apply {
            text = titleText
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
        }
        val subtitle = TextView(this).apply {
            text = subtitleText
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
        }
        column.addView(title)
        column.addView(subtitle)
        return Triple(column, title, subtitle)
    }

    private inner class SessionAdapter(
        context: Context,
        private val onSync: (String, Long) -> Unit,
        /** Long-press and, while selecting, a tap: both go to the same toggle. */
        private val onToggle: (Long) -> Unit,
    ) : RecyclerView.Adapter<SessionAdapter.Holder>() {

        private var items: List<RemoteSession> = emptyList()
        private var download: PeripheralManager.DownloadView? = null
        private var localIds: Set<Long> = emptySet()
        private var skippedIds: Set<Long> = emptySet()
        private var address: String = ""
        private var selectionActive = false
        private var picked: Set<Long> = emptySet()

        inner class Holder(
            val row: LinearLayout,
            val title: TextView,
            val subtitle: TextView,
            val button: Button,
            val check: TextView,
        ) : RecyclerView.ViewHolder(row)

        fun submit(
            sessions: List<RemoteSession>,
            transfer: PeripheralManager.DownloadView?,
            local: Set<Long>,
            skipped: Set<Long>,
            deviceAddress: String,
        ) {
            items = sessions
            download = transfer
            localIds = local
            skippedIds = skipped
            address = deviceAddress
            notifyDataSetChanged()
        }

        fun submitSelection(active: Boolean, selected: Set<Long>) {
            val snapshot = HashSet(selected)
            if (selectionActive == active && picked == snapshot) return
            selectionActive = active
            picked = snapshot
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val row = rowContainer()
            val (column, title, subtitle) = twoLines("", "")
            column.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(column)
            val button = Button(this@RecordingsActivity).apply {
                text = getString(R.string.device_recordings_sync)
                textSize = 13f
                isAllCaps = false
                minWidth = 0
                minHeight = 0
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
                setBackgroundResource(R.drawable.onb_button_outline)
            }
            // The trailing slot is fixed whatever sits in it, so the column of
            // controls stays a column instead of following each row's text.
            row.addView(button, trailingSlot())
            val check = selectionMark()
            row.addView(check, trailingSlot())
            return Holder(row, title, subtitle, button, check)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val session = items[position]
            holder.title.text = getString(
                R.string.device_recordings_row, session.id, formatWhen(session.startUtc),
            )
            val transfer = download?.takeIf { it.sessionId == session.id }
            val onPhone = localIds.contains(session.id)
            val skipped = skippedIds.contains(session.id)
            holder.subtitle.text = when {
                transfer != null && transfer.total > 0 ->
                    getString(R.string.device_recordings_progress, (transfer.received * 100 / transfer.total).toInt())
                onPhone -> getString(R.string.device_recordings_on_phone)
                skipped -> getString(R.string.device_recordings_skipped)
                else -> getString(
                    R.string.device_recordings_detail,
                    session.durationMs / 1000,
                    formatBytes(session.bytes),
                )
            }
            // The session being streamed is not offered for selection: deleting
            // the file under an active transfer would strand the transfer.
            val inFlight = transfer != null
            val selected = selectionActive && picked.contains(session.id)
            selectedBackground(holder.row, selected)
            holder.check.isVisible = selected
            holder.button.isVisible = !selectionActive && !onPhone && !skipped && !inFlight
            holder.button.setOnClickListener { onSync(address, session.id) }
            holder.row.setOnClickListener(
                if (selectionActive && !inFlight) View.OnClickListener { onToggle(session.id) } else null,
            )
            holder.row.setOnLongClickListener(
                if (inFlight) {
                    null
                } else {
                    View.OnLongClickListener {
                        onToggle(session.id)
                        true
                    }
                },
            )
        }
    }

    private inner class LocalAdapter(
        context: Context,
        private val nameFor: (String) -> String,
        private val onOpen: (android.net.Uri) -> Unit,
        private val onDelete: (PublishedRecordings.LocalRecording) -> Unit,
        /** Long-press and, while selecting, a tap. */
        private val onToggle: (String) -> Unit,
    ) : RecyclerView.Adapter<LocalAdapter.Holder>() {

        private var items: List<PublishedRecordings.LocalRecording> = emptyList()
        private var selectionActive = false
        private var picked: Set<String> = emptySet()

        inner class Holder(
            val row: LinearLayout,
            val title: TextView,
            val subtitle: TextView,
            val delete: TextView,
            val check: TextView,
        ) : RecyclerView.ViewHolder(row)

        fun submit(recordings: List<PublishedRecordings.LocalRecording>) {
            items = recordings
            notifyDataSetChanged()
        }

        fun submitSelection(active: Boolean, selected: Set<String>) {
            val snapshot = HashSet(selected)
            if (selectionActive == active && picked == snapshot) return
            selectionActive = active
            picked = snapshot
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val row = rowContainer()
            val (column, title, subtitle) = twoLines("", "")
            column.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            row.addView(column)
            val delete = TextView(this@RecordingsActivity).apply {
                text = getString(R.string.recordings_local_delete)
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.onb_error))
                gravity = Gravity.CENTER
            }
            row.addView(delete, trailingSlot(heightDp = 44))
            val check = selectionMark()
            row.addView(check, trailingSlot())
            return Holder(row, title, subtitle, delete, check)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val recording = items[position]
            // The file name is the session id the sidecar assigned; several
            // recordings come from the same peripheral, so the peripheral name
            // alone would make every row look identical.
            holder.title.text = recording.displayName.removeSuffix(".wav")
            holder.subtitle.text = getString(
                R.string.recordings_local_row,
                nameFor(recording.address),
                formatWhen(recording.recordedAtSeconds),
                formatBytes(recording.sizeBytes),
            )
            val key = recording.uri.toString()
            val selected = selectionActive && picked.contains(key)
            selectedBackground(holder.row, selected)
            holder.check.isVisible = selected
            holder.delete.isVisible = !selectionActive
            holder.delete.setOnClickListener { onDelete(recording) }
            holder.row.setOnClickListener {
                if (selectionActive) onToggle(key) else onOpen(recording.uri)
            }
            holder.row.setOnLongClickListener {
                onToggle(key)
                true
            }
        }
    }
}
