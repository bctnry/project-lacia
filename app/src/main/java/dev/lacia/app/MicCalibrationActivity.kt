package dev.lacia.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.lacia.app.peripheral.PeripheralManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Microphone calibration (contract v3).
 *
 * Step 1 plays the device's own chime so the user sets a volume that is
 * comfortable to judge recordings by; a volume set too low would make every
 * later comparison meaningless.
 *
 * Step 2 is the loop that actually sets the gain: the device records a fixed
 * five-second clip, the phone plays that clip back through the media stream,
 * and the user moves the gain slider until their own voice sounds right in the
 * same conditions they will listen in. Each slider change goes to the device
 * immediately, so the next clip is always recorded with the value on screen.
 */
class MicCalibrationActivity : ComponentActivity() {

    private val manager: PeripheralManager by lazy {
        (application as LaciaApplication).peripherals
    }

    private lateinit var deviceLine: TextView
    private lateinit var volumeStep: View
    private lateinit var captureStep: View
    private lateinit var statusLine: TextView
    private lateinit var recordButton: Button
    private lateinit var playButton: Button
    private lateinit var gainLabel: TextView
    private lateinit var gainSlider: SeekBar

    private lateinit var address: String
    private var player: MediaPlayer? = null
    private var pendingGain: Job? = null
    private var dragging = false
    /** True while the slider is being synced from the device, not from the user. */
    private var syncingSlider = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mic_calibration)
        DisplayInsets.applyToRoot(this, findViewById(R.id.calibration_root))

        address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        deviceLine = findViewById(R.id.calibration_device)
        volumeStep = findViewById(R.id.calibration_step_volume)
        captureStep = findViewById(R.id.calibration_step_capture)
        statusLine = findViewById(R.id.calibration_status)
        recordButton = findViewById(R.id.calibration_record)
        playButton = findViewById(R.id.calibration_play)
        gainLabel = findViewById(R.id.calibration_gain_label)
        gainSlider = findViewById(R.id.calibration_gain_slider)

        findViewById<View>(R.id.calibration_back).setOnClickListener { finish() }
        findViewById<View>(R.id.calibration_tone).setOnClickListener { playChime() }
        findViewById<View>(R.id.calibration_next).setOnClickListener { showCaptureStep() }
        recordButton.setOnClickListener { record() }
        playButton.setOnClickListener { playClip() }
        findViewById<View>(R.id.calibration_finish).setOnClickListener { finish() }

        val name = manager.displayName(address)
        deviceLine.text = if (name.isBlank()) address else name

        val range = manager.gainRangeOf(address)
        gainSlider.min = 0
        gainSlider.max = (range.last - range.first).coerceAtLeast(1)
        manager.gainOf(address)?.let { db ->
            syncingSlider = true
            gainSlider.progress = db - range.first
            syncingSlider = false
            updateGainLabel(db)
        } ?: updateGainLabel(manager.gainOf(address) ?: range.first)

        gainSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                val db = range.first + progress
                updateGainLabel(db)
                if (!fromUser || syncingSlider) return
                // Debounced: a dragged slider must not queue fifty writes.
                pendingGain?.cancel()
                pendingGain = lifecycleScope.launch {
                    delay(350)
                    manager.setGain(address, db)
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
            }
        })

        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { manager.calibration.collect { views -> onCalibration(views[address]) } }
                launch { manager.devices.collect { devices ->
                    val state = devices.firstOrNull { it.address == address }?.state ?: return@collect
                    val gain = manager.gainOf(address) ?: return@collect
                    if (dragging) return@collect
                    syncingSlider = true
                    gainSlider.progress = gain - range.first
                    syncingSlider = false
                    updateGainLabel(gain)
                    deviceLine.text = deviceName(state.kind)
                } }
            }
        }

        // A previous visit may have left a clip behind; showing it immediately
        // means "replay what I heard" works before recording anything new.
        playButton.isEnabled = manager.calibrationClip(address) != null
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    private fun deviceName(kind: String): String {
        val name = manager.displayName(address)
        return if (name.isBlank()) kind else name
    }

    private fun showCaptureStep() {
        volumeStep.isVisible = false
        captureStep.isVisible = true
        if (statusLine.text.isEmpty()) {
            statusLine.text = getString(R.string.calibration_status_idle)
        }
    }

    /**
     * The chime is the *phone's*, not the peripheral's.
     *
     * The volume being set here is the volume recordings will be judged at, and
     * that is the phone's media stream. A microphone-only peripheral has no
     * speaker at all, and even a speaker would be a different chain from the one
     * the user will listen on — asking them to tune one and judge with the other
     * is how calibration ends up meaningless.
     */
    private fun playChime() {
        releasePlayer()
        val media = MediaPlayer.create(
            this,
            R.raw.calibration_chime,
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
            0,
        ) ?: return
        player = media
        media.setOnCompletionListener { releasePlayer() }
        media.start()
    }

    private fun updateGainLabel(db: Int) {
        gainLabel.text = getString(R.string.calibration_gain_label, db)
    }

    private fun record() {
        if (!manager.startCalibration(address)) {
            statusLine.text = getString(R.string.calibration_unavailable)
            return
        }
        playButton.isEnabled = false
        statusLine.text = getString(R.string.calibration_status_recording)
        // The device reports progress only by finishing; a card hiccup would
        // otherwise leave this screen saying "recording" forever.
        lifecycleScope.launch {
            delay(15_000)
            val state = manager.calibration.value[address]?.state
            if (state == PeripheralManager.CalibrationView.State.RECORDING ||
                state == PeripheralManager.CalibrationView.State.DOWNLOADING
            ) {
                statusLine.text = getString(R.string.calibration_timed_out)
                recordButton.isEnabled = true
                playButton.isEnabled = manager.calibrationClip(address) != null
            }
        }
    }

    private fun onCalibration(view: PeripheralManager.CalibrationView?) {
        if (view == null) return
        when (view.state) {
            PeripheralManager.CalibrationView.State.RECORDING ->
                statusLine.text = getString(R.string.calibration_status_recording)

            PeripheralManager.CalibrationView.State.DOWNLOADING -> {
                val percent = if (view.total > 0) (view.received * 100 / view.total).toInt() else 0
                statusLine.text = getString(R.string.calibration_status_fetching, percent)
            }

            PeripheralManager.CalibrationView.State.READY -> {
                statusLine.text = getString(R.string.calibration_status_ready)
                playButton.isEnabled = true
                // Play it once without being asked: the point of the loop is to
                // hear the change, and a silent success would hide a bad gain.
                playClip()
            }

            PeripheralManager.CalibrationView.State.FAILED -> {
                statusLine.text = getString(R.string.calibration_unavailable)
                recordButton.isEnabled = true
            }

            PeripheralManager.CalibrationView.State.IDLE -> Unit
        }
        if (view.state == PeripheralManager.CalibrationView.State.READY ||
            view.state == PeripheralManager.CalibrationView.State.FAILED
        ) {
            recordButton.isEnabled = true
        }
    }

    private fun playClip() {
        val clip = manager.calibrationClip(address) ?: return
        releasePlayer()
        val media = MediaPlayer()
        player = media
        runCatching {
            media.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            media.setDataSource(this, Uri.fromFile(clip))
            media.setOnCompletionListener { releasePlayer() }
            media.prepare()
            media.start()
        }.onFailure {
            releasePlayer()
            statusLine.text = getString(R.string.calibration_play_failed)
        }
    }

    private fun releasePlayer() {
        player?.let { media ->
            runCatching { media.stop() }
            runCatching { media.release() }
        }
        player = null
    }

    companion object {
        const val EXTRA_ADDRESS = "address"
    }
}
