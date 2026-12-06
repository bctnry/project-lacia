package dev.lacia.app.server

import android.content.Context
import dev.lacia.app.onboarding.OnboardingLanguage
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.settings.PersonaStore
import dev.lacia.core.router.HostedServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * One bootstrap sync, the phone's whole relationship with the account in a single call
 * (SERVER_API_DOC §8): the on-device language choices are offered as `POST /v1/sync` seeds
 * (insert-if-absent server-side — a fresh device cannot overwrite another device's choice),
 * the answer's settings are applied locally, and the persona library replaces the
 * server-sourced rows exactly.
 *
 * Every sync call site runs through here — onboarding completes and opens the home, a pairing
 * succeeds, the settings screen's manual button — so the pending flag semantics live in one
 * place: a SUCCESS clears the [PersonaStore.pendingBootstrapSync] marker no matter who ran
 * it, a failure leaves it for the next open to retry.
 */
object BootstrapSync {

    data class Outcome(
        val personas: Int,
        val settingsUpdatedAt: String?,
        val appliedLanguage: String?,
        val appliedAssistant: String?,
        val appliedActivePersona: String?,
    )

    suspend fun run(context: Context): Outcome = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val credentials = dev.lacia.app.server.DeviceCredentials(appContext)
        check(credentials.isPaired) { "the device is not paired" }

        val onboarding = OnboardingStore(appContext)
        val seed = JSONObject()
        onboarding.language?.takeIf { it.isNotBlank() }?.let { seed.put("language", it) }
        onboarding.assistantLanguage?.takeIf { it.isNotBlank() }?.let { seed.put("assistant.language", it) }

        val store = PersonaStore(appContext)
        val localPersonas = store.all().filter { it.source == PersonaStore.SOURCE_LOCAL }
        val localActive = store.activeId()
            ?.let { id -> store.all().firstOrNull { it.id == id } }
            ?.takeIf { it.source == PersonaStore.SOURCE_LOCAL }
            ?.name
        val request = HostedServer.SyncRequest(
            seedSettings = seed,
            uploadPersonas = localPersonas.map { HostedServer.PersonaUpload(it.name, it.prompt) },
            activePersona = localActive,
        )
        val account = HostedServer(credentials.serverUrlOrDefault).sync(credentials.deviceToken, request)

        // Uploaded local rows came back as server personas: drop the local copy so the
        // library has one row per name and the account owns it from now on.
        val personaCount = store.syncServer(account.personas)
        store.removeLocalByNames(localPersonas.map { it.name })

        // A language already stored on the account wins over the device's: it is the shared
        // choice the doc's contract hands to every fresh screen after onboarding.
        var appliedLanguage: String? = null
        val sharedLanguage = account.settings.optString("language")
        if (sharedLanguage.isNotBlank() && sharedLanguage != onboarding.language) {
            val known = OnboardingLanguage.ALL.firstOrNull { it.tag.equals(sharedLanguage, ignoreCase = true) }
            onboarding.language = known?.tag ?: sharedLanguage
            if (known != null) onboarding.languageLabel = known.label
            appliedLanguage = sharedLanguage
        }
        var appliedAssistant: String? = null
        val sharedAssistant = account.settings.optString("assistant.language")
        if (sharedAssistant.isNotBlank() && sharedAssistant != onboarding.assistantLanguage) {
            onboarding.assistantLanguage = sharedAssistant
            appliedAssistant = sharedAssistant
        }

        // The account's active persona applies only when this device has none, or its current
        // choice is itself server-sourced. A local persona is device-private: a sync must not
        // silently replace it.
        val current = store.activeId()?.let { id -> store.all().firstOrNull { it.id == id } }
        var appliedActivePersona: String? = null
        if (current == null || current.source == PersonaStore.SOURCE_SERVER) {
            val shared = account.activePersona?.let { name ->
                store.all().firstOrNull { it.source == PersonaStore.SOURCE_SERVER && it.name == name }
            }
            store.setActive(shared?.id)
            appliedActivePersona = shared?.name
        }

        store.pendingBootstrapSync = false
        Outcome(
            personas = personaCount,
            settingsUpdatedAt = account.settingsUpdatedAt,
            appliedLanguage = appliedLanguage,
            appliedAssistant = appliedAssistant,
            appliedActivePersona = appliedActivePersona,
        )
    }
}
