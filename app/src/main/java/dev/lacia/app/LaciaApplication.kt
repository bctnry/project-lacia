package dev.lacia.app

import android.app.Application
import dev.lacia.app.engine.AssistantEngine
import dev.lacia.app.settings.LlmRuntime
import dev.lacia.app.settings.LlmSettingsStore
import dev.lacia.core.asr.MockTranscriber
import dev.lacia.core.asr.SenseVoiceTranscriber
import dev.lacia.core.asr.Transcriber
import dev.lacia.core.audio.AdaptiveVad
import dev.lacia.core.audio.AudioCapture
import dev.lacia.core.common.Phrases
import dev.lacia.core.common.SpeechLog
import dev.lacia.core.router.Conversation
import dev.lacia.core.router.IntentClassifier
import dev.lacia.core.router.phone.PhoneUseSkill
import dev.lacia.core.router.Router
import dev.lacia.core.tts.PlatformSynthesizer
import dev.lacia.core.tts.FileSpeechLogSink
import dev.lacia.core.tts.RecordedSynthesizer
import dev.lacia.core.tts.ScriptSynthesizer
import dev.lacia.core.tts.SherpaSynthesizer
import dev.lacia.skills.SkillRegistry
import dev.lacia.app.accessibility.AccessibilityPhoneController
import dev.lacia.app.debug.BenchPrompt
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.timer.AndroidTimerAlarm
import dev.lacia.skills.impl.CancelTimerSkill
import dev.lacia.skills.impl.OpenAppSkill
import dev.lacia.skills.impl.ClockSkill
import dev.lacia.skills.impl.TimerSkill
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Single wiring point for the whole pipeline.
 *
 * Language-model settings are not chosen here: [llm] reads them from device storage, which the
 * settings screen writes, and the router asks it for a client on every turn. That is what makes
 * entering a key or changing the model take effect without a rebuild.
 */
class LaciaApplication : Application() {

    lateinit var engine: AssistantEngine
        private set

    lateinit var llm: LlmRuntime
        private set

    /** Shared with the wake-word service so one recogniser instance serves both. */
    lateinit var transcriber: Transcriber
        private set

    /** Shared so the timer receiver does not load a second copy of the speech models. */
    lateinit var synthesizer: dev.lacia.core.tts.Synthesizer
        private set

    lateinit var llmSettings: LlmSettingsStore
        private set

    /** Speaker check for commands; null-safe by design, the engine skips it when nobody is enrolled. */
    lateinit var voiceGate: dev.lacia.app.voice.VoiceGate
        private set

    /**
     * Hardware peripherals (contract/peripheral-ble): application-scoped so links
     * survive navigation between screens.
     */
    lateinit var peripherals: dev.lacia.app.peripheral.PeripheralManager
        private set

    /** Human-readable state for the debug screen. "off" here is the common confusion. */
    var speechStatus: String = "off"
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()

        voiceGate = dev.lacia.app.voice.VoiceGate(this)

        peripherals = dev.lacia.app.peripheral.PeripheralManager(this)

        // The phone agent may route its model calls through the hosted-loop server's
        // gateway (SERVER_API_DOC.md): the server then holds the model keys, meters and
        // logs every agent decision. Chat and the router keep the in-app provider, whose
        // streaming protects time-to-first-word.
        val deviceCredentials = dev.lacia.app.server.DeviceCredentials(this)
        val onboardingStoreForMode = OnboardingStore(this)
        llmSettings = LlmSettingsStore(this)

        // The provider mode chosen in onboarding or settings decides who serves the agent's
        // abilities, resolved per call so a settings change applies from the very next step:
        //
        // - a recorded hosted decision (official / self-hosted): the paired deployment's gateway;
        // - a recorded llm-only decision: the on-device model exactly as configured — whatever
        //   pairing exists stays unused for abilities, which is the point of the switch;
        // - a recorded no-llm decision: nothing;
        // - no recorded decision: the exact precedence this build has always had — a paired
        //   device is hosted, an unpaired one falls to the build-time bench credential (whose
        //   benchmark episodes must keep working) and then to the on-device model.
        //
        // LlmRuntime gates the on-device model by the same mode, so in hosted and no-llm modes
        // its status line carries the hosted answer instead of a client.
        llm = LlmRuntime(
            llmSettings,
            modeProvider = { onboardingStoreForMode.effectiveMode() },
            hostedServerName = { deviceCredentials.serverUrl.ifBlank { null } },
        )
        // Hosted mode's decide client: the same conditions that make the gateway usable
        // (paired + official/self-hosted) mean the app can hand the whole loop to the
        // server instead of relaying model calls itself. The phone becomes the executor.
        val hostedDecideProvider: () -> dev.lacia.core.router.AgentDecideClient? = {
            val mode = onboardingStoreForMode.providerMode
            if (mode == OnboardingStore.MODE_OFFICIAL || mode == OnboardingStore.MODE_SELF_HOSTED) {
                if (deviceCredentials.isPaired) {
                    dev.lacia.core.router.AgentDecideClient(
                        deviceCredentials.serverUrlOrDefault,
                        deviceCredentials.deviceToken,
                        deviceCredentials.layerAPublicRaw(),
                    )
                } else {
                    null
                }
            } else {
                null
            }
        }
        val agentGatewayProvider: () -> dev.lacia.core.router.LlmClient? = {
            when (onboardingStoreForMode.providerMode) {
                OnboardingStore.MODE_NO_LLM -> null
                OnboardingStore.MODE_OFFICIAL,
                OnboardingStore.MODE_SELF_HOSTED,
                -> deviceCredentials.gatewayClient().takeIf { deviceCredentials.isPaired }

                OnboardingStore.MODE_LLM_ONLY -> llm.current
                null -> when {
                    deviceCredentials.isPaired -> deviceCredentials.gatewayClient()
                    BuildConfig.AGENT_GATEWAY_URL.isNotBlank() -> {
                        dev.lacia.core.router.HostedLlmClient(
                            BuildConfig.AGENT_GATEWAY_URL,
                            BuildConfig.AGENT_GATEWAY_TOKEN,
                        )
                    }
                    else -> llm.current
                }

                else -> llm.current
            }
        }

        val timerAlarm = AndroidTimerAlarm(this)
        val phoneController = AccessibilityPhoneController(this)
        val registry = SkillRegistry(
            listOf(
                CancelTimerSkill(timerAlarm),
                TimerSkill(applicationScope, timerAlarm),
                /** One tool answers date and time together: a model picking between two
                 *  near-identical tools is how content questions drifted to the clock. */
                ClockSkill(ClockSkill.Kind.DATETIME),
                OpenAppSkill(phoneController),
                /**
                 * Fifty-two productive steps, not twenty: a task that converts a source file
                 * spends 5–10 steps reading it and 5–8 more per converted item, and the early
                 * cap is what made multi-item tasks end in "I could not finish that in N steps".
                 */
                PhoneUseSkill(
                    agentGatewayProvider,
                    phoneController,
                    hostedDecideProvider = hostedDecideProvider,
                    maxSteps = 160,
                    // Resolved per episode inside the skill, so changing the setting applies
                    // from the next task.
                    cadenceProvider = {
                        dev.lacia.core.router.phone.SpeechCadence.fromKey(
                            dev.lacia.app.settings.AssistantSettings(this).cadenceKey,
                        )
                    },
                ),
                // The spoken form of the wake screen's voice enrollment (「开始声纹录制」):
                // with prints enrolled the engine's gate only reaches skills for matched
                // voices, so who may enroll is decided before this runs.
                dev.lacia.app.voice.VoiceEnrollSkill(voiceGate),
            ),
        )

        transcriber = buildTranscriber()

        // The wake matcher compares what the recogniser wrote across its per-utterance language
        // flips; the platform's ICU supplies the sound spellings that make those comparable.
        dev.lacia.core.wake.PhraseMatcher.romanizer = dev.lacia.app.wake.IcuRomanizer
        // Installing the romanizer is now class-init-cheap; the ICU tables load on this
        // background warm-up instead of the startup main thread (see IcuRomanizer).
        applicationScope.launch {
            runCatching { dev.lacia.core.wake.PhraseMatcher.romanizer.romanize("嘿") }
        }

        val defaultPhrases = if (BuildConfig.ASSISTANT_LANG.startsWith("zh")) {
            Phrases.chinese
        } else {
            Phrases.english
        }

        // Misclassification is a confidence question, not a crash question: a model that fails to
        // load leaves the assistant on grammar plus the language model, as before.
        val intents = runCatching {
            assets.open("model-intents/lacia-intents.bin").use { IntentClassifier(it.readBytes()) }
        }.onFailure { android.util.Log.w("Lacia.Router", "intent model unavailable", it) }.getOrNull()

        // The reply-language lock: null follows the conversation; a locked tag pins both the
        // model (this directive) and the fixed phrases (Phrases.forTag in the engine).
        val replyDirective: () -> String? = {
            when (onboardingStoreForMode.assistantLanguage?.lowercase()) {
                "en" -> "Always reply in English."
                "ja" -> "Always reply in Japanese."
                "ko" -> "Always reply in Korean."
                "zh-hans" -> "Always reply in Simplified Chinese (简体中文)."
                "zh-hant" -> "Always reply in Traditional Chinese (繁體中文)."
                "yue" -> "Always reply in Cantonese, written in Traditional Chinese (廣東話，用繁體中文書寫)."
                else -> null
            }
        }
        // The conversation's own client. In LLM-only mode that is the on-device model; in
        // official/self-hosted mode LlmRuntime deliberately holds no client, and the hosted
        // gateway is the only model — without this fallback every request that no skill
        // pattern matches (an arbitrary goal, a classification) was answered "Unhandled".
        val conversationClient: () -> dev.lacia.core.router.LlmClient? = {
            llm.current ?: when (onboardingStoreForMode.providerMode) {
                OnboardingStore.MODE_OFFICIAL,
                OnboardingStore.MODE_SELF_HOSTED,
                -> deviceCredentials.gatewayClient().takeIf { deviceCredentials.isPaired }
                else -> null
            }
        }
        val router = Router(
            registry,
            llmProvider = conversationClient,
            intents = intents,
            replyDirective = replyDirective,
            // The active persona's prompt, or none: the persona library is device storage, so
            // it colours the model's replies in hosted mode and LLM-only alike.
            personaDirective = { dev.lacia.app.settings.PersonaStore(this).activePrompt() },
        )

        // Speech is wired behind the observability chokepoint: logcat sees every utterance as
        // `Lacia.Speech`, and the same lines land in files/speech/*.jsonl, one file per episode.
        // The artifact exists because the benchmark emulator has no audio sink and its verdicts
        // judge app state — this record is how responsiveness gets looked at at all.
        SpeechLog.sink = FileSpeechLogSink(java.io.File(filesDir, "speech"))
        synthesizer = RecordedSynthesizer(
            ScriptSynthesizer(PlatformSynthesizer(this), SherpaSynthesizer(this)),
        )
        applicationScope.launch { runCatching { synthesizer.warmUp() } }

        engine = AssistantEngine(
            context = this,
            transcriberName = transcriber::class.java.simpleName,
            capture = AudioCapture(),
            transcriber = transcriber,
            synthesizer = synthesizer,
            vad = AdaptiveVad(),
            conversation = Conversation(router),
            defaultPhrases = defaultPhrases,
            voiceGate = voiceGate,
        )

        // Debug builds only: the file-prompt hook the phone-use suite drives
        // (scripts/agent-suite.sh). A release build must not execute commands placed in its
        // own storage, so the check lives here rather than inside the watcher.
        if (BuildConfig.DEBUG) {
            BenchPrompt.start(this, applicationScope)
        }
    }

    /**
     * SenseVoice: one model for Mandarin, English, Cantonese, Japanese and Korean, with
     * per-utterance language detection.
     *
     * The speech model is not a runtime setting: it is a 240 MB asset packaged in the app. The
     * settings screen covers the language model, whose address, model name and key change often.
     */
    private fun buildTranscriber(): Transcriber {
        val modelPresent = runCatching {
            assets.list(SPEECH_ASSET_DIR).orEmpty().isNotEmpty()
        }.getOrDefault(false)

        if (!modelPresent) {
            speechStatus =
                "off — asset $SPEECH_ASSET_DIR missing (run scripts/fetch-sensevoice-model.sh)"
        } else {
            speechStatus = "SenseVoice zh/en/ja/ko/yue (offline)"
        }

        // No mock fallback: a mock would appear to work and quietly ignore the user. A missing
        // model fails with an instruction instead.
        return SenseVoiceTranscriber(this, SPEECH_ASSET_DIR)
    }

    /**
     * Kept for wiring the pipeline without any model, for example on a machine where the 240 MB
     * download is not worth it yet.
     */
    @Suppress("unused")
    private fun mockTranscriber(): Transcriber = MockTranscriber()

    private companion object {
        const val SPEECH_ASSET_DIR = "model-sensevoice"
    }
}
