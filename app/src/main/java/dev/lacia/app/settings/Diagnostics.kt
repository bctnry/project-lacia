package dev.lacia.app.settings

import android.content.Context
import dev.lacia.app.BuildConfig
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.server.DeviceCredentials
import dev.lacia.app.voice.AssistSetup
import dev.lacia.app.wake.WakeWordSettings
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The diagnostics package: everything a bug report needs, everything sensitive it must not
 * contain.
 *
 * IN: the app version and device, the state summary (provider mode, active persona name,
 * cadence, language locks, wake word state), which voiceprints exist as names, and the full
 * speech-log directory (one .jsonl per episode — the structured record of what the assistant
 * said per episode; it is the artifact responsiveness and misbehavior are judged from).
 *
 * OUT (deliberately): the device token, personal model credentials, and the voiceprint
 * binaries. The transcript record itself is the point of the export and is personal by
 * nature — the user chose to send it — but credentials would turn a bug report into an
 * account compromise, so they are simply never read here.
 *
 * The package lands in `cacheDir/shared/`, which is exactly what the manifest's FileProvider
 * publishes, and the caller offers it through a share sheet.
 */
object Diagnostics {

    /** Builds the package and returns the file to share, or null when nothing could be built. */
    fun build(context: Context): File? = runCatching {
        val appContext = context.applicationContext
        val speechDir = File(appContext.filesDir, "speech")
        val speechFiles = speechDir.listFiles { file -> file.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()

        val state = stateText(appContext, speechFiles)
        val shared = File(appContext.cacheDir, "shared").apply { mkdirs() }
        val target = File(shared, "lacia-diagnostics-${System.currentTimeMillis()}.zip")

        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("diagnostics.txt"))
            zip.write(state.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            speechFiles.forEach { file ->
                zip.putNextEntry(ZipEntry("speech/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        target.takeIf { it.length() > 0 }
    }.getOrNull()

    private fun stateText(appContext: Context, speechFiles: List<File>): String = buildString {
        val credentials = DeviceCredentials(appContext)
        val wake = WakeWordSettings(appContext)
        val onboarding = OnboardingStore(appContext)
        val app = appContext.applicationContext as dev.lacia.app.LaciaApplication

        appendLine("Lacia diagnostics")
        appendLine("generated: ${java.time.Instant.now()}")
        appendLine("app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("device: ${android.os.Build.MODEL}, android ${android.os.Build.VERSION.RELEASE} (api ${android.os.Build.VERSION.SDK_INT})")
        appendLine()
        appendLine("[pairing]")
        appendLine("paired: ${credentials.isPaired}")
        if (credentials.isPaired) {
            appendLine("deployment: ${credentials.serverUrl}")
            appendLine("device name: ${credentials.deviceName}")
            appendLine("account: ${credentials.accountEmail}")
        }
        appendLine()
        appendLine("[assistant state]")
        appendLine("provider mode: ${OnboardingStore(appContext).providerMode ?: "(default)"}")
        appendLine("speech engine: ${app.speechStatus}")
        appendLine("wake word: ${if (wake.enabled) "on — \"${wake.phraseForDisplay()}\"" else "off"}")
        appendLine("wake sensitivity: ${wake.threshold}")
        appendLine("assistant reply lock: ${onboarding.assistantLanguage ?: "(follows the conversation)"}")
        appendLine("screen language: ${onboarding.language ?: "(device default)"}")
        appendLine("assistant role: ${AssistSetup.isDefaultAssistant(appContext)}")
        appendLine()
        appendLine("[settings]")
        appendLine("mid-task cadence: ${dev.lacia.app.settings.AssistantSettings(appContext).cadenceKey}")
        val personaStore = PersonaStore(appContext)
        personaStore.activeId()
            ?.let { id -> personaStore.all().firstOrNull { it.id == id }?.name }
            ?.let { appendLine("active persona: $it (server ${personaStore.pendingBootstrapSync && credentials.isPaired})") }
            ?: appendLine("active persona: (none)")
        appendLine("persona library: ${personaStore.all().joinToString { it.name }.ifEmpty { "(empty)" }}")
        appendLine("voiceprints enrolled: ${File(appContext.filesDir, "voiceprints").listFiles()?.size ?: 0}")
        appendLine()
        appendLine("[speech log] (${speechFiles.size} files)")
        speechFiles.take(20).forEach { appendLine("  ${it.name} — ${it.length()} B") }
        if (speechFiles.isEmpty()) appendLine("  (the speech log directory is empty — episode logging needs a spoken turn)")
        if (speechFiles.size > 20) appendLine("  … ${speechFiles.size - 20} more included in the archive")
    }

    /** The speech directory, for callers that want to show what an export would carry. */
    fun speechFiles(context: Context): List<File> =
        File(context.filesDir, "speech").listFiles { file -> file.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()
}
