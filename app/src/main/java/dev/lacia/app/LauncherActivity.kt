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
 * A dedicated activity rather than a check inside [HomeActivity]: the phone-use suite and the
 * debug scripts start the app by component (`am start -n dev.lacia.app/.LauncherActivity`), and
 * gating the home screen would put onboarding in front of every benchmark episode.
 *
 * The launcher is exported and unfiltered, which is what makes it the adb-reachable entry point;
 * the home it opens is not.
 */
class LauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = when (OnboardingFlow.entryPoint(OnboardingStore(this).completed)) {
            OnboardingFlow.Entry.ONBOARDING -> OnboardingActivity::class.java
            OnboardingFlow.Entry.ASSISTANT -> HomeActivity::class.java
        }
        // CLEAR_TOP | SINGLE_TOP, like onboarding's own hand-off: the phone-use suite starts
        // this activity by component once per episode, and plain starts would stack one more
        // home screen every time. This brings the existing home forward instead.
        startActivity(
            Intent(this, target)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
