package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.api.translator.Translator
import com.github.ahatem.qtranslate.plugins.common.FakePluginContext
import com.github.ahatem.qtranslate.plugins.common.LiveTestHttpClient
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.TextHttpClient
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.fold
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class DeepSeekTest {
    @Test
    fun `preset registers separately and keeps all original services`() = runBlocking {
        val context = FakePluginContext()
        val plugin = AIPlugin()
        plugin.initialize(context)
        plugin.onEnable()
        val services = plugin.getServices()
        assertEquals(7, services.size)
        assertEquals(7, services.map { it.key }.toSet().size)
        assertEquals("DeepSeek", services.single { it.key == "deepseek-translator" }.name)
        assertEquals("AI Translate", services.single { it.key == "ai-translator" }.name)

        plugin.onSettingsChanged(AISettings(deepseekApiKey = "test-deepseek-key", deepseekModel = "custom-model"))
        assertEquals("test-deepseek-key", context.secrets.get("deepseekApiKey"))
        assertEquals(null, context.settings.getString("deepseekApiKey"))
        val reloaded = AIPlugin()
        reloaded.initialize(context)
        assertEquals("custom-model", reloaded.getSettings().deepseekModel)
        assertEquals("test-deepseek-key", reloaded.getSettings().deepseekApiKey)
        assertEquals("openrouter/free", reloaded.getSettings().model)
    }

    @Test
    fun `Chinese to English uses official endpoint and disables thinking`() = runBlocking {
        val http = RecordingClient("Hello")
        val service = translator(http)
        assertEquals("Hello", service.translate(TranslationRequest(
            "你好", LanguageCode.CHINESE_SIMPLIFIED, LanguageCode.ENGLISH
        )).getOrElse { fail(it.message) }.translatedText)
        assertEquals("https://api.deepseek.com/chat/completions", http.url)
        assertEquals("Bearer test-deepseek-key", http.headers["Authorization"])
        val json = PluginJson.parseToJsonElement(http.body).jsonObject
        assertEquals("deepseek-flash", json.getValue("model").jsonPrimitive.content)
        assertEquals("disabled", json.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("4096", json.getValue("max_tokens").jsonPrimitive.content)
        assertFalse("max_completion_tokens" in json)
        val system = json.getValue("messages").jsonArray[0].jsonObject.getValue("content").jsonPrimitive.content
        assertTrue(system.contains("Output ONLY the translated text"))
        assertTrue(system.contains("Chinese to English"))
    }

    @Test
    fun `English to Chinese and auto detection display only translation`() = runBlocking {
        val http = RecordingClient("你好")
        val service = translator(http)
        assertEquals("你好", service.translate(TranslationRequest(
            "Hello", LanguageCode.ENGLISH, LanguageCode.CHINESE_SIMPLIFIED
        )).getOrElse { fail(it.message) }.translatedText)
        http.content = """{"translation":"你好","detected_language":"en"}"""
        val automatic = service.translate(TranslationRequest(
            "Hello", LanguageCode.AUTO, LanguageCode.CHINESE_SIMPLIFIED
        )).getOrElse { fail(it.message) }
        assertEquals("你好", automatic.translatedText)
        assertEquals(LanguageCode.ENGLISH, automatic.detectedLanguage)
    }

    @Test
    fun `other providers retain their original request format`() = runBlocking {
        val http = RecordingClient("Bonjour")
        val context = FakePluginContext(httpClient = http)
        AIServiceClient(context, http) { AISettings(apiKey = "test-other-key") }.complete("Translate", "Hello")
        val json = PluginJson.parseToJsonElement(http.body).jsonObject
        assertTrue("max_completion_tokens" in json)
        assertFalse("max_tokens" in json)
        assertFalse("thinking" in json)
        assertFalse(AISettings(baseUrl = "https://api.deepseek.com.example.org").isDeepSeekEndpoint)
    }

    @Test
    fun `missing DeepSeek key fails before making a request`() = runBlocking {
        val context = FakePluginContext()
        val result = AIServiceClient(context, context.http) { AISettings().deepSeekPreset() }.validate()
        result.fold(
            success = { fail("A missing key must not validate") },
            failure = { assertIs<ServiceError.ConfigurationError>(it) }
        )
        Unit
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DEEPSEEK_API_KEY", matches = ".+")
    fun `live DeepSeek translation in both directions and auto detection`() = runBlocking {
        val http = LiveTestHttpClient()
        val context = FakePluginContext(httpClient = http)
        val plugin = AIPlugin()
        plugin.initialize(context)
        plugin.onSettingsChanged(AISettings(deepseekApiKey = System.getenv("DEEPSEEK_API_KEY")))
        plugin.onEnable()
        val service = plugin.getServices().single { it.key == "deepseek-translator" } as Translator
        listOf(
            TranslationRequest("你好", LanguageCode.CHINESE_SIMPLIFIED, LanguageCode.ENGLISH),
            TranslationRequest("Hello", LanguageCode.ENGLISH, LanguageCode.CHINESE_SIMPLIFIED),
            TranslationRequest("Hello", LanguageCode.AUTO, LanguageCode.CHINESE_SIMPLIFIED)
        ).forEach { request ->
            val response = service.translate(request).getOrElse { fail(it.message) }
            assertTrue(response.translatedText.isNotBlank())
            if (request.sourceLanguage == LanguageCode.AUTO) assertEquals(LanguageCode.ENGLISH, response.detectedLanguage)
        }
    }

    private fun translator(http: RecordingClient): AITranslatorService {
        val context = FakePluginContext(httpClient = http)
        return AITranslatorService(AIServiceClient(context, http) {
            AISettings(deepseekApiKey = "test-deepseek-key").deepSeekPreset()
        })
    }

    private class RecordingClient(var content: String) : TextHttpClient() {
        var url = ""
        var headers = emptyMap<String, String>()
        var body = ""
        override suspend fun get(url: String, headers: Map<String, String>, queryParams: Map<String, Any?>): Result<String, ServiceError> =
            error("Unexpected GET")

        override suspend fun post(url: String, headers: Map<String, String>, body: String?, queryParams: Map<String, Any?>): Result<String, ServiceError> {
            this.url = url
            this.headers = headers
            this.body = body.orEmpty()
            val message = buildJsonObject { put("role", "assistant"); put("content", content) }
            return Ok("""{"choices":[{"message":$message}]}""")
        }
    }
}
