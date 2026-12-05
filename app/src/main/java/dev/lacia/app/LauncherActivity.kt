package dev.lacia.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.lacia.app.onboarding.OnboardingActivity
import dev.lacia.app.onboarding.OnboardingFlow
import dev.lacia.app.onboarding.OnboardingStore

/**
 * The launcher entry, and the first-run boundary the onboarding prototype describes.
 *
 * A dedicated activity rather than a check inside [MainActivity]: the benchmark harness and the
 * debug scripts start MainActivity by component (`am start -n dev.lacia.app/.MainActivity`), so
 * gating there would put onboarding in front of every benchmark episode. The launcher is only
 * what a person taps.
 */
class LauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = when (OnboardingFlow.entryPoint(OnboardingStore(this).completed)) {
            OnboardingFlow.Entry.ONBOARDING -> OnboardingActivity::class.java
            OnboardingFlow.Entry.ASSISTANT -> HomeActivity::class.java
        }
        startActivity(Intent(this, target))
        finish()
    }
}
