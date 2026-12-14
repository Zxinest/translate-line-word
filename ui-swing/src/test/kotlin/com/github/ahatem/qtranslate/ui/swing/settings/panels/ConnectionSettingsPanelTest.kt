package com.github.ahatem.qtranslate.ui.swing.settings.panels

import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.settings.*
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.swing.Swing
import java.awt.Component
import java.awt.Container
import javax.swing.*
import kotlin.test.*

class ConnectionSettingsPanelTest {
    private val initial = mapOf("url" to "https://old.example/v1", "key" to "fixture-A", "model" to "saved", "api" to "chat", "headers" to "{}")

    @Test
    fun `changing provider clears credentials and headers and leaves custom fields editable`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            withContext(Dispatchers.Swing) {
                val panel = ConnectionSettingsPanel(FakeEditor(), initial, scope, { it }, {})
                assertEquals(initial, panel.values())
                panel.widget<JComboBox<*>>("connection.platform").selectedItem = "Second"
                val next = panel.values()
                assertEquals("https://new.example/v1", next["url"])
                assertEquals("", next["key"])
                assertEquals("", next["headers"])
                assertEquals("default-second", next["model"])
                panel.widget<JComboBox<*>>("connection.platform").selectedItem = "connection_editor.custom"
                val url = panel.widget<JTextField>("url")
                assertTrue(url.isEditable)
                url.text = "https://self.example/v1"
                panel.widget<JPasswordField>("key").text = "fixture-B"
                panel.widget<JComboBox<*>>("model").editor.item = "private-model"
                assertEquals("private-model", panel.values()["model"])
                url.text = "https://other.example/v1"
                assertEquals("", panel.values()["key"])
            }
        } finally { scope.cancel() }
    }

    @Test
    fun `model suggestions use unsaved credentials and preserve a typed model`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val editor = FakeEditor()
        try {
            val panel = withContext(Dispatchers.Swing) {
                ConnectionSettingsPanel(editor, initial, scope, { it }, {}).also { it.start() }
            }
            withTimeout(5000) { assertEquals("fixture-A", editor.requests.receive()) }
            awaitPanel { panel.widget<JComboBox<*>>("model").itemCount == 1 }
            withContext(Dispatchers.Swing) {
                assertEquals("saved", panel.values()["model"])
                panel.widget<JComboBox<*>>("model").selectedItem = "listed"
                assertEquals("listed", panel.values()["model"])
                assertEquals("responses", panel.values()["api"])
                panel.widget<JComboBox<*>>("api").selectedItem = "chat"
                panel.widget<JPasswordField>("key").text = "fixture-new"
                panel.widget<JButton>("connection.refresh").doClick()
            }
            withTimeout(5000) { assertEquals("fixture-new", editor.requests.receive()) }
            awaitPanel { panel.widget<JComboBox<*>>("model").itemCount == 1 }
            withContext(Dispatchers.Swing) { assertEquals("chat", panel.values()["api"]) }
        } finally { scope.cancel() }
    }

    @Test
    fun `safe addresses permit a local model server and reject plaintext remote credentials`() {
        assertTrue(ConnectionAddress.accepts("http://127.0.0.1:11434/v1", "fixture"))
        assertTrue(ConnectionAddress.accepts("http://192.168.123.4:11434/v1", ""))
        assertFalse(ConnectionAddress.accepts("http://192.168.123.4:11434/v1", "fixture"))
        assertFalse(ConnectionAddress.accepts("http://127.0.0.1.example.org/v1", "fixture"))
        assertTrue(ConnectionAddress.accepts("https://test.example/v1", "fixture"))
        assertFalse(ConnectionAddress.accepts("http://test.example/v1", "fixture"))
        assertFalse(ConnectionAddress.accepts("https://key@test.example/v1", ""))
        assertFalse(ConnectionAddress.accepts("https://test.example/v1?key=value", ""))
    }

    private class FakeEditor : ConnectionSettingsEditor {
        override val connectionFields = ConnectionFields("url", "key", "model", "api", "headers")
        override val connectionProtocols = listOf("chat", "responses")
        override val connectionPresets = listOf(
            ConnectionPreset("First", "https://old.example/v1", connectionProtocols),
            ConnectionPreset("Second", "https://new.example/v1", connectionProtocols, "default-second")
        )
        val requests = Channel<String>(Channel.UNLIMITED)
        override suspend fun listConnectionModels(baseUrl: String, apiKey: String, protocol: String): Result<List<ConnectionModel>, ServiceError> {
            requests.send(apiKey)
            return Ok(listOf(ConnectionModel("listed", "responses")))
        }
    }

    private suspend fun awaitPanel(check: () -> Boolean) = withTimeout(5000) {
        while (!withContext(Dispatchers.Swing) { check() }) delay(15)
    }

    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }

    private inline fun <reified T> Container.widget(name: String): T = descendants().first { it.name == name } as T
}
