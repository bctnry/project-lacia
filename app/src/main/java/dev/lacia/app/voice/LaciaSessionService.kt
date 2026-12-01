package dev.lacia.app.voice

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Creates a session per assist invocation. The system owns session lifetime, so the only job
 * here is handing back a fresh instance.
 */
class LaciaSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession = LaciaSession(this)
}
