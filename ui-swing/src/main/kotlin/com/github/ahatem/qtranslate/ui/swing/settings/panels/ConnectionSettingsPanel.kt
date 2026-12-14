package com.github.ahatem.qtranslate.ui.swing.settings.panels

import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.settings.ConnectionAddress
import com.github.ahatem.qtranslate.api.settings.ConnectionModel
import com.github.ahatem.qtranslate.api.settings.ConnectionSettingsEditor
import com.github.michaelbull.result.fold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/** Unsaved edits and network results live only as long as this dialog. All widget access is on the EDT. */
internal class ConnectionSettingsPanel(
    private val editor: ConnectionSettingsEditor,
    initial: Map<String, String>,
    private val scope: CoroutineScope,
    private val label: (String) -> String,
    private val changed: () -> Unit
) : JPanel(GridBagLayout()) {
    private val fields = editor.connectionFields
    private val custom = label("connection_editor.custom")
    private val presets = editor.connectionPresets
    private val platform = JComboBox((presets.map { it.name } + custom).toTypedArray()).apply { name = "connection.platform" }
    private val address = JTextField(initial[fields.baseUrl].orEmpty()).apply { name = fields.baseUrl }
    private val key = JPasswordField(initial[fields.apiKey].orEmpty()).apply { name = fields.apiKey }
    private val model = JComboBox<String>().apply { name = fields.model; isEditable = true; prototypeDisplayValue = "X".repeat(24) }
    private val method = JComboBox<String>().apply { name = fields.protocol }
    private val headers = JTextArea(initial[fields.headers].orEmpty(), 2, 24)
    private val status = JLabel(" ").apply { putClientProperty("html.disable", true) }
    private val refresh = JButton(label("connection_editor.refresh")).apply { name = "connection.refresh" }
    private var models = emptyList<ConnectionModel>()
    private var updating = false
    private var lookup: Job? = null
    private var revision = 0
    private val initialPreset = presets.find { it.baseUrl.trimEnd('/') == address.text.trimEnd('/') }

    init {
        isOpaque = false
        platform.selectedItem = initialPreset?.name ?: custom
        address.isEditable = initialPreset == null
        address.toolTipText = label("connection_editor.address_hint")
        setMethods(initialPreset?.protocols ?: editor.connectionProtocols, initial[fields.protocol])
        model.editor.item = initial[fields.model].orEmpty()
        var row = 0
        fun addRow(title: String, component: JComponent) {
            add(JLabel(label(title)).apply { labelFor = component }, GridBagConstraints().apply {
                gridx = 0; gridy = row; anchor = GridBagConstraints.LINE_START; insets = Insets(4, 0, 4, 8)
            })
            add(component, GridBagConstraints().apply {
                gridx = 1; gridy = row++; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 0, 4, 0)
            })
        }
        addRow("connection_editor.platform", platform)
        addRow("connection_editor.address", address)
        addRow("connection_editor.key", key)
        addRow("connection_editor.method", method)
        addRow("connection_editor.model", JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(model, BorderLayout.CENTER); add(refresh, BorderLayout.LINE_END)
        })
        if (fields.headers != null) addRow("connection_editor.headers", JScrollPane(headers))
        add(status, GridBagConstraints().apply { gridx = 1; gridy = row; anchor = GridBagConstraints.LINE_START })

        platform.addActionListener {
            if (!updating) {
                val preset = presets.find { it.name == platform.selectedItem }
                updating = true
                // Credentials may no longer belong to the new URL, even on another tenant at the same host.
                key.text = ""; headers.text = ""
                address.isEditable = preset == null
                address.text = preset?.baseUrl.orEmpty()
                setMethods(preset?.protocols ?: editor.connectionProtocols, null)
                model.editor.item = preset?.defaultModel.orEmpty()
                updating = false
                scheduleLookup()
            }
        }
        address.onEdit {
            if (!updating) {
                updating = true
                key.text = ""; headers.text = ""
                val matching = presets.find { it.baseUrl.trimEnd('/') == address.text.trim().trimEnd('/') }
                platform.selectedItem = matching?.name ?: custom
                setMethods(matching?.protocols ?: editor.connectionProtocols, null)
                model.editor.item = matching?.defaultModel.orEmpty()
                updating = false
                scheduleLookup()
            }
        }
        key.onEdit { if (!updating) scheduleLookup() }
        headers.onEdit { if (!updating) scheduleLookup() }
        method.addActionListener { if (!updating) scheduleLookup() }
        (model.editor.editorComponent as JTextComponent).onEdit { if (!updating) changed() }
        model.addActionListener { e ->
            if (!updating && e.actionCommand == "comboBoxChanged") {
                val suggestion = models.find { it.id == model.selectedItem }?.suggestedProtocol
                if (suggestion != null && (0 until method.itemCount).any { method.getItemAt(it) == suggestion }) {
                    updating = true
                    method.selectedItem = suggestion
                    updating = false
                    changed()
                }
            }
        }
        refresh.addActionListener { scheduleLookup(immediate = true) }
    }

    private fun setMethods(protocols: List<String>, preferred: String?) {
        method.model = DefaultComboBoxModel(protocols.toTypedArray())
        if (preferred in protocols) method.selectedItem = preferred
    }

    fun values(): Map<String, String> = buildMap {
        put(fields.baseUrl, address.text.trim())
        put(fields.apiKey, String(key.password))
        put(fields.model, model.editor.item?.toString().orEmpty().trim())
        put(fields.protocol, method.selectedItem?.toString().orEmpty())
        fields.headers?.let { put(it, headers.text) }
    }

    fun valid(): Boolean = ConnectionAddress.accepts(address.text, credentialForAddress()) && !model.editor.item?.toString().isNullOrBlank() && method.selectedItem != null

    fun start() = scheduleLookup()

    private fun scheduleLookup(immediate: Boolean = false) {
        val generation = ++revision
        lookup?.cancel()
        val url = address.text.trim()
        val token = String(key.password)
        val protocol = method.selectedItem?.toString().orEmpty()
        replaceModels(emptyList())
        val usable = ConnectionAddress.accepts(url, credentialForAddress()) && protocol.isNotEmpty()
        refresh.isEnabled = usable
        status.text = " "
        changed()
        if (!usable || (!immediate && token.isBlank() && !ConnectionAddress.isLocal(url))) return

        lookup = scope.launch(Dispatchers.Swing) {
            if (!immediate) delay(900)
            if (generation != revision) return@launch
            status.text = label("connection_editor.loading")
            try {
                val result = withContext(Dispatchers.IO) { editor.listConnectionModels(url, token, protocol) }
                if (generation != revision) return@launch
                result.fold(
                    success = { items ->
                        replaceModels(items.filter { it.id.isNotBlank() }.distinctBy { it.id })
                        status.text = if (models.isEmpty()) label("connection_editor.empty")
                            else label("connection_editor.count").format(models.size)
                    },
                    failure = { error ->
                        status.text = if (error is ServiceError.ConfigurationError) {
                            error.message.replace(token.ifBlank { "\u0000" }, "[redacted]").take(220)
                        } else label("connection_editor.failed")
                    }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == revision) status.text = label("connection_editor.failed")
            }
        }
    }

    private fun replaceModels(items: List<ConnectionModel>) {
        val text = model.editor.item?.toString().orEmpty()
        updating = true
        models = items
        model.model = DefaultComboBoxModel(items.map { it.id }.toTypedArray())
        model.selectedItem = text
        updating = false
    }

    private fun credentialForAddress(): String {
        val token = String(key.password)
        return if (token.isBlank() && headers.text.trim() !in setOf("", "{}")) "custom headers" else token
    }
}

private fun JTextComponent.onEdit(changed: () -> Unit) {
    document.addDocumentListener(object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = changed()
        override fun removeUpdate(e: DocumentEvent) = changed()
        override fun changedUpdate(e: DocumentEvent) = changed()
    })
}
