package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.plugins.common.FakePluginContext
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.TextHttpClient
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class NativeTextFormatsTest {
    private class Exchange(val reply: String) : TextHttpClient() {
        lateinit var url: String
        lateinit var headers: Map<String, String>
        lateinit var body: JsonObject

        override suspend fun post(url: String, headers: Map<String, String>, body: String?, queryParams: Map<String, Any?>): Result<String, ServiceError> {
            this.url = url
            this.headers = headers
            this.body = PluginJson.parseToJsonElement(body!!).jsonObject
            return Ok(reply)
        }

        override suspend fun get(url: String, headers: Map<String, String>, queryParams: Map<String, Any?>): Result<String, ServiceError> =
            error("Unexpected GET")
    }

    private fun checkTranslation(format: String, reply: String): Exchange = runBlocking {
        val http = Exchange(reply)
        val settings = AISettings(
            apiFormat = format, model = "example", apiKey = "fixture", baseUrl = "https://example.invalid/v1/",
            customHeaders = """{"X-Test":"yes"}"""
        )
        val result = AIServiceClient(FakePluginContext(httpClient = http), http) { settings }.complete("translate", "hello")
        assertEquals("你好", result.getOrElse { fail(it.message) })
        assertEquals("yes", http.headers["X-Test"])
        http
    }

    @Test fun responses() {
        val http = checkTranslation(AISettings.RESPONSES_FORMAT,
            """{"status":"completed","output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":"你"},{"type":"output_text","text":"好"}]}]}""")
        assertEquals("https://example.invalid/v1/responses", http.url)
        assertEquals("Bearer fixture", http.headers["Authorization"])
        assertEquals("translate", http.body["instructions"]!!.jsonPrimitive.content)
        assertEquals("hello", http.body["input"]!!.jsonPrimitive.content)
        assertEquals(false, http.body["store"]!!.jsonPrimitive.boolean)
    }

    @Test fun anthropic() {
        val http = checkTranslation(AISettings.ANTHROPIC_FORMAT,
            """{"content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"你好"}],"stop_reason":"end_turn"}""")
        assertEquals("https://example.invalid/v1/messages", http.url)
        assertEquals("fixture", http.headers["x-api-key"])
        assertEquals("2023-06-01", http.headers["anthropic-version"])
        assertFalse("Authorization" in http.headers)
        assertEquals("translate", http.body["system"]!!.jsonPrimitive.content)
        assertEquals("hello", http.body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun gemini() {
        val http = checkTranslation(AISettings.GEMINI_FORMAT,
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"hidden","thought":true},{"text":"你好"}]}}]}""")
        assertEquals("https://example.invalid/v1/models/example:generateContent", http.url)
        assertEquals("fixture", http.headers["x-goog-api-key"])
        assertFalse("Authorization" in http.headers)
        val instruction = http.body["systemInstruction"]!!.jsonObject
        assertEquals("translate", instruction["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        val user = http.body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray.single().jsonObject
        assertEquals("hello", user["text"]!!.jsonPrimitive.content)
    }

    @Test fun compatibleChatWithMaxTokens() {
        val http = checkTranslation(AISettings.LEGACY_CHAT_FORMAT,
            """{"choices":[{"message":{"role":"assistant","content":"你好"}}]}""")
        assertEquals("https://example.invalid/v1/chat/completions", http.url)
        assertEquals(4096, http.body["max_tokens"]!!.jsonPrimitive.int)
        assertFalse("max_completion_tokens" in http.body)
        assertFalse("thinking" in http.body)
    }

    @Test fun incompleteBlockedAndMalformedRepliesAreErrors() {
        listOf(
            AISettings.RESPONSES_FORMAT to """{"status":"incomplete","output":[]}""",
            AISettings.ANTHROPIC_FORMAT to """{"content":[{"type":"text","text":"part"}],"stop_reason":"max_tokens"}""",
            AISettings.GEMINI_FORMAT to """{"candidates":[{"finishReason":"SAFETY"}]}""",
            AISettings.RESPONSES_FORMAT to "<html>"
        ).forEach { (format, reply) ->
            assertTrue(NativeTextFormats.parse(format, reply).isErr)
        }
    }
}
