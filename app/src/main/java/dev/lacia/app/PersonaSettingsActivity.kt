package dev.lacia.app

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.LaciaLocale
import dev.lacia.app.server.DeviceCredentials
import dev.lacia.app.settings.PersonaStore
import dev.lacia.core.router.HostedServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The persona screen: the library, the active choice, and the sync into the paired deployment.
 *
 * Rows come from [PersonaStore.all] — server-sourced badges stay read-only here (the dashboard
 * owns them; deleting locally would resurrect on the next sync), local ones edit and delete
 * freely. Tapping a row makes it active; the first row returns to no persona at all, which is
 * precisely the default the feature defines: no prompt, no special behaviour.
 *
 * The sync button appears only when the device is paired: unpaired phones (LLM-only, no
 * deployment) still hold and use local personas — that was the point of keeping the library
 * in device storage.
 */
class PersonaSettingsActivity : ComponentActivity() {

    private val store by lazy { PersonaStore(this) }
    private lateinit var listContainer: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var syncRow: View

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_persona_settings)

        findViewById<View>(R.id.persona_back).setOnClickListener { finish() }
        listContainer = findViewById(R.id.persona_list_container)
        statusView = findViewById(R.id.persona_status)
        syncRow = findViewById(R.id.persona_sync_row)
        findViewById<TextView>(R.id.persona_sync).setOnClickListener { syncNow() }
        findViewById<TextView>(R.id.persona_add).setOnClickListener { editDialog(null) }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun paired(): Boolean = DeviceCredentials(this).isPaired

    private fun refresh() {
        syncRow.isVisible = paired()
        statusView.isVisible = false
        listContainer.removeAllViews()
        val personas = store.all()
        val active = store.activeId()

        val rowDensity = resources.displayMetrics.density
        fun freshRow(onClick: (() -> Unit)? = null, selected: Boolean = false): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (rowDensity * 64).toInt()
            setPadding((rowDensity * 20).toInt(), (rowDensity * 8).toInt(), (rowDensity * 16).toInt(), (rowDensity * 8).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (rowDensity * 8).toInt() }
            background = getDrawable(if (selected) R.drawable.config_card_selected else R.drawable.config_card)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }

        fun addRow(selected: Boolean = false, view: TextView.() -> Unit = {}, onClick: (() -> Unit)? = null) {
            val row = freshRow(onClick, selected)
            row.addView(TextView(this).apply { view(); layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
            listContainer.addView(row)
        }

        // The always-present default: no persona, no prompt, standard behaviour.
        addRow(selected = active == null, view = {
            text = getString(R.string.persona_default_label)
            textSize = 16f
            setTextColor(if (active == null) getColor(R.color.onb_primary) else getColor(R.color.onb_text_primary))
            if (active == null) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, onClick = { activate(null) })

        for (persona in personas) {
            val holder = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            holder.addView(TextView(this).apply {
                text = persona.name
                textSize = 16f
                if (persona.id == active) {
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(getColor(R.color.onb_primary))
                } else {
                    setTextColor(getColor(R.color.onb_text_primary))
                }
            })
            holder.addView(TextView(this).apply {
                text = persona.prompt.lineSequence().firstOrNull().orEmpty().take(80)
                textSize = 13f
                setTextColor(getColor(R.color.onb_text_secondary))
            })

            // The name+prompt block IS the row's content: the weight-1 holder goes into the
            // row itself, with the trailing action labels beside it.
            val last = freshRow({ activate(persona.id) }, selected = persona.id == active)
            last.addView(holder)
            listContainer.addView(last)
            if (persona.source == PersonaStore.SOURCE_LOCAL) {
                last.addView(TextView(this).apply {
                    text = getString(R.string.persona_edit)
                    textSize = 15f
                    setTextColor(getColor(R.color.onb_primary))
                    val pad = (resources.displayMetrics.density * 8).toInt()
                    setPadding(pad, pad / 2, pad / 2, pad / 2)
                    isClickable = true
                    setOnClickListener { editDialog(persona) }
                })
            } else {
                last.addView(TextView(this).apply {
                    text = getString(R.string.persona_server_managed)
                    textSize = 12f
                    setTextColor(getColor(R.color.onb_text_secondary))
                })
            }
            last.addView(TextView(this).apply {
                if (persona.source == PersonaStore.SOURCE_LOCAL) {
                    text = getString(R.string.persona_delete)
                    textSize = 15f
                    setTextColor(getColor(R.color.onb_error))
                    val pad = (resources.displayMetrics.density * 10).toInt()
                    setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                    isClickable = true
                    setOnClickListener { confirmDelete(persona) }
                }
            })
        }
    }

    /** Activates a persona id, or none — the tap already says what the user wants. */
    private fun activate(id: String?) {
        val previous = store.activeId()?.let { current -> store.all().firstOrNull { it.id == current } }
        store.setActive(id)
        val chosen = id?.let { personId -> store.all().firstOrNull { it.id == personId } }
        statusView.text = if (chosen == null) {
            getString(R.string.persona_deactivated)
        } else {
            getString(R.string.persona_activated, chosen.name)
        }
        statusView.isVisible = true
        pushActivePersona(chosen, previous)
        refresh()
    }

    /**
     * Mirrors the account selection to the server. Only server-sourced personas take part:
     * a local persona exists only on this handset, so activating one leaves the account's
     * choice alone, and deactivating a local persona pushes nothing.
     */
    private fun pushActivePersona(chosen: PersonaStore.Persona?, previous: PersonaStore.Persona?) {
        if (!paired()) return
        val shouldPush = when {
            chosen == null -> previous?.source == PersonaStore.SOURCE_SERVER
            chosen.source == PersonaStore.SOURCE_SERVER -> true
            else -> false
        }
        if (!shouldPush) return
        val credentials = DeviceCredentials(this)
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    HostedServer(credentials.serverUrlOrDefault)
                        .setActivePersona(credentials.deviceToken, chosen?.name)
                }
            }.onFailure {
                android.util.Log.w(PersonaStore.TAG, "active persona did not reach the server", it)
            }
        }
    }

    /** One dialog for create and edit; the prompt is the whole point, so it gets a big box. */
    private fun editDialog(persona: PersonaStore.Persona?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (resources.displayMetrics.density * 20).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.persona_name_label)
            setText(persona?.name.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val promptInput = EditText(this).apply {
            hint = getString(R.string.persona_prompt_label)
            setText(persona?.prompt.orEmpty())
            minLines = 4
            gravity = android.view.Gravity.TOP
        }
        box.addView(nameInput)
        box.addView(promptInput)

        val editorScroll = android.widget.ScrollView(this).apply { addView(box) }
        val personaDialog = android.app.AlertDialog.Builder(this)
            .setTitle(getString(if (persona == null) R.string.persona_add else R.string.persona_edit))
            .setView(editorScroll)
            .setPositiveButton(R.string.persona_save) { clicked: DialogInterface, _ ->
                clicked.dismiss()
                val name = nameInput.text.toString().trim()
                val prompt = promptInput.text.toString().trim()
                if (name.isEmpty() || prompt.isEmpty()) {
                    status(getString(R.string.persona_save_failed, getString(R.string.persona_empty_fields)))
                    return@setPositiveButton
                }
                try {
                    if (persona == null) {
                        store.addLocal(name, prompt)
                    } else {
                        store.updateLocal(persona.copy(name = name, prompt = prompt))
                    }
                    statusView.isVisible = false
                    refresh()
                } catch (state: IllegalArgumentException) {
                    status(getString(R.string.persona_save_failed, state.message.orEmpty()))
                }
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .create()
        // A multi-line editor is a tall bottom sheet by nature: let its own scroll area shrink
        // under the keyboard instead of letting the IME sit over the fields.
        personaDialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE,
        )
        personaDialog.show()
    }

    private fun confirmDelete(persona: PersonaStore.Persona) {
        android.app.AlertDialog.Builder(this)
            .setTitle(persona.name)
            .setPositiveButton(R.string.persona_delete) { dialog: DialogInterface, _ ->
                dialog.dismiss()
                store.remove(persona)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    /** The manual leg of the sync: full bootstrap, same as pairing and the first open. */
    private fun syncNow() {
        val credentials = DeviceCredentials(this)
        if (!credentials.isPaired) return
        status(getString(R.string.persona_syncing))
        lifecycleScope.launch {
            runCatching { dev.lacia.app.server.BootstrapSync.run(this@PersonaSettingsActivity) }.fold(
                onSuccess = { outcome ->
                    status(getString(R.string.persona_synced, outcome.personas))
                    refresh()
                },
                onFailure = { failure ->
                    status(getString(R.string.persona_sync_failed, failure.message.orEmpty()))
                },
            )
        }
    }

    private fun status(message: String) {
        statusView.text = message
        statusView.isVisible = true
    }
}
