package dev.lacia.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.lacia.app.peripheral.PeripheralCapability
import dev.lacia.app.peripheral.PeripheralManager
import dev.lacia.app.peripheral.PeripheralStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The screen where the phone and its hardware companions meet. Everything shown
 * lives in the application-owned [PeripheralManager]; opening and closing this
 * screen never interrupts a link. Scanning runs only while this screen can see the
 * results, which is also where the "why is nothing happening" notices belong
 * (Bluetooth off, permission missing, nothing advertising).
 */
class DevicesActivity : ComponentActivity() {

    private val manager: PeripheralManager by lazy {
        (application as LaciaApplication).peripherals
    }
    private val store: PeripheralStore by lazy { PeripheralStore(this) }

    private lateinit var noticeView: TextView
    private lateinit var savedContainer: LinearLayout
    private lateinit var savedEmpty: TextView
    private lateinit var scanButton: Button
    private lateinit var scanEmpty: TextView
    private lateinit var scanContainer: LinearLayout

    /** Which saved rows are open. Survives the re-renders BLE events cause. */
    private val expanded = mutableSetOf<String>()

    /** Set while a gain slider is under the finger; re-rendering would drop the drag. */
    private var draggingGainFor: String? = null
    private var gainJob: Job? = null

    private val density: Float by lazy { resources.displayMetrics.density }

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.any { it }) {
            setNotice(null)
            toggleScan()
        } else {
            setNotice(getString(R.string.device_needs_permissions))
        }
    }

    private val enableBluetooth = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { if (manager.bluetoothEnabled) toggleScan() }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_devices)
        DisplayInsets.applyToRoot(this, findViewById(R.id.devices_root))

        noticeView = findViewById(R.id.devices_notice)
        savedContainer = findViewById(R.id.devices_saved_container)
        savedEmpty = findViewById(R.id.devices_saved_empty)
        scanButton = findViewById(R.id.devices_scan_button)
        scanEmpty = findViewById(R.id.devices_scan_empty)
        scanContainer = findViewById(R.id.devices_scan_container)

        findViewById<View>(R.id.devices_back).setOnClickListener { finish() }
        scanButton.setOnClickListener { toggleScan() }

        val skipWeak = findViewById<android.widget.Switch>(R.id.devices_skip_weak_switch)
        skipWeak.isChecked = store.skipWeakRecordings
        skipWeak.setOnCheckedChangeListener { _, checked ->
            store.skipWeakRecordings = checked
        }

        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // The screen closes mid-scan; stopping there is the polite thing
                // and keeps the adapter's radio budget for the wake service.
                launch { manager.scanning.collect { render() } }
                launch { manager.devices.collect { render() } }
                launch { manager.scanResults.collect { render() } }
            }
        }
        manager.refreshNames()
    }

    override fun onStop() {
        super.onStop()
        if (manager.scanning.value) manager.stopScan()
    }

    private fun toggleScan() {
        if (manager.scanning.value) {
            manager.stopScan()
            setNotice(null)
            return
        }
        if (!manager.bluetoothEnabled) {
            setNotice(getString(R.string.device_bluetooth_off))
            enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        if (!manager.hasScanPermission || !manager.hasConnectPermission) {
            setNotice(getString(R.string.device_needs_permissions))
            permissionRequest.launch(neededPermissions())
            return
        }
        setNotice(null)
        manager.startScan()
    }

    /** Both Bluetooth permissions at once; a single ask is what the user sees. */
    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Transient result of the last action here; the state stays in the manager. */
    private fun setNotice(text: String?) {
        noticeView.text = text.orEmpty()
        noticeView.isVisible = !text.isNullOrEmpty()
    }

    private fun render() {
        renderSaved()
        renderScan()
        scanButton.text = getString(
            if (manager.scanning.value) R.string.device_scan_stop else R.string.device_scan_start,
        )
    }


    private fun renderSaved() {
        // A rebuild replaces the SeekBar, which cancels the drag the user is
        // in the middle of. BLE events keep arriving; the row updates after
        // the finger lifts instead.
        if (draggingGainFor != null) return
        val saved = store.saved()
        val views = manager.devices.value
        val savedByAddress = saved.associateBy { it.address }
        val rows = views.filter { savedByAddress.containsKey(it.address) }

        savedEmpty.isVisible = rows.isEmpty()
        savedContainer.removeAllViewsExcept(savedEmpty)

        for (view in rows) {
            savedContainer.addView(
                savedRow(view),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun statusLine(view: PeripheralManager.DeviceView): CharSequence {
        val base = when (view.link) {
            PeripheralManager.Link.CONNECTED -> getString(R.string.device_state_connected)
            PeripheralManager.Link.CONNECTING -> getString(R.string.device_state_connecting)
            PeripheralManager.Link.RECONNECTING ->
                if (view.stale) getString(R.string.device_signal_lost)
                else getString(R.string.device_state_retrying)
            PeripheralManager.Link.DISCONNECTED -> getString(R.string.device_state_disconnected)
        }
        val state = view.state ?: return base
        if (state.batteryPercent == null) return base
        return getString(R.string.device_state_battery, base, state.batteryPercent)
    }

    private fun savedRow(view: PeripheralManager.DeviceView): View {
        val isOpen = synchronized(expanded) { view.address in expanded }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (56 * density).toInt()
            setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        }

        val disclosure = android.widget.ImageView(this).apply {
            setImageResource(
                if (isOpen) R.drawable.onb_ic_triangle_up else R.drawable.onb_ic_triangle_down,
            )
            contentDescription = getString(
                if (isOpen) R.string.device_row_collapse else R.string.device_row_expand,
            )
            // Top-aligned with the name, not centred on the whole three-line
            // block: the marker belongs to the row's title line.
            // Beside the name, not centred on the whole three-line block.
            layoutParams = LinearLayout.LayoutParams((26 * density).toInt(), (26 * density).toInt())
                .apply {
                    gravity = Gravity.TOP
                    topMargin = (6 * density).toInt()
                }
            setPadding(0, 0, (12 * density).toInt(), 0)
        }
        header.addView(disclosure)

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(TextView(this).apply {
            text = view.name.ifEmpty { getString(R.string.device_unnamed) }
            textSize = 16f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
        })
        info.addView(TextView(this).apply {
            text = statusLine(view)
            textSize = 13f
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (view.link == PeripheralManager.Link.RECONNECTING) R.color.onb_error
                    else R.color.onb_text_secondary,
                ),
            )
        })
        info.addView(TextView(this).apply {
            val state = view.state
            text = when {
                state == null -> view.address
                else -> getString(
                    R.string.device_state_detail,
                    state.firmware,
                    state.uptimeSeconds / 60,
                )
            }
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
        })
        header.addView(info)

        header.addView(Button(this).apply {
            val connected = view.link == PeripheralManager.Link.CONNECTED ||
                view.link == PeripheralManager.Link.CONNECTING ||
                view.link == PeripheralManager.Link.RECONNECTING
            text = getString(if (connected) R.string.device_action_disconnect else R.string.device_action_connect)
            textSize = 13f
            isAllCaps = false
            minHeight = (40 * density).toInt()
            minimumWidth = (72 * density).toInt()
            gravity = Gravity.CENTER
            setBackgroundResource(if (connected) R.drawable.onb_button_outline else R.drawable.onb_button)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (connected) R.color.onb_primary else R.color.onb_on_primary,
                ),
            )
            setOnClickListener {
                if (connected) manager.disconnect(view.address) else manager.connect(view.address)
            }
        })
        header.addView(TextView(this).apply {
            text = getString(R.string.device_action_forget)
            textSize = 13f
            minWidth = (48 * density).toInt()
            minHeight = (48 * density).toInt()
            gravity = Gravity.CENTER
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
            setOnClickListener { manager.forget(view.address) }
        })

        header.setOnClickListener {
            val open = synchronized(expanded) {
                if (view.address in expanded) {
                    expanded.remove(view.address)
                    false
                } else {
                    expanded.add(view.address)
                    true
                }
            }
            disclosure.contentDescription = getString(
                if (open) R.string.device_row_collapse else R.string.device_row_expand,
            )
            renderSaved()
        }
        // The long press keeps working as a shortcut to rename, for hands that
        // already learned it; the disclosure is the discoverable path.
        header.setOnLongClickListener {
            showRenameDialog(view.address, view.name)
            true
        }

        card.addView(header)
        if (isOpen) {
            card.addView(savedActions(view))
        }
        return card
    }

    /** The panel under an open row: what the device can do, and what you can ask it. */
    private fun savedActions(view: PeripheralManager.DeviceView): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((4 * density).toInt(), 0, 0, (8 * density).toInt())
        }

        val capabilities = view.capabilities
        // Tokens this app has no name for are still shown verbatim: a device
        // declaring something new is information, not noise to hide.
        val unknown = view.state?.declaredCapabilities.orEmpty()
            .filter { PeripheralCapability.parse(it) == null }
            .map { getString(R.string.device_capability_unsupported, it) }
        val known = buildList {
            if (capabilities.contains(PeripheralCapability.AudioPlayback)) {
                add(getString(R.string.device_capabilities_playback))
            }
            if (capabilities.contains(PeripheralCapability.AudioCapture)) {
                add(getString(R.string.device_capabilities_capture))
            }
        }
        val capabilityText = if (known.isEmpty() && unknown.isEmpty()) {
            getString(R.string.device_capabilities_none)
        } else {
            (known + unknown).joinToString(" \u00b7 ")
        }
        panel.addView(TextView(this).apply {
            text = getString(R.string.device_capabilities_line, capabilityText)
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
        })

        val connected = view.link == PeripheralManager.Link.CONNECTED
        val canCalibrate = connected && capabilities.contains(PeripheralCapability.AudioCapture)

        if (canCalibrate) {
            panel.addView(gainControl(view))
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (6 * density).toInt(), 0, 0)
        }
        actions.addView(Button(this).apply {
            text = getString(R.string.device_action_calibrate)
            textSize = 13f
            isAllCaps = false
            gravity = Gravity.CENTER
            minHeight = (40 * density).toInt()
            setBackgroundResource(R.drawable.onb_button_outline)
            setTextColor(ContextCompat.getColor(context, R.color.onb_primary))
            isEnabled = canCalibrate
            alpha = if (canCalibrate) 1f else 0.45f
            setOnClickListener {
                startActivity(
                    Intent(this@DevicesActivity, MicCalibrationActivity::class.java)
                        .putExtra(MicCalibrationActivity.EXTRA_ADDRESS, view.address),
                )
            }
        })
        actions.addView(Button(this).apply {
            text = getString(R.string.device_rename_title_short)
            textSize = 13f
            isAllCaps = false
            gravity = Gravity.CENTER
            minHeight = (40 * density).toInt()
            setBackgroundResource(R.drawable.onb_button_outline)
            setTextColor(ContextCompat.getColor(context, R.color.onb_primary))
            setOnClickListener { showRenameDialog(view.address, view.name) }
        })
        panel.addView(actions)

        if (!connected) {
            panel.addView(TextView(this).apply {
                text = getString(R.string.device_calibration_needs_link)
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
            })
        } else if (!capabilities.contains(PeripheralCapability.AudioCapture)) {
            panel.addView(TextView(this).apply {
                text = getString(R.string.device_calibration_needs_capture)
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
            })
        }
        return panel
    }

    /**
     * Gain straight from the device list: same value the calibration screen
     * drives, for the times a user just wants it a little louder without
     * walking through the whole flow. Every change is debounced and echoed by
     * the device, so what is on screen is what the device holds.
     */
    private fun gainControl(view: PeripheralManager.DeviceView): View {
        val range = manager.gainRangeOf(view.address)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (10 * density).toInt(), 0, 0)
        }
        val label = TextView(this).apply {
            val gain = view.gainDb
            text = if (gain == null) getString(R.string.device_gain_unknown)
            else getString(R.string.calibration_gain_label, gain)
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
        }
        column.addView(label)

        val slider = SeekBar(this).apply {
            min = 0
            max = (range.last - range.first).coerceAtLeast(1)
            progress = ((view.gainDb ?: range.first) - range.first).coerceIn(0, max)
            contentDescription = getString(R.string.calibration_gain_label, view.gainDb ?: range.first)
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                val db = range.first + progress
                label.text = getString(R.string.calibration_gain_label, db)
                bar.contentDescription = label.text
                if (!fromUser) return
                // One write per pause, not one per pixel.
                gainJob?.cancel()
                gainJob = lifecycleScope.launch {
                    delay(300)
                    manager.setGain(view.address, db)
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                draggingGainFor = view.address
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                draggingGainFor = null
                renderSaved()
            }
        })
        column.addView(slider)
        return column
    }

    private fun renderScan() {
        val saved = store.saved().map { it.address }.toSet()
        val results = manager.scanResults.value.filter { it.address !in saved && it.name.isNotEmpty() }

        scanEmpty.isVisible = results.isEmpty()
        scanEmpty.text = getString(
            if (manager.scanning.value) R.string.device_scan_scanning else R.string.device_scan_empty,
        )
        scanContainer.removeAllViews()

        for (result in results) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (56 * density).toInt()
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = result.name
                textSize = 16f
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_primary))
            })
            info.addView(TextView(this).apply {
                text = getString(R.string.device_scan_row_detail, result.rssi)
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.onb_text_secondary))
            })
            row.addView(info)
            row.addView(Button(this).apply {
                text = getString(R.string.device_action_save_connect)
                textSize = 13f
                isAllCaps = false
                setOnClickListener {
                    manager.saveAndConnect(result.address, result.name)
                    setNotice(getString(R.string.device_pairing_requested))
                }
            })
            scanContainer.addView(row)
        }
    }

    private fun LinearLayout.removeAllViewsExcept(keep: View) {
        for (index in childCount - 1 downTo 0) {
            val child = getChildAt(index)
            if (child !== keep) removeViewAt(index)
        }
    }

    /** Long-press a saved row to give the peripheral a human name. */
    private fun showRenameDialog(address: String, currentName: String) {
        val input = android.widget.EditText(this).apply {
            setText(currentName)
            hint = getString(R.string.device_rename_hint)
            setSelectAllOnFocus(true)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.device_rename_title)
            .setView(input)
            .setPositiveButton(R.string.device_action_save) { _, _ ->
                manager.rename(address, input.text.toString())
                renderSaved()
            }
            .setNegativeButton(R.string.device_action_cancel, null)
            .show()
    }
}
