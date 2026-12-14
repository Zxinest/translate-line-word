package com.github.ahatem.qtranslate.app

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.settings.ConnectionSettingsEditor
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.api.translator.Translator
import com.github.ahatem.qtranslate.core.settings.data.Configuration
import com.github.ahatem.qtranslate.core.settings.data.SettingsRepository
import com.github.michaelbull.result.getOrElse
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class ModelCatalogIntegrationTest {
    @Test
    fun `listed model survives host save and routes translation through the selected protocol`(@TempDir profile: File) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                calls += it.requestMethod + " " + it.requestURI.path
                val response = when (it.requestURI.path) {
                    "/v1/models" -> """{"data":[{"id":"first"},{"id":"second","supported_endpoints":["responses"]}]}"""
                    "/v1/responses" -> {
                        val body = Json.parseToJsonElement(it.requestBody.reader().readText()).jsonObject
                        if (body["model"]?.jsonPrimitive?.content != "second" || body["input"]?.jsonPrimitive?.content != "Hello") {
                            it.sendResponseHeaders(400, -1)
                            return@createContext
                        }
                        """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"你好"}]}]}"""
                    }
                    else -> { it.sendResponseHeaders(404, -1); return@createContext }
                }.toByteArray()
                it.responseHeaders.set("Content-Type", "application/json")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        try {
            val plugins = File(profile, "plugins").apply { mkdirs() }
            File(System.getProperty("catalog.test.plugin")).copyTo(File(plugins, "ai.jar"))
            val log = ConsoleLoggerFactory(ConsoleLoggerFactory.LogLevel.ERROR)
            val repo = SettingsRepository(profile, Json { ignoreUnknownKeys = true }, log.getLogger("catalog-test"))
            val config = Configuration.DEFAULT.copy(autoCheckForUpdates = false)
            assertTrue(repo.updateConfiguration(config).isOk)
            val deps = buildDependencies(profile, log, repo, config)
            try {
                val manager = deps.pluginManager
                manager.loadAndProcessPlugins()
                val editor = assertIs<ConnectionSettingsEditor>(manager.getPluginSettingsInstance("ai-plugin"))
                val base = "http://127.0.0.1:${server.address.port}/v1"
                val model = editor.listConnectionModels(base, "", "OpenAI Chat Completions").getOrElse { fail(it.message) }.last()
                val updated = mapOf("baseUrl" to base, "model" to model.id, "apiFormat" to requireNotNull(model.suggestedProtocol))
                assertTrue(manager.applySettingsFromMap("ai-plugin", updated).isOk)
                val reopened = manager.getPluginSettingsModel("ai-plugin")!!.schema.associate { it.propertyName to it.currentValue }
                updated.forEach { (field, value) -> assertEquals(value, reopened[field]) }
                val service = manager.activeServices.value.getValue("ai-plugin:default:ai-translator") as Translator
                val result = service.translate(TranslationRequest("Hello", LanguageCode.ENGLISH, LanguageCode.CHINESE_SIMPLIFIED))
                assertEquals("你好", result.getOrElse { fail(it.message) }.translatedText)
                assertEquals(listOf("GET /v1/models", "POST /v1/responses"), calls)
            } finally {
                deps.pluginManager.shutdown()
                deps.mainStore.onShutdown()
                deps.httpClient.close()
                deps.appScope.cancel()
            }
        } finally { server.stop(0) }
    }
}
