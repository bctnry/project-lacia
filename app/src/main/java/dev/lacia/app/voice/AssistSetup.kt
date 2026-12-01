package dev.lacia.app.voice

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.content.Intent
import android.provider.Settings

/**
 * Helpers around the "be the system assistant" handshake.
 *
 * There is no API to grant yourself the assistant role. The user picks it, either through the
 * system settings screen or a role request. What an app can do is find out whether it holds the
 * role and open the screen that lets the user change it.
 */
object AssistSetup {

    /**
     * Two independent signals, because they can disagree: the role can be held while the
     * service is not yet bound as the active one, and the active service can outlive a role
     * change.
     */
    fun isDefaultAssistant(context: Context): Boolean =
        isActiveService(context) || holdsAssistantRole(context)

    /** True once the system has bound our [LaciaVoiceInteractionService] as the active assistant. */
    fun isActiveService(context: Context): Boolean {
        val component = ComponentName(context, LaciaVoiceInteractionService::class.java)
        return VoiceInteractionServiceCompat.isActive(context, component)
    }

    /** True while the assistant role is assigned to this app. Public API since Android 10. */
    fun holdsAssistantRole(context: Context): Boolean {
        // RoleManager is Android 10; below that the role does not exist and the class itself is
        // missing, so the reference has to be unreachable rather than merely returning null.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val roleManager = context.getSystemService(RoleManager::class.java) ?: return false
        return roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
    }

    /**
     * Opens the assistant picker where this app can be selected.
     *
     * The dedicated activity is not present on every OEM build, so fall back through the
     * default-apps screen to plain Settings. Returns false only if nothing at all opened, which
     * the caller should surface rather than pretend worked.
     */
    fun openAssistantSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent("android.settings.VOICE_INPUT_SETTINGS"),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )

        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(intent) }.isSuccess
            if (opened) return true
        }
        return false
    }
}

/**
 * Thin wrapper so the rest of the app does not have to import
 * `android.service.voice.VoiceInteractionService` just to ask a yes/no question.
 */
private object VoiceInteractionServiceCompat {
    fun isActive(context: Context, component: ComponentName): Boolean =
        android.service.voice.VoiceInteractionService.isActiveService(context, component)
}
