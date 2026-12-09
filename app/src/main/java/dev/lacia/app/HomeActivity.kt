package dev.lacia.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.LaciaLocale
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.settings.StatusSummary
import dev.lacia.app.wake.WakeWordService
import dev.lacia.app.wake.WakeWordSettings
import dev.lacia.core.common.PipelineEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The app-icon destination: what a person gets after onboarding, instead of the debug harness.
 *
 * A top bar with the hamburger on the left opens a Material-style navigation drawer that slides
 * over a scrim; the drawer is hand-rolled because this app uses no Material widgets anywhere and
 * a library navigation view would drag its own theme with it. The drawer routes to settings, the
 * wake screen, onboarding and the debug screen. The home body keeps two things: the live state
 * of the assistant and the Talk button, which runs the same sequential turn loop the debug
 * harness runs (first turn includes the spoken wake acknowledgement, then follow-up windows —
 * the answer window stays open because a question deserves its answer).
 *
 * Rotation recreates the activity and starts with the drawer closed; nothing loses state because
 * the drawer holds no state. [attachBaseContext] applies the stored language like every
 * user-facing screen (only the debug screen stays English on purpose).
 */
class HomeActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var talkButton: Button
    private lateinit var turnView: TextView
    private lateinit var scrimView: View
    private lateinit var drawerView: View

    private var turnJob: Job? = null
    private val engine get() = (application as LaciaApplication).engine

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startTurn()
        } else {
            showTurn(getString(R.string.config_wake_needs_mic))
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            closeDrawer()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        DisplayInsets.applyToRoot(this, findViewById(R.id.home_root))

        statusView = findViewById(R.id.home_status)
        talkButton = findViewById(R.id.home_talk)
        turnView = findViewById(R.id.home_turn)
        scrimView = findViewById(R.id.home_scrim)
        drawerView = findViewById(R.id.home_drawer)

        findViewById<TextView>(R.id.home_drawer_version).text =
            getString(R.string.home_drawer_version, versionName())

        // The drawer's width is a fixed 280dp, so the closed shift is known before the first
        // layout: without this the view's default identity translation would draw it open over
        // the content on entry.
        drawerView.translationX = drawerShift()

        findViewById<View>(R.id.home_menu).setOnClickListener { openDrawer() }
        scrimView.setOnClickListener { closeDrawer() }

        fun navigate(closingFirst: Boolean, target: Class<*>) {
            if (closingFirst) closeDrawer()
            startActivity(Intent(this, target))
        }

        findViewById<TextView>(R.id.home_item_home).setOnClickListener {
            // Already here: the tap just closes the drawer, like a nav item selecting itself.
            closeDrawer()
        }
        findViewById<TextView>(R.id.home_item_recordings).setOnClickListener {
            navigate(true, RecordingsActivity::class.java)
        }
        findViewById<TextView>(R.id.home_item_peripherals).setOnClickListener {
            navigate(true, DevicesActivity::class.java)
        }
        findViewById<TextView>(R.id.home_item_settings).setOnClickListener {
            navigate(true, ConfigActivity::class.java)
        }
        findViewById<TextView>(R.id.home_item_wake).setOnClickListener {
            navigate(true, WakeWordSetupActivity::class.java)
        }
        findViewById<TextView>(R.id.home_item_onboarding).setOnClickListener {
            navigate(true, dev.lacia.app.onboarding.OnboardingActivity::class.java)
        }
        findViewById<TextView>(R.id.home_item_debug).setOnClickListener {
            navigate(true, MainActivity::class.java)
        }

        // Back closes the drawer before it leaves the activity.
        onBackPressedDispatcher.addCallback(this, backCallback)

        talkButton.setOnClickListener { startTurnWithPermissionCheck() }

        // The wake word opens this screen with the turn already requested; onNewIntent covers
        // the case where the home is already up.
        if (intent?.getBooleanExtra(EXTRA_AUTO_LISTEN, false) == true) {
            startTurnWithPermissionCheck()
        }

        // The first open after onboarding completes owes the account one bootstrap sync; a
        // failed attempt keeps the marker for the next open. Silent: the sync is a background
        // repair, not a feature the user must see.
        if (OnboardingStore(this).completed &&
            dev.lacia.app.server.DeviceCredentials(this).isPaired &&
            dev.lacia.app.settings.PersonaStore(this).pendingBootstrapSync
        ) {
            lifecycleScope.launch {
                runCatching { dev.lacia.app.server.BootstrapSync.run(this@HomeActivity) }
                    .onSuccess { outcome ->
                        android.util.Log.i(
                            "Lacia.Sync",
                            "first-open bootstrap: ${outcome.personas} personas, language ${outcome.appliedLanguage ?: "unchanged"}",
                        )
                        refreshStatus()
                    }
                    .onFailure { android.util.Log.w("Lacia.Sync", "first-open bootstrap failed", it) }
            }
        }

        refreshStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false)) startTurnWithPermissionCheck()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        // The drawer must not stay open over a different activity's return animation.
        if (backCallback.isEnabled) closeDrawer(animate = false)
    }

    private fun versionName(): String = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("").ifEmpty { "?" }

    // ------------------------------------------------------------- drawer

    /**
     * The closed shift: the drawer rests off-screen to the LEFT of its collapsed position,
     * so the shift is negative by its full width.
     */
    private fun drawerShift(): Float =
        -(resources.displayMetrics.density * 280f)

    private fun openDrawer() {
        backCallback.isEnabled = true
        scrimView.isVisible = true
        scrimView.animate().alpha(0.4f).setDuration(DRAW_ANIM_MS).start()
        drawerView.translationX = drawerShift()
        drawerView.animate().translationX(0f).setDuration(DRAW_ANIM_MS).start()
    }

    private fun closeDrawer(animate: Boolean = true) {
        backCallback.isEnabled = false
        val close = Runnable {
            scrimView.isVisible = false
            scrimView.alpha = 0f
        }
        if (!animate) {
            drawerView.translationX = drawerShift()
            close.run()
            return
        }
        scrimView.animate().alpha(0f).setDuration(DRAW_ANIM_MS).start()
        drawerView.animate()
            .translationX(drawerShift())
            .setDuration(DRAW_ANIM_MS)
            .withEndAction { close.run() }
            .start()
    }

    // ------------------------------------------------------------- status

    private fun refreshStatus() {
        statusView.text = StatusSummary.summary(this)
    }

    // ------------------------------------------------------------- a turn

    private fun startTurnWithPermissionCheck() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startTurn()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * The debug harness's turn loop, unchanged in shape: the first turn waits as long as it takes
     * and acks aloud, follow-ups and answers run inside their windows, and the wake service gets
     * the microphone back afterwards.
     */
    private fun startTurn() {
        turnJob?.cancel()
        talkButton.isEnabled = false
        turnView.isVisible = true
        turnView.text = ""

        turnJob = lifecycleScope.launch {
            try {
                var turns = 0
                var asked = false
                while (true) {
                    var question = false
                    var completed = false
                    val window = when {
                        turns == 0 -> null
                        asked -> ANSWER_WINDOW_MS
                        else -> FOLLOW_UP_WINDOW_MS
                    }

                    engine.listenOnce(window).collect { event ->
                        when (event) {
                            PipelineEvent.HotwordDetected -> Unit

                            is PipelineEvent.Partial -> turnView.text = "… ${event.text}"

                            is PipelineEvent.Utterance -> showTurn("heard: ${event.text}")

                            is PipelineEvent.Reply -> showTurn("lacia: ${event.text}")

                            is PipelineEvent.Failed -> showTurn("failed: ${event.reason}")

                            is PipelineEvent.TurnFinished -> {
                                turnView.append("\n${event.summary}")
                                question = event.awaitingAnswer
                                completed = true
                            }

                            PipelineEvent.FollowUpExpired -> {
                                showTurn("no follow-up")
                                completed = false
                            }
                        }
                    }

                    turns++
                    if (!completed || turns >= MAX_TURNS) break
                    asked = question
                    showTurn("--- follow-up ---")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                showTurn("error: ${throwable.message}")
            } finally {
                talkButton.isEnabled = true
                refreshStatus()
                if (WakeWordSettings(this@HomeActivity).enabled) {
                    WakeWordService.resume(this@HomeActivity)
                }
            }
        }
    }

    private fun showTurn(line: String) {
        turnView.append(if (turnView.text.isEmpty()) line else "\n$line")
    }

    companion object {
        /** The drawer's slide, in milliseconds; snappy like a Material drawer. */
        const val DRAW_ANIM_MS = 220L

        /** Set by the wake-word service when the wake phrase fires; the home starts a turn. */
        const val EXTRA_AUTO_LISTEN = "auto_listen"

        /**
         * The window after a reply. Reported too short in use: ten seconds is the pause a
         * thought takes before the follow-up, not the pause between words.
         */
        private const val FOLLOW_UP_WINDOW_MS = 10_000L
        private const val ANSWER_WINDOW_MS = 20_000L
        private const val MAX_TURNS = 6
    }
}
