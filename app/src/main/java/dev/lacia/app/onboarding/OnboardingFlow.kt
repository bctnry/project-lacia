package dev.lacia.app.onboarding

/**
 * The onboarding state machine, kept out of the Activity so every edge can be tested on the JVM.
 *
 * The prototype defines both the forward path and a back graph that does not simply mirror it:
 * the training screen and the final screen both go back to training, not to the provider — the
 * "setup 3" boundary the sketch draws. Routing lives here so a unit test can assert all of it,
 * including the edges a user reaches with the system back gesture.
 */
object OnboardingFlow {

    enum class Step {
        LANGUAGE, MIC_NOTICE, PROVIDER,
        OFFICIAL_LOGIN, SELF_HOSTED_LOGIN, LLM_ONLY, NO_LLM,
        WAKE_SELECT, WAKE_CUSTOM, WAKE_TRAIN, WAKE_VERIFY, PHONE_CONTROL, DONE,
    }

    enum class Provider { OFFICIAL, SELF_HOSTED, LLM_ONLY, NO_LLM }

    enum class WakeRoute { BUILT_IN, CUSTOM }

    /** What the launcher should open: the first-run flow or the assistant screen. */
    enum class Entry { ASSISTANT, ONBOARDING }

    fun entryPoint(completed: Boolean): Entry =
        if (completed) Entry.ASSISTANT else Entry.ONBOARDING

    /** After the language screen: ask for the microphone first when it has not been granted. */
    fun afterLanguage(hasMicrophone: Boolean): Step =
        if (hasMicrophone) Step.PROVIDER else Step.MIC_NOTICE

    /** The prototype's own back graph; null means the flow has no earlier screen. */
    fun backTarget(step: Step): Step? = when (step) {
        Step.LANGUAGE -> null
        Step.MIC_NOTICE, Step.PROVIDER -> Step.LANGUAGE
        Step.OFFICIAL_LOGIN, Step.SELF_HOSTED_LOGIN, Step.LLM_ONLY, Step.NO_LLM, Step.WAKE_SELECT ->
            Step.PROVIDER
        Step.WAKE_CUSTOM -> Step.WAKE_SELECT
        // Training returns to the wake-phrase choice; the final screens return to training,
        // matching the in-screen back buttons and the sketch's arrows.
        Step.WAKE_TRAIN -> Step.WAKE_SELECT
        Step.DONE -> Step.WAKE_TRAIN
        Step.WAKE_VERIFY -> Step.WAKE_TRAIN
        Step.PHONE_CONTROL -> Step.WAKE_VERIFY
    }

    fun afterProvider(provider: Provider): Step = when (provider) {
        Provider.OFFICIAL -> Step.OFFICIAL_LOGIN
        Provider.SELF_HOSTED -> Step.SELF_HOSTED_LOGIN
        Provider.LLM_ONLY -> Step.LLM_ONLY
        Provider.NO_LLM -> Step.WAKE_SELECT
    }

    /** After the provider-specific setup succeeds (pairing, sign-in, or an LLM check). */
    fun afterSetup(): Step = Step.WAKE_SELECT

    fun afterWakeSelect(route: WakeRoute): Step =
        if (route == WakeRoute.BUILT_IN) Step.WAKE_TRAIN else Step.WAKE_CUSTOM

    fun afterWakeCustom(): Step = Step.WAKE_TRAIN

    fun afterWakeTrain(): Step = Step.WAKE_VERIFY

    fun afterWakeVerify(): Step = Step.PHONE_CONTROL

    fun afterPhoneControl(): Step = Step.DONE
}
