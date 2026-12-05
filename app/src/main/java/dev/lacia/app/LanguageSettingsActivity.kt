package dev.lacia.app

import android.content.Context
import android.content.res.ColorStateList
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.activity.ComponentActivity
import android.os.Bundle
import android.view.View
import android.widget.TextView
import dev.lacia.app.LaciaLocale
import dev.lacia.app.onboarding.OnboardingLanguage
import dev.lacia.app.onboarding.OnboardingStore

/**
 * The preferred language, edited after onboarding.
 *
 * The list is [OnboardingLanguage.ALL] — exactly what the onboarding language screen shows, with
 * the same bilingual labels — and the choice lands in the same store, which the locale wrapper
 * applies to every user-facing screen. A tap saves and recreates the activity so the screen
 * itself re-resolves in the new language, the way the onboarding screen hands its next step
 * across recreation.
 */
class LanguageSettingsActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_language_settings)
        DisplayInsets.applyToRoot(this, findViewById(R.id.language_root))

        findViewById<TextView>(R.id.language_back).setOnClickListener { finish() }

        val store = OnboardingStore(this)
        val currentTag = store.language
        val density = resources.displayMetrics.density
        val group = findViewById<RadioGroup>(R.id.language_group)

        var saving = true
        for (language in OnboardingLanguage.ALL) {
            val row = RadioButton(this).apply {
                id = View.generateViewId()
                text = language.label
                textSize = 16f
                minHeight = dp(48)
                setPadding(paddingLeft, dp(12), paddingRight, dp(12))
                buttonTintList = ColorStateList.valueOf(getColor(R.color.onb_primary))
                setTextColor(getColor(R.color.onb_text_primary))
                tag = language.tag

                if (language.tag == currentTag) isChecked = true
            }
            group.addView(row)
        }
        saving = false

        group.setOnCheckedChangeListener { _, checkedId ->
            if (saving) return@setOnCheckedChangeListener
            val language = OnboardingLanguage.ALL.firstOrNull {
                group.findViewById<View>(checkedId)?.tag == it.tag
            } ?: return@setOnCheckedChangeListener
            // The locale wrapper reads this store at the next attach, so recreating applies the
            // choice to this screen immediately, exactly like the onboarding flow does.
            store.language = language.tag
            store.languageLabel = language.label
            recreate()
        }

        buildAssistantReplySection()
    }

    /**
     * The assistant-reply lock. The first row ("follow the conversation") clears the preference;
     * a language row pins every spoken reply to it. Selecting here changes nothing about the
     * screen language, so this group never recreates the activity — the model (Router directive)
     * and the engine's fixed phrases pick it up on the next turn.
     */
    private fun buildAssistantReplySection() {
        val store = OnboardingStore(this)
        val lock = store.assistantLanguage
        val density = resources.displayMetrics.density
        val group = findViewById<RadioGroup>(R.id.assistant_language_group)

        var saving = true
        fun addRow(tag: String, label: String, checked: Boolean) {
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 16f
                minHeight = dp(48)
                setPadding(paddingLeft, dp(12), paddingRight, dp(12))
                buttonTintList = ColorStateList.valueOf(getColor(R.color.onb_primary))
                setTextColor(getColor(R.color.onb_text_primary))
                this.tag = tag
                if (checked) isChecked = true
            })
        }

        addRow("", getString(R.string.assistant_reply_follow), lock == null)
        for (language in OnboardingLanguage.ALL) {
            addRow(language.tag, language.label, lock == language.tag)
        }
        saving = false

        group.setOnCheckedChangeListener { _, checkedId ->
            if (saving) return@setOnCheckedChangeListener
            store.assistantLanguage = group.findViewById<View>(checkedId)?.tag?.toString()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    private fun dp(value: Int): Int =
        (resources.displayMetrics.density * value).toInt()
}
