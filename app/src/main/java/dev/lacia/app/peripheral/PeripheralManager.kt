package dev.lacia.app.peripheral

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns every link between this phone and a saved Lacia peripheral.
 *
 * One instance lives in [dev.lacia.app.LaciaApplication] so a connection survives
 * moving between screens — the devices screen observes it, it does not own it. v1
 * has no foreground service, so links last as long as this process does and every
 * retry schedule (see the contract) stops when the process stops caring.
 *
 * Two rules keep the callback soup honest:
 *
 * 1. *Generation fencing*, the same idea BleKeyboardMouse uses. Every deliberate
 *    operation bumps [generations]; callbacks captured with an older generation are
 *    dropped, so an operation can never act on the wrong connection.
 * 2. *Identity fencing* on top: generation alone is not enough, because the watchdog
 *    and the user's disconnect button both bump the generation *before* the old
 *    [BluetoothGatt] reports its disconnect. The callback must compare the reported
 *    object against the one currently registered on the track — only the registered
 *    object may clean up state or schedule a retry; a stale object is merely closed.
 */
class PeripheralManager(context: Context) {

    enum class Link { DISCONNECTED, CONNECTING, RECONNECTING, CONNECTED }

    data class DeviceView(
        val address: String,
        val name: String,
        val link: Link,
        val state: PeripheralState?,
        val lastEventMillis: Long,
        val stale: Boolean,
        /** Last input gain the device reported (contract v3), if it has one. */
        val gainDb: Int? = null,
    ) {
        val capabilities: Set<PeripheralCapability>
            get() = state?.capabilities.orEmpty()
    }

    /** The calibration loop as the app sees it (contract v3). */
    data class CalibrationView(
        val state: State,
        val received: Long = 0,
        val total: Long = 0,
    ) {
        enum class State { IDLE, RECORDING, DOWNLOADING, READY, FAILED }
    }

    data class ScanView(
        val address: String,
        val name: String,
        val rssi: Int,
        val firstSeenMillis: Long,
    )

    /** Contract v2 capture state plus the device's free storage. */
    data class CaptureView(val state: String, val freeKb: Long)

    /** A session transfer in flight. */
    data class DownloadView(val sessionId: Long, val received: Long, val total: Long)

    /** Everything the recordings card needs for one device. */
    data class SessionSnapshot(
        val capture: CaptureView?,
        val sessions: List<RemoteSession>,
        val download: DownloadView?,
        val lastError: String?,
        val listed: Boolean,
        /** Sessions dropped by the quality filter rather than published. */
        val skipped: Set<Long> = emptySet(),
    )

    private class Download(
        val sessionId: Long,
        val file: java.io.RandomAccessFile,
        val total: Long,
        var received: Long,
        val recordedAtMillis: Long,
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = PeripheralStore(appContext)
    private val generations = AtomicLong(0L)
    private val knownNames = ConcurrentHashMap<String, String>()

    private companion object {
        const val TAG = "Lacia.Peripherals"
        /** TRANSFER frames carrying the calibration clip (contract v3). */
        const val CALIBRATION_TRANSFER_ID = 0xFFFFFFFFL
        /** No transfer frame for this long means the download is wedged. */
        const val STALL_TIMEOUT_MS = 10_000L
    }

    private class Track(val address: String) {
        var wantConnected = false
        var generation = 0L
        var link = Link.DISCONNECTED
        var name = ""
        var gatt: BluetoothGatt? = null
        var controlCharacteristic: BluetoothGattCharacteristic? = null
        var stateCharacteristic: BluetoothGattCharacteristic? = null
        var transferCharacteristic: BluetoothGattCharacteristic? = null
        var assembler = LineAssembler()
        val writeQueue = ArrayDeque<ByteArray>()
        var writeBusy = false
        var state: PeripheralState? = null
        var lastEventMillis = 0L
        var stale = false
        var retryIndex = 0
        var stateSubscribed = false
        var transferSubscribed = false
        var descriptorInFlight = false
        var rediscoveryPending = false
        var capture: CaptureView? = null
        val sessions = ArrayList<RemoteSession>()
        var listed = false
        var download: Download? = null
        var downloadLastFrameMillis = 0L
        var lastSessionPublishMillis = 0L
        val syncQueue = ArrayDeque<Long>()
        var lastError: String? = null
        /** Sessions this phone declined to publish (too short / silent / a knock). */
        val skipped = HashSet<Long>()
        /** Total input gain the device reported, and the range it accepts. */
        var gainDb: Int? = null
        var gainMin = 0
        var gainMax = 60
        var gainRequested = false
        /** In-flight calibration clip: written to the app's cache, never published. */
        var calibrationFile: java.io.File? = null
        var calibration: CalibrationView? = null
    }

    private val tracks = HashMap<String, Track>()

    private val _devices = MutableStateFlow<List<DeviceView>>(emptyList())
    val devices: StateFlow<List<DeviceView>> = _devices.asStateFlow()

    private val _scanResults = MutableStateFlow<List<ScanView>>(emptyList())
    val scanResults: StateFlow<List<ScanView>> = _scanResults.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _sessionState = MutableStateFlow<Map<String, SessionSnapshot>>(emptyMap())
    val sessionState: StateFlow<Map<String, SessionSnapshot>> = _sessionState.asStateFlow()

    private val _calibration = MutableStateFlow<Map<String, CalibrationView>>(emptyMap())
    val calibration: StateFlow<Map<String, CalibrationView>> = _calibration.asStateFlow()

    private val files = SessionFiles(appContext)
    private val published = PublishedRecordings(appContext)
    private val enhancer = SpeechEnhancer(appContext)
    private val rawArchive = RawArchive(java.io.File(appContext.filesDir, "recordings-raw"))

    private val scanLock = Any()

    init {
        for (saved in store.saved()) {
            knownNames[saved.address] = saved.name
            // Saved devices live in the devices flow even before a first connect,
            // otherwise the screen would lose a row on every disconnect.
            synchronized(tracks) {
                tracks.getOrPut(saved.address) { Track(saved.address) }
                    .apply {
                        name = saved.displayName
                        skipped.addAll(store.skippedSessionIds(saved.address))
                        gainDb = store.gainDb(saved.address)
                    }
            }
        }
        publishDevices()

        scope.launch(Dispatchers.IO) {
            migratePublishedSessions()
        }

        scope.launch {
            // The contract's watchdog: a "connected" link that has been silent for
            // EVENT_STALE_MS is half-dead — GATT will not notice on its own.
            while (scope.isActive) {
                delay(20_000L)
                val now = System.currentTimeMillis()
                val snapshot = synchronized(tracks) { tracks.values.toList() }
                for (track in snapshot) {
                    var aborted = false
                    synchronized(track) {
                        // A download that received nothing for STALL_TIMEOUT_MS is
                        // wedged (lost notification subscription, device transfer
                        // abort); surface it instead of showing 0% forever.
                        val download = track.download
                        if (download != null &&
                            now - track.downloadLastFrameMillis > STALL_TIMEOUT_MS
                        ) {
                            abortDownloadLocked(track, "stalled")
                            aborted = true
                        }
                        val gatt = track.gatt
                        if (gatt != null && track.link == Link.CONNECTED &&
                            track.lastEventMillis > 0 &&
                            now - track.lastEventMillis > LaciaBleProfile.EVENT_STALE_MS
                        ) {
                            Log.w(TAG, "no events from ${track.address} for ${now - track.lastEventMillis} ms; forcing reconnect")
                            track.generation = generations.incrementAndGet()
                            track.stale = true
                            runCatching { gatt.disconnect() }
                        }
                    }
                    // Publishes and pumps outside the track lock: both take locks
                    // in the tracks→track order and must not nest inside it.
                    if (aborted) {
                        publishSessions()
                    }
                    pumpSyncQueue(track)
                }
            }
        }
    }

    // ---- system state ----

    val hasScanPermission: Boolean
        get() = granted(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION,
        )

    val hasConnectPermission: Boolean
        get() = granted(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT
            else Manifest.permission.BLUETOOTH,
        )

    val bluetoothEnabled: Boolean
        get() = adapter()?.isEnabled == true

    private fun adapter(): android.bluetooth.BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    // ---- scan ----

    fun startScan(): Boolean {
        if (!hasScanPermission || !bluetoothEnabled) {
            Log.w(TAG, "scan refused (scan permission=$hasScanPermission, bluetooth=${bluetoothEnabled})")
            return false
        }
        if (_scanning.value) return true
        _scanResults.value = emptyList()
        val scanner = adapter()?.bluetoothLeScanner ?: return false
        val filters = listOf(
            ScanFilter.Builder()
                // The device advertises the Lacia service UUID complete (contract);
                // matching on it also keeps neverForLocation on the manifest honest,
                // because what the scan result carries is a service identity.
                .setServiceUuid(LaciaBleProfile.service)
                .build(),
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        // startScan returns void, not a status: success is "no exception".
        var started = false
        runCatching {
            scanner.startScan(filters, settings, scanCallback)
            started = true
        }.onFailure { Log.e(TAG, "scan start failed", it) }
        _scanning.value = started
        return started
    }

    fun stopScan() {
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(scanCallback) }
        _scanning.value = false
    }

    // ---- connect / disconnect ----

    /** Saves a scanned device and connects to it; the pairing prompt (if any) is the OS's. */
    fun saveAndConnect(address: String, name: String) {
        store.save(address, name, System.currentTimeMillis())
        knownNames[address] = name
        ensureBond(address)
        connect(address)
    }

    /**
     * Nothing in the firmware forces encryption, so without this the first connect
     * would silently proceed unencrypted forever. `createBond` triggers the Just
     * Works prompt the contract promises; subsequent connects reuse the stored bond.
     */
    private fun ensureBond(address: String) {
        if (!hasConnectPermission) return
        val device = adapter()?.getRemoteDevice(address) ?: return
        if (device.bondState != BluetoothDevice.BOND_NONE) return
        Log.i(TAG, "initiating bond with $address (Just Works)")
        runCatching { device.createBond() }
            .onFailure { Log.e(TAG, "createBond failed for $address", it) }
    }

    fun connect(address: String) {
        if (!hasConnectPermission) {
            Log.w(TAG, "connect refused: connect permission not granted")
            return
        }
        val track = synchronized(tracks) {
            tracks.getOrPut(address) { Track(address) }
                .apply {
                    // The user's name wins over the advertised one, exactly as on
                    // the saved list; it is also the album title used when publishing.
                    name = store.displayName(address) ?: knownNames[address].orEmpty()
                    skipped.addAll(store.skippedSessionIds(address))
                    gainDb = store.gainDb(address)
                }
        }
        synchronized(track) {
            track.wantConnected = true
            track.retryIndex = 0
            track.generation = generations.incrementAndGet()
        }
        publishDevices()
        startGatt(address)
    }

    fun disconnect(address: String) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        // Bump first: after this, every callback from the old GATT is stale.
        val gatt = synchronized(track) {
            track.wantConnected = false
            track.link = Link.DISCONNECTED
            track.generation = generations.incrementAndGet()
            track.writeQueue.clear()
            track.gatt
        }
        if (gatt != null) {
            runCatching { gatt.disconnect() } // the callback closes and (being stale) cleans nothing
        }
        publishDevices()
    }

    fun forget(address: String) {
        disconnect(address)
        store.remove(address)
        knownNames.remove(address)
        synchronized(tracks) { tracks.remove(address) }
        publishDevices()
    }

    fun refreshNames() {
        for (saved in store.saved()) knownNames[saved.address] = saved.name
        publishDevices()
    }

    /** The user's name for a peripheral; blank clears it back to the advertised name. */
    fun rename(address: String, customName: String?) {
        store.setCustomName(address, customName)
        val saved = store.saved().firstOrNull { it.address == address }
        synchronized(tracks) {
            tracks[address]?.let { track ->
                synchronized(track) {
                    track.name = saved?.displayName ?: knownNames[address].orEmpty()
                }
            }
        }
        publishDevices()
    }

    /** Display name for an address (custom, then advertised, then the address itself). */
    fun displayName(address: String): String =
        store.displayName(address) ?: knownNames[address] ?: address

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    // ---- GATT ----

    private fun startGatt(address: String) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        synchronized(track) {
            // Duplicate guard: two schedules racing on the same generation must not
            // register two GATT objects.
            if (!track.wantConnected || track.gatt != null) return
            track.link = Link.CONNECTING
        }
        publishDevices()

        val generation = synchronized(track) { track.generation }
        val device = adapter()?.getRemoteDevice(address)
        if (device == null) {
            Log.w(TAG, "adapter cannot resolve $address; scheduling retry")
            synchronized(track) { track.generation = generations.incrementAndGet() }
            scheduleReconnect(address)
            return
        }

        val started = runCatching {
            device.connectGatt(appContext, false, peripheralCallback(address), BluetoothDevice.TRANSPORT_LE)
        }.onFailure { Log.e(TAG, "connectGatt failed for $address", it) }
            .getOrNull()

        if (started == null) {
            scheduleReconnect(address)
            return
        }
        synchronized(track) {
            // Another flow may have raced a disconnect in between; never revive.
            if (!track.wantConnected || track.gatt != null) {
                runCatching { started.disconnect() }
                return
            }
            track.gatt = started
        }
        publishDevices()
    }

    /**
     * Serial characteristic pump. GATT allows one outstanding write; the queue plus
     * the write-busy flag make HELLO and TIME land in order even when the callbacks
     * race across binder threads.
     */
    private fun pumpWrites(track: Track) {
        val gatt: BluetoothGatt
        val next: ByteArray
        synchronized(track) {
            if (track.writeBusy) {
                Log.d(TAG, "pump: write in flight")
                return
            }
            if (track.descriptorInFlight) {
                Log.d(TAG, "pump: descriptor in flight")
                return /* descriptors own the link right now */
            }
            next = synchronized(track.writeQueue) {
                track.writeQueue.pollFirst() ?: run {
                    Log.d(TAG, "pump: queue empty")
                    return
                }
            }
            gatt = track.gatt ?: run {
                Log.d(TAG, "pump: no gatt")
                return
            }
            val characteristic = track.controlCharacteristic ?: run {
                Log.d(TAG, "pump: no control characteristic")
                return
            }
            track.writeBusy = true
            // The two write eras answer differently: the API 33+ flavor returns a
            // status code (GATT_SUCCESS means accepted), the deprecated one a boolean.
            val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = next
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
            Log.d(TAG, "pump: send to ${characteristic.uuid} id=${characteristic.instanceId} ${next.size} bytes accepted=$accepted")
            if (!accepted) {
                track.writeBusy = false
                Log.w(TAG, "write refused for ${track.address}")
            }
        }
    }

    private fun onLine(line: String, track: Track) {
        val event = SidecarProtocol.parseEvent(line) ?: run {
            Log.i(TAG, "dropped line from ${track.address}: $line")
            return
        }
        synchronized(track) {
            val now = System.currentTimeMillis()
            track.lastEventMillis = now
            track.stale = false
            when (event) {
                is SidecarProtocol.ParsedEvent.State -> track.state = event.state
                is SidecarProtocol.ParsedEvent.Pong -> Unit
                is SidecarProtocol.ParsedEvent.Rec -> track.capture = CaptureView(event.state, event.freeKb)
                is SidecarProtocol.ParsedEvent.Session -> {
                    track.sessions.removeAll { it.id == event.session.id }
                    track.sessions.add(event.session)
                }
                is SidecarProtocol.ParsedEvent.ListEnd -> {
                    track.sessions.sortByDescending { it.id }
                    track.listed = true
                }
                is SidecarProtocol.ParsedEvent.Synced -> {
                    val index = track.sessions.indexOfFirst { it.id == event.sessionId }
                    if (index >= 0) {
                        track.sessions[index] = track.sessions[index].copy(synced = true)
                    }
                }
                is SidecarProtocol.ParsedEvent.Deleted -> {
                    track.sessions.removeAll { it.id == event.sessionId }
                    files.delete(track.address, event.sessionId)
                }
                is SidecarProtocol.ParsedEvent.Gain -> {
                    track.gainDb = event.totalDb
                    track.gainMin = event.minDb
                    track.gainMax = event.maxDb
                    store.setGainDb(track.address, event.totalDb)
                    Log.i(TAG, "gain ${event.totalDb} dB (${event.minDb}..${event.maxDb}) on ${track.address}")
                }
                is SidecarProtocol.ParsedEvent.CalibrationStarted ->
                    track.calibration = CalibrationView(CalibrationView.State.RECORDING)
                is SidecarProtocol.ParsedEvent.CalibrationReady ->
                    track.calibration = CalibrationView(CalibrationView.State.RECORDING, 0, event.bytes)
                is SidecarProtocol.ParsedEvent.CalibrationEnd -> Unit // needs IO, handled below
                is SidecarProtocol.ParsedEvent.Error -> track.lastError = event.code
                is SidecarProtocol.ParsedEvent.SessionEnd -> Unit // handled below, needs IO
            }
        }
        val askGain = synchronized(track) {
            val canCapture = track.state?.capabilities.orEmpty()
                .contains(PeripheralCapability.AudioCapture)
            if (!track.gainRequested && canCapture) {
                track.gainRequested = true
                true
            } else {
                false
            }
        }
        if (askGain) enqueueCommand(track, SidecarProtocol.gainQuery())

        if (event is SidecarProtocol.ParsedEvent.SessionEnd) {
            finishDownload(track, event.sessionId)
        } else if (event is SidecarProtocol.ParsedEvent.CalibrationReady) {
            beginCalibrationDownload(track, event.bytes)
        } else if (event is SidecarProtocol.ParsedEvent.CalibrationEnd) {
            finishCalibrationDownload(track)
        } else if (event is SidecarProtocol.ParsedEvent.Gain) {
            // The filter's dBFS floor follows the device's gain, or calibration
            // would make honest recordings look like silence.
            publishSessions()
        } else if (event is SidecarProtocol.ParsedEvent.Error) {
            Log.w(TAG, "device reported ${event.code} for ${track.address}")
        } else if (event is SidecarProtocol.ParsedEvent.ListEnd) {
            // Self-heal lost SYNCED acks (a dropped line would otherwise keep a
            // fully-synced session evictable-last forever).
            reconcileSyncedAcks(track)
        }
        publishDevices()
        publishSessions()
        publishCalibration()
    }

    /** Re-send SYNCED for every session the phone holds in full but the device
     *  still lists as unsynced. */
    private fun reconcileSyncedAcks(track: Track) {
        val unsynced = synchronized(track) {
            if (track.link != Link.CONNECTED) return
            track.sessions.filter { !it.synced }.toList()
        }
        var queued = 0
        for (session in unsynced) {
            if (!localComplete(track.address, session.id, session.bytes)) continue
            synchronized(track) {
                synchronized(track.writeQueue) {
                    track.writeQueue.addLast(controlBytes(SidecarProtocol.markSynced(session.id)))
                }
            }
            queued++
        }
        if (queued > 0) {
            Log.i(TAG, "reconciled $queued SYNCED ack(s) for ${track.address}")
            pumpWrites(track)
        }
    }

    // ---- recordings (contract v2) ----

    // ---- calibration (contract v3) ----

    /** Asks the device to record a calibration clip right now. */
    fun startCalibration(address: String): Boolean {
        val track = synchronized(tracks) { tracks[address] } ?: return false
        synchronized(track) {
            if (track.link != Link.CONNECTED) return false
            if (!track.state?.capabilities.orEmpty().contains(PeripheralCapability.AudioCapture)) {
                return false
            }
            track.calibration = CalibrationView(CalibrationView.State.RECORDING)
        }
        publishCalibration()
        enqueueCommand(track, SidecarProtocol.calibrate())
        return true
    }

    /** Sets the device's total input gain (dB); the device echoes it back. */
    fun setGain(address: String, db: Int) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        val (min, max) = synchronized(track) { track.gainMin to track.gainMax }
        enqueueCommand(track, SidecarProtocol.setGain(db.coerceIn(min, max)))
    }

    /** Gain the device last reported, when it advertises capture. */
    fun gainOf(address: String): Int? = synchronized(tracks) { tracks[address] }
        ?.let { track -> synchronized(track) { track.gainDb } }

    fun gainRangeOf(address: String): IntRange =
        synchronized(tracks) { tracks[address] }
            ?.let { track -> synchronized(track) { track.gainMin..track.gainMax } }
            ?: 0..60

    /** The downloaded clip, once the device has finished streaming it. */
    fun calibrationClip(address: String): java.io.File? {
        val track = synchronized(tracks) { tracks[address] } ?: return null
        return synchronized(track) {
            val ready = track.calibration?.state == CalibrationView.State.READY
            track.calibrationFile?.takeIf { ready && it.length() > 44 }
        }
    }

    private fun calibrationClipFile(address: String): java.io.File =
        java.io.File(appContext.cacheDir, "calibration/${address.replace(':', '_')}.wav")

    private fun beginCalibrationDownload(track: Track, bytes: Long) {
        val file = calibrationClipFile(track.address)
        try {
            file.parentFile?.mkdirs()
            // A fresh clip every time: the old one is not a valid prefix.
            java.io.RandomAccessFile(file, "rw").use { it.setLength(0) }
        } catch (error: Exception) {
            Log.e(TAG, "cannot prepare calibration clip", error)
            synchronized(track) { track.calibration = CalibrationView(CalibrationView.State.FAILED) }
            publishCalibration()
            return
        }
        synchronized(track) {
            track.calibrationFile = file
            track.calibration = CalibrationView(CalibrationView.State.DOWNLOADING, 0, bytes)
        }
        publishCalibration()
        enqueueCommand(track, SidecarProtocol.requestCalibration(0))
    }

    private fun handleCalibrationFrame(track: Track, frame: TransferFrame) {
        synchronized(track) {
            val now = System.currentTimeMillis()
            track.lastEventMillis = now
            track.stale = false
            val file = track.calibrationFile ?: return
            try {
                java.io.RandomAccessFile(file, "rw").use { handle ->
                    handle.seek(frame.offset)
                    handle.write(frame.payload)
                }
                val received = frame.offset + frame.payload.size
                val total = track.calibration?.total ?: 0L
                track.calibration = CalibrationView(CalibrationView.State.DOWNLOADING, received, total)
            } catch (error: Exception) {
                Log.e(TAG, "calibration clip write failed", error)
                track.calibration = CalibrationView(CalibrationView.State.FAILED)
            }
        }
        publishCalibration()
    }

    private fun finishCalibrationDownload(track: Track) {
        val clip = synchronized(track) {
            val file = track.calibrationFile
            val total = track.calibration?.total ?: 0L
            val complete = file != null && file.length() >= total && total > 44
            if (complete && file != null) {
                // Calibration must judge the same chain the library uses, so the
                // clip is enhanced under the same flag. The raw clip stays beside
                // it; switching the flag off brings it back.
                val model = SpeechEnhancer.Model.of(store.enhancementModel)
                if (store.denoiseRecordings && enhancer.isAvailable(model)) {
                    val enhanced = java.io.File(file.parentFile, "calibration-clean.wav")
                    if (enhancer.enhance(file, enhanced, model)) {
                        track.calibrationFile = enhanced
                    }
                }
            }
            track.calibration = CalibrationView(
                if (complete) CalibrationView.State.READY else CalibrationView.State.FAILED,
                file?.length() ?: 0,
                total,
            )
            track.calibrationFile
        }
        if (clip != null && synchronized(track) { track.calibration?.state } == CalibrationView.State.READY) {
            Log.i(TAG, "calibration clip ready: ${clip.length()} bytes")
        }
        publishCalibration()
    }

    private fun publishCalibration() {
        val views = synchronized(tracks) {
            tracks.values.mapNotNull { track ->
                synchronized(track) { track.calibration?.let { track.address to it } }
            }
        }.toMap()
        _calibration.value = views
    }

    /**
     * REC:ON / REC:OFF. Off is not just a stopped gate: the firmware closes the
     * codec and disables the I2S channel, which is the only way this board can
     * stop paying for a microphone nobody is listening to.
     */
    fun setCapture(address: String, enabled: Boolean) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        enqueueCommand(track, SidecarProtocol.setCapture(enabled))
    }

    /** Asks the device for its session list; the reply arrives as SESSION events. */
    fun requestSessionList(address: String) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        if (synchronized(track) { track.link != Link.CONNECTED }) return
        enqueueCommand(track, SidecarProtocol.listSessions())
    }

    /**
     * Streams one session into the phone's copy, resuming from whatever the file
     * already holds. The transfer ends with SESSION_END; only a complete file is
     * acknowledged with SYNCED (which is what lets the device evict it).
     */
    fun syncSession(address: String, sessionId: Long): Boolean {
        val track = synchronized(tracks) { tracks[address] } ?: return false
        val started = synchronized(track) {
            if (track.link != Link.CONNECTED) return false
            val active = track.download
            if (active != null) {
                // Pressing Sync on the session that is already (or stuck) in flight
                // restarts it; a different session waits its turn.
                if (active.sessionId == sessionId) {
                    abortDownloadLocked(track, "restarted")
                } else {
                    track.syncQueue.addLast(sessionId)
                    return true
                }
            }
            startSyncLocked(track, sessionId)
        }
        pumpSyncQueue(track)
        pumpWrites(track)
        return started
    }

    /** Queues every session the phone does not yet hold in full. */
    fun syncPending(address: String) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        val all = synchronized(track) {
            if (track.link != Link.CONNECTED) return
            track.sessions.toList()
        }
        // Sessions the quality filter already judged are not fetched again: the
        // device was told they are handled, and refetching would only re-run the
        // same verdict over the BLE link.
        val skipped = synchronized(track) { track.skipped.toSet() }
        // MediaStore lookups happen outside the track lock.
        val pending = all.filter {
            it.id !in skipped && !localComplete(track.address, it.id, it.bytes)
        }
        synchronized(track) {
            track.syncQueue.clear()
            pending.forEach { track.syncQueue.addLast(it.id) }
        }
        pumpSyncQueue(track)
        pumpWrites(track)
    }

    fun deleteRemoteSession(address: String, sessionId: Long) {
        val track = synchronized(tracks) { tracks[address] } ?: return
        enqueueCommand(track, SidecarProtocol.deleteSession(sessionId))
    }

    /** Control lines are newline-framed (contract v1); one terminator per line. */
    private fun controlBytes(line: String): ByteArray = (line + "\n").toByteArray(Charsets.UTF_8)

    private fun enqueueCommand(track: Track, line: String) {
        synchronized(track) {
            synchronized(track.writeQueue) {
                track.writeQueue.addLast(controlBytes(line))
            }
        }
        pumpWrites(track)
    }

    /** True when the phone already holds this session in full, wherever it lives
     *  (MediaStore publication or a still-private complete file). */
    private fun localComplete(address: String, sessionId: Long, bytes: Long): Boolean {
        val publishedSize = published.sizeOf(address, sessionId)
        if (publishedSize != null && publishedSize >= bytes) return true
        return files.sessionFile(address, sessionId).length() >= bytes
    }

    /** Moves pre-MediaStore private copies into the shared recordings folder. */
    private fun migratePublishedSessions() {
        var migrated = 0
        for ((address, file) in files.privateFiles()) {
            val id = Regex("r(\\d{8})\\.wav").find(file.name)?.groupValues?.get(1)?.toLongOrNull()
                ?: continue
            if (file.length() <= 44) {
                // A dead partial from a stalled transfer; resume starts fresh.
                file.delete()
                continue
            }
            if (published.sizeOf(address, id) != null) {
                file.delete()
                continue
            }
            if (published.publish(address, id, file, file.lastModified(), displayName(address))) {
                file.delete()
                migrated++
            }
        }
        if (migrated > 0) {
            Log.i(TAG, "migrated $migrated recording(s) to ${PublishedRecordings.BASE}")
        }
    }

    /** Whether the denoiser can run: the model is fetched, not committed. */
    fun enhancementAvailable(
        model: SpeechEnhancer.Model = enhancementModel(),
    ): Boolean = enhancer.isAvailable(model)

    fun enhancementModel(): SpeechEnhancer.Model = SpeechEnhancer.Model.of(store.enhancementModel)

    /** Drops the private raw copy of a recording the user deleted from the phone. */
    fun forgetRawCopy(address: String, sessionId: Long) {
        rawArchive.delete(address, sessionId)
    }

    /**
     * Publishes one recording, denoised when the flags say so.
     *
     * Order matters: the raw WAV is archived *before* enhancement, so a native
     * failure or an over-suppressed word still leaves something to go back to.
     * Every failure path falls through to publishing untouched audio — losing a
     * recording because a model misbehaved would be the wrong trade.
     */
    private fun publishRecording(
        track: Track,
        sessionId: Long,
        raw: java.io.File,
        recordedAtMillis: Long,
        albumTitle: String?,
    ): Boolean {
        val model = SpeechEnhancer.Model.of(store.enhancementModel)
        if (!store.denoiseRecordings || !enhancer.isAvailable(model)) {
            return published.publish(track.address, sessionId, raw, recordedAtMillis, albumTitle)
        }
        if (!rawArchive.keep(raw, track.address, sessionId)) {
            Log.w(TAG, "session $sessionId: could not archive the raw copy; publishing untouched")
            return published.publish(track.address, sessionId, raw, recordedAtMillis, albumTitle)
        }
        rawArchive.prune()
        val enhanced = java.io.File(appContext.cacheDir, "enhanced/r%08d.wav".format(sessionId))
        if (!enhancer.enhance(raw, enhanced, model)) {
            Log.w(TAG, "session $sessionId: enhancement failed; publishing the raw audio")
            return published.publish(track.address, sessionId, raw, recordedAtMillis, albumTitle)
        }
        val ok = published.publish(track.address, sessionId, enhanced, recordedAtMillis, albumTitle)
        enhanced.delete()
        Log.i(TAG, "session $sessionId denoised with ${model.wire}")
        return ok
    }

    /** Copies a finished private WAV into MediaStore, then acknowledges it to the
     *  device (SYNCED is what lets the device evict it). Runs off the BLE thread. */
    private fun publishAndAcknowledge(track: Track, sessionId: Long, file: java.io.File, recordedAtMillis: Long) {
        val albumTitle = synchronized(track) { track.name }.ifEmpty { null }
        scope.launch(Dispatchers.IO) {
            if (store.skipWeakRecordings) {
                val gain = synchronized(track) { track.gainDb } ?: RecordingQuality.REFERENCE_GAIN_DB
                val assessment = RecordingQuality.assess(file, gain)
                if (!assessment.keep) {
                    Log.i(
                        TAG,
                        "session $sessionId skipped: ${assessment.verdict} " +
                            "(sustained %.1f dBFS, burst %.1f dB, %d ms)".format(
                                assessment.sustainedDb, assessment.burstDb, assessment.durationMs,
                            ),
                    )
                    file.delete()
                    store.markSessionSkipped(track.address, sessionId)
                    synchronized(track) {
                        track.skipped.add(sessionId)
                        track.lastError = null
                        // Still acknowledged: the phone has judged it, and the
                        // device should be allowed to evict it rather than keep
                        // handing it over on every sync.
                        synchronized(track.writeQueue) {
                            track.writeQueue.addLast(controlBytes(SidecarProtocol.markSynced(sessionId)))
                        }
                    }
                    pumpWrites(track)
                    publishSessions()
                    pumpSyncQueue(track)
                    return@launch
                }
            }
            val ok = publishRecording(track, sessionId, file, recordedAtMillis, albumTitle)
            if (ok) {
                file.delete()
                synchronized(track) {
                    track.lastError = null
                    synchronized(track.writeQueue) {
                        track.writeQueue.addLast(controlBytes(SidecarProtocol.markSynced(sessionId)))
                    }
                }
                pumpWrites(track)
                Log.i(TAG, "session $sessionId published to ${PublishedRecordings.BASE}")
            } else {
                synchronized(track) { track.lastError = "publish" }
                Log.e(TAG, "publishing session $sessionId failed")
            }
            publishSessions()
            pumpSyncQueue(track)
        }
    }

    /** Caller holds the track lock. */
    private fun startSyncLocked(track: Track, sessionId: Long): Boolean {
        val entry = track.sessions.firstOrNull { it.id == sessionId } ?: run {
            track.lastError = "no_session"
            publishSessions()
            return false
        }
        val publishedSize = published.sizeOf(track.address, sessionId)
        if (publishedSize != null && publishedSize >= entry.bytes) {
            // Already on the phone: just acknowledge so the device may evict.
            synchronized(track.writeQueue) {
                track.writeQueue.addLast(controlBytes(SidecarProtocol.markSynced(sessionId)))
            }
            track.lastError = null
            return true
        }
        val file = files.sessionFile(track.address, sessionId)
        val existing = if (file.exists()) file.length() else 0L
        if (existing >= entry.bytes) {
            // A complete private copy (pre-MediaStore): publish it, then ack.
            val recordedAt = if (entry.startUtc > 0) entry.startUtc * 1000 else file.lastModified()
            publishAndAcknowledge(track, sessionId, file, recordedAt)
            return true
        }
        val handle = try {
            java.io.RandomAccessFile(file, "rw")
        } catch (error: Exception) {
            Log.e(TAG, "cannot open ${file.name}", error)
            track.lastError = "storage"
            publishSessions()
            return false
        }
        handle.seek(existing)
        track.download = Download(
            sessionId = sessionId,
            file = handle,
            total = entry.bytes,
            received = existing,
            recordedAtMillis = if (entry.startUtc > 0) entry.startUtc * 1000 else System.currentTimeMillis(),
        )
        track.downloadLastFrameMillis = System.currentTimeMillis()
        synchronized(track.writeQueue) {
            track.writeQueue.addLast(
                controlBytes(SidecarProtocol.requestSession(sessionId, existing)),
            )
        }
        track.lastError = null
        Log.i(TAG, "sync start: session $sessionId from offset $existing of ${entry.bytes}")
        publishSessions()
        return true
    }

    /** Closes an in-flight download without acknowledging it. */
    private fun abortDownloadLocked(track: Track, reason: String) {
        track.download?.let { download ->
            runCatching { download.file.close() }
            Log.w(TAG, "download ${download.sessionId} abandoned ($reason) at ${download.received} bytes")
        }
        track.download = null
        track.lastError = reason
    }

    private fun handleTransferFrame(track: Track, frame: TransferFrame) {
        if (frame.sessionId == CALIBRATION_TRANSFER_ID) {
            handleCalibrationFrame(track, frame)
            return
        }
        var publish = false
        synchronized(track) {
            val now = System.currentTimeMillis()
            // TRANSFER frames are events too: a long sync must not trip the
            // 90 s "no events" watchdog just because STATE heartbeats are sparse.
            track.lastEventMillis = now
            track.stale = false
            val download = track.download ?: return
            if (frame.sessionId != download.sessionId) return
            try {
                download.file.seek(frame.offset)
                download.file.write(frame.payload)
                download.received = frame.offset + frame.payload.size
                track.downloadLastFrameMillis = now
                // Frames arrive at ~100/s; republishing each one rebuilds the whole
                // recordings screen on the main thread and makes the app look frozen.
                publish = download.received >= download.total ||
                    now - track.lastSessionPublishMillis >= 100
                if (publish) {
                    track.lastSessionPublishMillis = now
                }
            } catch (error: Exception) {
                Log.e(TAG, "session write failed", error)
                track.lastError = "storage"
                closeDownloadLocked(track)
                publish = true
            }
        }
        if (publish) {
            publishSessions()
        }
    }

    private fun closeDownloadLocked(track: Track) {
        track.download?.let { runCatching { it.file.close() } }
        track.download = null
    }

    private fun finishDownload(track: Track, sessionId: Long) {
        val download = synchronized(track) {
            track.download?.takeIf { it.sessionId == sessionId }.also {
                closeDownloadLocked(track)
            }
        } ?: return
        val file = files.sessionFile(track.address, sessionId)
        val actual = file.length()
        if (actual < download.total) {
            synchronized(track) { track.lastError = "incomplete" }
            Log.w(TAG, "session $sessionId incomplete: $actual of ${download.total} bytes")
            publishSessions()
            pumpSyncQueue(track)
            return
        }
        publishAndAcknowledge(track, sessionId, file, download.recordedAtMillis)
    }

    private fun pumpSyncQueue(track: Track) {
        synchronized(track) {
            if (track.download != null || track.link != Link.CONNECTED) return
            val next = track.syncQueue.pollFirst() ?: return
            startSyncLocked(track, next)
        }
        pumpWrites(track)
    }

    private fun markReady(track: Track) {
        var becameReady = false
        synchronized(track) {
            if (track.link != Link.CONNECTED) becameReady = true
            track.link = Link.CONNECTED
            track.retryIndex = 0
            track.gainRequested = false
            track.lastEventMillis = System.currentTimeMillis()
        }
        if (becameReady) store.updateLastSeen(track.address, System.currentTimeMillis())
        publishDevices()
    }

    /**
     * Retry with backoff. Uses whatever generation the track has *now*; the delayed
     * check confirms it has not moved again (a newer disconnect, forget...).
     */
    private fun scheduleReconnect(address: String) {
        val planned = synchronized(tracks) {
            val track = tracks[address] ?: return
            synchronized(track) {
                if (!track.wantConnected) return
                track.link = Link.RECONNECTING
                track.gatt = null
                track.state = null
                track.controlCharacteristic = null
                track.stateCharacteristic = null
                track.transferCharacteristic = null
                track.stateSubscribed = false
                track.transferSubscribed = false
                track.descriptorInFlight = false
                track.rediscoveryPending = false
                track.assembler = LineAssembler()
                track.writeQueue.clear()
                track.writeBusy = false
                closeDownloadLocked(track)
                track.syncQueue.clear()
                val attempt = track.retryIndex
                track.retryIndex = attempt + 1
                Pair(track.generation, attempt)
            }
        } ?: return

        val (generation, attempt) = planned
        val capped = attempt.coerceAtMost(LaciaBleProfile.RECONNECT_BACKOFF_MS.size - 1)
        val delayMs = LaciaBleProfile.RECONNECT_BACKOFF_MS[capped]
        Log.i(TAG, "reconnecting to $address in ${delayMs} ms (attempt ${attempt + 1})")
        publishDevices()

        scope.launch {
            delay(delayMs)
            val track = synchronized(tracks) { tracks[address] } ?: return@launch
            val stillWanted = synchronized(track) {
                track.wantConnected && track.generation == generation && track.gatt == null
            }
            if (stillWanted) startGatt(address)
        }
    }

    private fun cleanupTrack(track: Track) {
        synchronized(track) {
            track.gatt = null
            track.state = null
            track.controlCharacteristic = null
            track.stateCharacteristic = null
            track.transferCharacteristic = null
            track.assembler = LineAssembler()
            synchronized(track.writeQueue) {
                track.writeQueue.clear()
            }
            track.writeBusy = false
            track.stateSubscribed = false
            track.transferSubscribed = false
            track.descriptorInFlight = false
            track.rediscoveryPending = false
            closeDownloadLocked(track)
            track.syncQueue.clear()
        }
    }

    private fun peripheralCallback(address: String) =
        object : BluetoothGattCallback() {

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val track = synchronized(tracks) { tracks[address] } ?: run {
                    runCatching { gatt.close() }
                    return
                }

                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val registered = synchronized(track) { track.gatt }
                    runCatching { gatt.close() }
                    if (registered == null || registered !== gatt) {
                        // A newer connection already owns the track: the old object
                        // must die without touching anything scheduled after it.
                        Log.d(TAG, "stale disconnect ignored for $address")
                        return
                    }
                    Log.i(TAG, "disconnected ($address), status=$status")
                    cleanupTrack(track)
                    val want = synchronized(track) { track.wantConnected }
                    if (want) {
                        scheduleReconnect(address)
                    } else {
                        synchronized(track) { track.link = Link.DISCONNECTED }
                        publishDevices()
                    }
                    return
                }

                synchronized(track) {
                    if (gatt !== track.gatt) return@synchronized
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        Log.i(TAG, "connected ($address); requesting MTU")
                        track.lastEventMillis = System.currentTimeMillis()
                        // If the MTU op is refused (rare), discovery must still run or
                        // this link never becomes usable.
                        if (!gatt.requestMtu(LaciaBleProfile.MTU)) {
                            gatt.discoverServices()
                        }
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "MTU negotiation failed ($mtu); continuing at the default")
                }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val track = synchronized(tracks) { tracks[address] } ?: return
                synchronized(track) {
                    if (gatt !== track.gatt) return@synchronized
                    if (track.rediscoveryPending) {
                        // This result came from before the cache invalidation; take
                        // the fresh pass instead of writing against stale handles.
                        track.rediscoveryPending = false
                        track.stateSubscribed = false
                        track.transferSubscribed = false
                        track.assembler = LineAssembler()
                        synchronized(track.writeQueue) {
                            track.writeQueue.clear()
                        }
                        track.writeBusy = false
                        track.descriptorInFlight = false
                        gatt.discoverServices()
                        return@synchronized
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.w(TAG, "service discovery failed for $address")
                        track.generation = generations.incrementAndGet()
                        gatt.disconnect()
                        return@synchronized
                    }
                    val service = gatt.getService(LaciaBleProfile.service.uuid)
                    val control = service?.getCharacteristic(LaciaBleProfile.controlCharacteristic)
                    val state = service?.getCharacteristic(LaciaBleProfile.stateCharacteristic)
                    val transfer = service?.getCharacteristic(LaciaBleProfile.transferCharacteristic)
                    if (service == null || control == null || state == null) {
                        Log.w(TAG, "the Lacia service is missing on $address — is this really a Lacia peripheral?")
                        track.generation = generations.incrementAndGet()
                        gatt.disconnect()
                        return@synchronized
                    }
                    track.controlCharacteristic = control
                    track.stateCharacteristic = state
                    track.transferCharacteristic = transfer
                    Log.i(TAG, "chars on $address: control=${control.uuid} id=${control.instanceId} " +
                        "state=${state.uuid} id=${state.instanceId} " +
                        "transfer=${transfer?.uuid} id=${transfer?.instanceId}")
                    if (!subscribe(gatt, track, state)) {
                        Log.w(TAG, "STATE subscribe failed on $address")
                        track.generation = generations.incrementAndGet()
                        gatt.disconnect()
                    }
                }
            }

            /** One GATT operation at a time, characteristic writes and descriptor
             *  writes alike; Android rejects the second one outright. */
            private fun busy(track: Track): Boolean =
                synchronized(track) { track.writeBusy || track.descriptorInFlight }

            /**
             * Enables notifications on one characteristic. The caller decides what a
             * failure means; STATE is essential, TRANSFER is not (a v1 device has no
             * TRANSFER characteristic and must still work).
             */
            private fun subscribe(gatt: BluetoothGatt, track: Track, characteristic: BluetoothGattCharacteristic): Boolean {
                gatt.setCharacteristicNotification(characteristic, true)
                val descriptor = characteristic.getDescriptor(LaciaBleProfile.clientCharacteristicConfig)
                    ?: return false
                val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
                if (accepted) {
                    synchronized(track) { track.descriptorInFlight = true }
                }
                return accepted
            }

            /**
             * The device indicated that its GATT table changed (Android caches the
             * table per bond; firmware updates invalidate it). Android refuses a
             * second discovery while one is in flight — and this indication tends to
             * arrive during the very first discovery — so it only marks the pending
             * flag; the discovery completion starts the fresh pass.
             */
            override fun onServiceChanged(gatt: BluetoothGatt) {
                val track = synchronized(tracks) { tracks[address] } ?: return
                val restartNow = synchronized(track) {
                    if (gatt !== track.gatt) return
                    track.rediscoveryPending = true
                    track.stateSubscribed && !track.writeBusy && !track.descriptorInFlight
                }
                if (restartNow) {
                    Log.i(TAG, "service changed indication; rediscovering ${track.address}")
                    startFreshDiscovery(gatt, track)
                } else {
                    Log.i(TAG, "service changed indication; noting it for the discovery in flight")
                }
            }

            /** Caller holds no lock. Resets the setup and asks for a discovery pass. */
            private fun startFreshDiscovery(gatt: BluetoothGatt, track: Track) {
                synchronized(track) {
                    track.rediscoveryPending = false
                    track.stateSubscribed = false
                    track.transferSubscribed = false
                    track.assembler = LineAssembler()
                    synchronized(track.writeQueue) {
                        track.writeQueue.clear()
                    }
                    track.writeBusy = false
                    track.descriptorInFlight = false
                }
                gatt.discoverServices()
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid != LaciaBleProfile.clientCharacteristicConfig) return
                val track = synchronized(tracks) { tracks[address] } ?: return
                val characteristic = descriptor.characteristic ?: return
                val succeeded = status == BluetoothGatt.GATT_SUCCESS
                synchronized(track) { track.descriptorInFlight = false }

                if (synchronized(track) { track.rediscoveryPending }) {
                    startFreshDiscovery(gatt, track)
                    return
                }

                if (characteristic.uuid == LaciaBleProfile.stateCharacteristic) {
                    var proceed = false
                    synchronized(track) {
                        if (gatt !== track.gatt) return@synchronized
                        if (!succeeded) {
                            Log.w(TAG, "STATE CCCD write failed for $address: $status")
                            track.generation = generations.incrementAndGet()
                            gatt.disconnect()
                            return@synchronized
                        }
                        track.stateSubscribed = true
                        Log.i(TAG, "subscribed to STATE on $address")
                        val transfer = track.transferCharacteristic
                        // TRANSFER is optional (a v1 device lacks it); a failure here
                        // costs recordings, not the status link.
                        if (transfer == null) {
                            proceed = true
                        } else if (!subscribe(gatt, track, transfer)) {
                            Log.w(TAG, "TRANSFER subscribe could not start on $address")
                            proceed = true
                        }
                    }
                    if (proceed) {
                        greet(track)
                    }
                    return
                }

                if (characteristic.uuid == LaciaBleProfile.transferCharacteristic) {
                    synchronized(track) {
                        if (gatt !== track.gatt) return@synchronized
                        track.transferSubscribed = succeeded
                    }
                    if (succeeded) {
                        Log.i(TAG, "subscribed to TRANSFER on $address")
                    } else {
                        Log.w(TAG, "TRANSFER CCCD write failed for $address: $status")
                    }
                    greet(track)
                }
            }

            /** First line of business after subscribing: greet, set the clock, list sessions. */
            private fun greet(track: Track) {
                markReady(track)
                var queued = -1
                synchronized(track) {
                    if (!track.stateSubscribed) {
                        Log.d(TAG, "greet: skipped, STATE not subscribed")
                        return
                    }
                    synchronized(track.writeQueue) {
                        if (track.writeQueue.isEmpty()) {
                            track.writeQueue.addLast(controlBytes(SidecarProtocol.hello()))
                            track.writeQueue.addLast(
                                controlBytes(SidecarProtocol.setTime(System.currentTimeMillis() / 1000L)),
                            )
                            track.writeQueue.addLast(controlBytes(SidecarProtocol.listSessions()))
                        }
                        queued = track.writeQueue.size
                    }
                }
                Log.d(TAG, "greet: queue depth $queued")
                pumpWrites(track)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                val track = synchronized(tracks) { tracks[address] } ?: return
                synchronized(track) {
                    if (gatt !== track.gatt) return@synchronized
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.w(TAG, "write failed (${characteristic.uuid}): $status")
                    }
                    track.writeBusy = false
                }
                if (synchronized(track) { track.rediscoveryPending }) {
                    startFreshDiscovery(gatt, track)
                    return
                }
                pumpWrites(track)
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                val track = synchronized(tracks) { tracks[address] } ?: return
                val current = synchronized(track) { gatt === track.gatt }
                if (!current) return
                if (characteristic.uuid == LaciaBleProfile.transferCharacteristic) {
                    SidecarProtocol.parseTransferFrame(value)?.let { frame ->
                        handleTransferFrame(track, frame)
                    }
                    return
                }
                if (characteristic.uuid != LaciaBleProfile.stateCharacteristic) return
                val lines = synchronized(track) { track.assembler.append(value) }
                for (line in lines) {
                    onLine(line, track)
                }
            }
        }

    // ---- view projection ----

    private fun publishDevices() {
        val views = synchronized(tracks) {
            tracks.values.map { track ->
                synchronized(track) {
                    DeviceView(
                        address = track.address,
                        name = track.name,
                        link = track.link,
                        state = track.state,
                        lastEventMillis = track.lastEventMillis,
                        stale = track.stale,
                        gainDb = track.gainDb,
                    )
                }
            }
        }.sortedBy { it.name }
        _devices.value = views
    }

    private fun publishSessions() {
        val snapshots = synchronized(tracks) {
            tracks.values.associate { track ->
                synchronized(track) {
                    track.address to SessionSnapshot(
                        capture = track.capture,
                        sessions = track.sessions.toList(),
                        download = track.download?.let { DownloadView(it.sessionId, it.received, it.total) },
                        lastError = track.lastError,
                        listed = track.listed,
                        skipped = track.skipped.toSet(),
                    )
                }
            }
        }
        _sessionState.value = snapshots
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device.address
            val name = result.scanRecord?.deviceName.orEmpty()
            if (name.isNotEmpty()) knownNames[address] = name

            val merged = synchronized(scanLock) {
                val now = System.currentTimeMillis()
                val current = _scanResults.value.associateBy { it.address }.toMutableMap()
                val existing = current[address]
                current[address] = ScanView(
                    address = address,
                    name = name.ifEmpty { existing?.name.orEmpty().ifEmpty { knownNames[address].orEmpty() } },
                    rssi = result.rssi,
                    firstSeenMillis = existing?.firstSeenMillis ?: now,
                )
                current.values.sortedByDescending { it.rssi }
            }
            _scanResults.value = merged
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "scan failed: $errorCode")
            _scanning.value = false
        }
    }
}
