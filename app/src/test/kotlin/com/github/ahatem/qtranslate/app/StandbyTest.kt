package com.github.ahatem.qtranslate.app

import com.github.ahatem.qtranslate.api.plugin.ServiceRole
import com.github.ahatem.qtranslate.core.main.mvi.MainIntent
import com.github.ahatem.qtranslate.core.main.mvi.MainState
import com.github.ahatem.qtranslate.core.settings.data.Configuration
import com.github.ahatem.qtranslate.core.settings.data.ServicePreset
import com.github.ahatem.qtranslate.core.settings.data.SettingsRepository
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandbyTest {
    @Test
    fun `focus requests cannot wake or queue a show while paused`() {
        val focus = DesktopFocus()
        var shows = 0
        focus.request()
        focus.attach { shows++ }
        assertEquals(1, shows)
        focus.detach()
        focus.request()
        focus.attach { shows++ }
        assertEquals(1, shows)
        focus.request()
        assertEquals(2, shows)
    }

    @Test
    fun `pause cancels active request and resume keeps results without replay`(@TempDir profile: File) = runBlocking {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                if (calls.incrementAndGet() == 1) {
                    started.complete(Unit)
                    release.await(15, TimeUnit.SECONDS)
                }
                val data = """{"choices":[{"message":{"role":"assistant","content":"{\"translation\":\"你好\",\"detected_language\":\"en\"}"}}]}""".toByteArray()
                runCatching {
                    it.responseHeaders.set("Content-Type", "application/json")
                    it.sendResponseHeaders(200, data.size.toLong())
                    it.responseBody.write(data)
                }
            }
        }
        server.start()
        try {
            val plugins = File(profile, "plugins").apply { mkdirs() }
            File(System.getProperty("catalog.test.plugin")).copyTo(File(plugins, "ai.jar"))
            val log = ConsoleLoggerFactory(ConsoleLoggerFactory.LogLevel.ERROR)
            val repo = SettingsRepository(profile, Json { ignoreUnknownKeys = true }, log.getLogger("standby"))
            val stores = ProfileStores(profile, log)
            val id = "ai-plugin:default:ai-translator"
            val config = Configuration.DEFAULT.copy(
                autoCheckForUpdates = false, isSpellCheckingEnabled = false, isInstantTranslationEnabled = true,
                clearHistoryOnExit = true, isHistoryEnabled = true,
                servicePresets = listOf(ServicePreset("test", "Test", mapOf(ServiceRole.TRANSLATOR to id))),
                activeServicePresetId = "test"
            )
            assertTrue(repo.updateConfiguration(config).isOk)
            var snapshot: MainState? = null
            repeat(3) { cycle ->
                val deps = buildDependencies(profile, log, repo, config, stores = stores, restoredEditor = snapshot)
                val discovery = deps.appScope.async { deps.pluginManager.loadAndProcessPlugins() }
                val store = deps.mainStore
                try {
                    discovery.await()
                    if (cycle == 0) {
                        assertTrue(deps.pluginManager.applySettingsFromMap("ai-plugin", mapOf(
                            "baseUrl" to "http://127.0.0.1:${server.address.port}/v1",
                            "model" to "standby-test", "apiFormat" to "OpenAI Chat Completions"
                        )).isOk)
                    }
                    withTimeout(5000) { store.state.first { id in it.availableTranslatorIds } }
                    when (cycle) {
                        0 -> {
                            store.dispatch(MainIntent.ShowQuickTranslate("Cancel this request."))
                            withTimeout(5000) { started.await() }
                        }
                        1 -> {
                            release.countDown()
                            delay(500)
                            assertEquals(1, calls.get())
                            assertEquals("Cancel this request.", store.state.value.inputText)
                            assertFalse(store.state.value.isQuickTranslateDialogVisible)
                            assertTrue(store.state.value.translatedText.isEmpty())
                            store.dispatch(MainIntent.ShowQuickTranslate("Hello again."))
                            withTimeout(5000) { store.state.first { it.translatedText == "你好" && !it.isLoading } }
                            withTimeout(5000) { while (stores.history.loadHistory().isEmpty()) delay(20) }
                        }
                        else -> {
                            delay(500)
                            assertEquals(2, calls.get())
                            assertEquals("你好", store.state.value.translatedText)
                            assertTrue(store.state.value.history.isNotEmpty())
                            assertFalse(store.state.value.isQuickTranslateDialogVisible)
                        }
                    }
                    snapshot = store.editorSnapshot()
                } finally {
                    withTimeout(5000) { deps.stopForStandby(discovery) }
                }
                assertTrue(deps.appScope.coroutineContext.job.isCompleted)
                assertTrue(deps.pluginManager.activeServices.value.isEmpty())
                store.dispatch(MainIntent.ShowQuickTranslate("Stale event"))
                assertEquals(snapshot.inputText, store.state.value.inputText)
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
