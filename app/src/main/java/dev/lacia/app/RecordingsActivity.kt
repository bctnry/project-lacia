package dev.lacia.app

import android.content.Context
import android.content.Intent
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
import dev.lacia.app.peripheral.PublishedRecordings
import dev.lacia.app.peripheral.RemoteSession
import dev.lacia.app.peripheral.SessionFiles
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

    private val density: Float by lazy { resources.displayMetrics.density }
    /** True while a transfer is running, so completion can refresh the local list. */
    private var downloadActive = false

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

        sessionAdapter = SessionAdapter(this) { address, sessionId ->
            manager.syncSession(address, sessionId)
        }
        sessionList.layoutManager = LinearLayoutManager(this)
        sessionList.adapter = sessionAdapter
        sessionList.itemAnimator = null

        localAdapter = LocalAdapter(this, nameFor = { address -> manager.displayName(address) }) { uri ->
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "audio/wav")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
            }
        }
        localList.layoutManager = LinearLayoutManager(this)
        localList.adapter = localAdapter
        localList.itemAnimator = null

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

    private fun connectedDevice(): PeripheralManager.DeviceView? =
        manager.devices.value.firstOrNull { it.link == PeripheralManager.Link.CONNECTED }

    private fun render() {
        val device = connectedDevice()
        val refresh = findViewById<View>(R.id.recordings_refresh)
        val syncAll = findViewById<View>(R.id.recordings_sync_all)
        if (device == null) {
            deviceLine.text = getString(R.string.recordings_no_device)
            hintView.isVisible = true
            refresh.isEnabled = false
            syncAll.isEnabled = false
            refresh.alpha = 0.45f
            syncAll.alpha = 0.45f
            sessionAdapter.submit(emptyList(), null, emptySet(), emptySet(), "")
            emptyView.isVisible = true
            emptyView.text = getString(R.string.device_recordings_waiting)
            return
        }
        refresh.isEnabled = true
        syncAll.isEnabled = true
        refresh.alpha = 1f
        syncAll.alpha = 1f
        hintView.isVisible = false

        val snapshot = manager.sessionState.value[device.address]
        val capture = snapshot?.capture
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
    }

    /** MediaStore recordings, shown even with no device connected. */
    private fun loadLocal() {
        lifecycleScope.launch {
            val recordings = withContext(Dispatchers.IO) { published.all() }
            localAdapter.submit(recordings)
            localEmpty.isVisible = recordings.isEmpty()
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

    private fun rowContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (56 * density).toInt()
        setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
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
    ) : RecyclerView.Adapter<SessionAdapter.Holder>() {

        private var items: List<RemoteSession> = emptyList()
        private var download: PeripheralManager.DownloadView? = null
        private var localIds: Set<Long> = emptySet()
        private var skippedIds: Set<Long> = emptySet()
        private var address: String = ""

        inner class Holder(
            val row: LinearLayout,
            val title: TextView,
            val subtitle: TextView,
            val button: Button,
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

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val row = rowContainer()
            val (column, title, subtitle) = twoLines("", "")
            column.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(column)
            val button = Button(this@RecordingsActivity).apply {
                text = getString(R.string.device_recordings_sync)
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
                setBackgroundResource(R.drawable.onb_button_outline)
                isAllCaps = false
                minWidth = (72 * density).toInt()
            }
            row.addView(button)
            return Holder(row, title, subtitle, button)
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
            val showButton = !onPhone && !skipped && transfer == null
            holder.button.isVisible = showButton
            holder.button.setOnClickListener {
                onSync(address, session.id)
            }
        }
    }

    private inner class LocalAdapter(
        context: Context,
        private val nameFor: (String) -> String,
        private val onOpen: (android.net.Uri) -> Unit,
    ) : RecyclerView.Adapter<LocalAdapter.Holder>() {

        private var items: List<PublishedRecordings.LocalRecording> = emptyList()

        inner class Holder(
            val row: LinearLayout,
            val title: TextView,
            val subtitle: TextView,
        ) : RecyclerView.ViewHolder(row)

        fun submit(recordings: List<PublishedRecordings.LocalRecording>) {
            items = recordings
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val row = rowContainer().apply {
                setOnClickListener(null)
            }
            val (column, title, subtitle) = twoLines("", "")
            column.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            row.addView(column)
            return Holder(row, title, subtitle)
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
            holder.row.setOnClickListener { onOpen(recording.uri) }
        }
    }
}
