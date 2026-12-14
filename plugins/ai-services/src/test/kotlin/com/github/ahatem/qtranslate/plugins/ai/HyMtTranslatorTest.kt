package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.plugins.common.LiveTestHttpClient
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.TextHttpClient
import com.github.ahatem.qtranslate.plugins.common.UnreachableHttpClient
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.fold
import com.github.michaelbull.result.getOrElse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class HyMtTranslatorTest {
    private val request = TranslationRequest("Good morning!\n\"Hello\"", LanguageCode.AUTO, LanguageCode.CHINESE_SIMPLIFIED)
    private val fixture = "fixture-token"

    @Test
    fun `auto sends one user message and accepts plain translation`() = runBlocking {
        val http = TestClient("""{"choices":[{"message":{"role":"assistant","content":"早上好！\n“你好”"},"finish_reason":"stop"}]}""")
        val service = HyMtTranslator(http) { fixture }
        val translated = service.translate(request).getOrElse { fail(it.message) }
        assertEquals("早上好！\n“你好”", translated.translatedText)
        assertNull(translated.detectedLanguage)
        assertEquals("https://tokenhub.tencentmaas.com/v1/chat/completions", http.url)
        assertEquals("Bearer $fixture", http.headers["Authorization"])
        val json = PluginJson.parseToJsonElement(http.payload).jsonObject
        assertEquals(setOf("model", "messages"), json.keys)
        assertEquals("hy-mt2-pro", json.getValue("model").jsonPrimitive.content)
        val message = json.getValue("messages").jsonArray.single().jsonObject
        assertEquals("user", message.getValue("role").jsonPrimitive.content)
        assertContains(message.getValue("content").jsonPrimitive.content, "简体中文")
        assertTrue(message.getValue("content").jsonPrimitive.content.endsWith(request.text))

        service.translate(TranslationRequest("早上好", LanguageCode.CHINESE_SIMPLIFIED, LanguageCode.ENGLISH))
        val explicit = PluginJson.parseToJsonElement(http.payload).jsonObject.getValue("messages").jsonArray.single()
            .jsonObject.getValue("content").jsonPrimitive.content
        assertContains(explicit, "简体中文")
        assertContains(explicit, "英语")
    }

    @Test
    fun `rejects missing configuration or unsupported languages before HTTP`() = runBlocking {
        assertIs<ServiceError.ConfigurationError>(HyMtTranslator(UnreachableHttpClient) { "" }
            .translate(request).fold({ fail("Unexpected success") }, { it }))
        val unsupported = LanguageCode("zxx")
        val result = HyMtTranslator(UnreachableHttpClient) { fixture }.translate(
            TranslationRequest("test", LanguageCode.ENGLISH, unsupported)
        )
        assertEquals(unsupported, assertIs<ServiceError.UnsupportedLanguageError>(
            result.fold({ fail("Unexpected success") }, { it })).language)
    }

    @Test
    fun `empty malformed or truncated responses do not become translations`() = runBlocking {
        for (raw in listOf("bad", """{"choices":[]}""", """{"choices":[{"message":{"role":"assistant","content":" "}}]}""")) {
            val result = HyMtTranslator(TestClient(raw)) { fixture }.translate(request)
            assertIs<ServiceError.InvalidResponseError>(result.fold({ fail("Unexpected success") }, { it }))
        }
        val cut = """{"choices":[{"message":{"role":"assistant","content":"partial"},"finish_reason":"length"}]}"""
        assertIs<ServiceError.InvalidInputError>(HyMtTranslator(TestClient(cut)) { fixture }.translate(request)
            .fold({ fail("Unexpected success") }, { it }))
        val error = """{"error":{"message":"rejected $fixture"}}"""
        val message = HyMtTranslator(TestClient(error)) { fixture }.translate(request).fold({ fail("Unexpected success") }, { it.message })
        assertContains(message, "rejected [redacted]")
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TENCENT_TOKENHUB_API_KEY", matches = ".+")
    fun `live HY MT translates selected English into Chinese`() = runBlocking {
        val service = HyMtTranslator(LiveTestHttpClient()) { System.getenv("TENCENT_TOKENHUB_API_KEY") }
        val translated = service.translate(request).getOrElse { fail(it.message) }
        assertTrue(translated.translatedText.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
    }

    private class TestClient(private val response: String) : TextHttpClient() {
        var url = ""
        var headers = emptyMap<String, String>()
        var payload = ""

        override suspend fun post(url: String, headers: Map<String, String>, body: String?, queryParams: Map<String, Any?>): Result<String, ServiceError> {
            this.url = url
            this.headers = headers
            payload = body.orEmpty()
            return Ok(response)
        }

        override suspend fun get(url: String, headers: Map<String, String>, queryParams: Map<String, Any?>): Result<String, ServiceError> =
            error("Unexpected GET")
    }
}
