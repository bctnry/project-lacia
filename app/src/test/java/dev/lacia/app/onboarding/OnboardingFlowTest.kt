package dev.lacia.app.onboarding

import dev.lacia.app.onboarding.OnboardingFlow.Entry
import dev.lacia.app.onboarding.OnboardingFlow.Provider
import dev.lacia.app.onboarding.OnboardingFlow.Step
import dev.lacia.app.onboarding.OnboardingFlow.WakeRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The onboarding routing, independent of the Activity's views.
 *
 * The prototype has a back graph that does not mirror the forward path (the last screens return
 * to training, not to the provider), so every edge is asserted here rather than left to a manual
 * tap-through.
 */
class OnboardingFlowTest {

    @Test
    fun `a fresh install opens onboarding, a completed one opens the assistant`() {
        assertEquals(Entry.ONBOARDING, OnboardingFlow.entryPoint(completed = false))
        assertEquals(Entry.ASSISTANT, OnboardingFlow.entryPoint(completed = true))
    }

    @Test
    fun `the microphone notice appears only when the permission is missing`() {
        assertEquals(Step.MIC_NOTICE, OnboardingFlow.afterLanguage(hasMicrophone = false))
        assertEquals(Step.PROVIDER, OnboardingFlow.afterLanguage(hasMicrophone = true))
    }

    @Test
    fun `each provider has its own setup screen`() {
        assertEquals(Step.OFFICIAL_LOGIN, OnboardingFlow.afterProvider(Provider.OFFICIAL))
        assertEquals(Step.SELF_HOSTED_LOGIN, OnboardingFlow.afterProvider(Provider.SELF_HOSTED))
        assertEquals(Step.LLM_ONLY, OnboardingFlow.afterProvider(Provider.LLM_ONLY))
        assertEquals(Step.WAKE_SELECT, OnboardingFlow.afterProvider(Provider.NO_LLM))
    }

    @Test
    fun `a successful setup returns to the wake choice`() {
        assertEquals(Step.WAKE_SELECT, OnboardingFlow.afterSetup())
    }

    @Test
    fun `the wake phrase choice routes to training or to the custom phrase screen`() {
        assertEquals(Step.WAKE_TRAIN, OnboardingFlow.afterWakeSelect(WakeRoute.BUILT_IN))
        assertEquals(Step.WAKE_CUSTOM, OnboardingFlow.afterWakeSelect(WakeRoute.CUSTOM))
        assertEquals(Step.WAKE_TRAIN, OnboardingFlow.afterWakeCustom())
    }

    @Test
    fun `the forward path from training reaches the end screen`() {
        assertEquals(Step.WAKE_VERIFY, OnboardingFlow.afterWakeTrain())
        assertEquals(Step.PHONE_CONTROL, OnboardingFlow.afterWakeVerify())
        assertEquals(Step.DONE, OnboardingFlow.afterPhoneControl())
    }

    @Test
    fun `every screen except the first has a back target that is not itself`() {
        Step.entries.forEach { step ->
            val back = OnboardingFlow.backTarget(step)
            if (step == Step.LANGUAGE) {
                assertNull("the language screen is the flow's start", back)
            } else {
                assertNotNull("$step has no back target", back)
                assertNotEquals("$step goes back to itself", step, back)
            }
        }
    }

    @Test
    fun `the prototype's back graph is preserved`() {
        assertEquals(Step.LANGUAGE, OnboardingFlow.backTarget(Step.MIC_NOTICE))
        assertEquals(Step.LANGUAGE, OnboardingFlow.backTarget(Step.PROVIDER))
        assertEquals(Step.PROVIDER, OnboardingFlow.backTarget(Step.OFFICIAL_LOGIN))
        assertEquals(Step.PROVIDER, OnboardingFlow.backTarget(Step.SELF_HOSTED_LOGIN))
        assertEquals(Step.PROVIDER, OnboardingFlow.backTarget(Step.LLM_ONLY))
        assertEquals(Step.PROVIDER, OnboardingFlow.backTarget(Step.NO_LLM))
        assertEquals(Step.PROVIDER, OnboardingFlow.backTarget(Step.WAKE_SELECT))
        assertEquals(Step.WAKE_SELECT, OnboardingFlow.backTarget(Step.WAKE_CUSTOM))
        // The sketch says the last screens return to training, not to the provider.
        assertEquals(Step.WAKE_TRAIN, OnboardingFlow.backTarget(Step.WAKE_VERIFY))
        assertEquals(Step.WAKE_TRAIN, OnboardingFlow.backTarget(Step.DONE))
        assertEquals(Step.WAKE_VERIFY, OnboardingFlow.backTarget(Step.PHONE_CONTROL))
    }

    @Test
    fun `the happy path terminates on the end screen`() {
        val seen = mutableListOf(Step.LANGUAGE)
        var step = OnboardingFlow.afterLanguage(hasMicrophone = true).also { seen.add(it) }
        step = OnboardingFlow.afterProvider(Provider.OFFICIAL).also { seen.add(it) }
        step = OnboardingFlow.afterSetup().also { seen.add(it) }
        step = OnboardingFlow.afterWakeSelect(WakeRoute.BUILT_IN).also { seen.add(it) }
        step = OnboardingFlow.afterWakeTrain().also { seen.add(it) }
        step = OnboardingFlow.afterWakeVerify().also { seen.add(it) }
        step = OnboardingFlow.afterPhoneControl().also { seen.add(it) }

        assertEquals(Step.DONE, step)
        assertEquals(
            listOf(
                Step.LANGUAGE,
                Step.PROVIDER,
                Step.OFFICIAL_LOGIN,
                Step.WAKE_SELECT,
                Step.WAKE_TRAIN,
                Step.WAKE_VERIFY,
                Step.PHONE_CONTROL,
                Step.DONE,
            ),
            seen,
        )
    }

    @Test
    fun `the custom phrase path inserts the custom screen before training`() {
        var step = OnboardingFlow.afterWakeSelect(WakeRoute.CUSTOM)
        assertEquals(Step.WAKE_CUSTOM, step)
        step = OnboardingFlow.afterWakeCustom()
        assertEquals(Step.WAKE_TRAIN, step)
    }

    @Test
    fun `no provider path skips the setup screens`() {
        // The no-LLM route is the only one that goes straight to the wake choice.
        assertEquals(Step.WAKE_SELECT, OnboardingFlow.afterProvider(Provider.NO_LLM))
        listOf(Provider.OFFICIAL, Provider.SELF_HOSTED, Provider.LLM_ONLY).forEach { provider ->
            assertTrue(
                "provider $provider must pass through its setup screen",
                OnboardingFlow.afterProvider(provider) != Step.WAKE_SELECT,
            )
        }
    }
}
