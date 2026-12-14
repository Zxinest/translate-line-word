package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.settings.ConnectionModel
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.api.translator.Translator
import com.github.ahatem.qtranslate.plugins.common.FakePluginContext
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.TextHttpClient
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ModelDirectoryTest {
    private class Catalog(vararg val pages: String) : TextHttpClient() {
        val urls = mutableListOf<String>()
        val queries = mutableListOf<Map<String, Any?>>()
        var headers = emptyMap<String,String>()
        override suspend fun get(url: String, headers: Map<String, String>, queryParams: Map<String, Any?>): Result<String, ServiceError> {
            urls += url
            queries += queryParams
            this.headers = headers
            return pages.getOrNull(urls.lastIndex)?.let { Ok(it) } ?: Err(ServiceError.AuthenticationError("401"))
        }
        override suspend fun post(url: String, headers: Map<String,String>, body: String?, queryParams: Map<String,Any?>): Result<String,ServiceError> =
            error("Model lookup must never infer")
    }
    private suspend fun Catalog.list(base: String, protocol: String = AISettings.CHAT_FORMAT): List<ConnectionModel> {
        val plugin = AIPlugin()
        plugin.initialize(FakePluginContext(httpClient = this))
        return plugin.getSettings().listConnectionModels(base, "fixture", protocol).getOrElse { fail(it.message) }
    }

    @Test fun advertisedMetadataAndCodex() = runBlocking {
        val http = Catalog("""{"data":[{"id":"example-codex"},{"id":"chat","supported_endpoints":["/v1/chat/completions"]}]}""")
        assertEquals(listOf(ConnectionModel("example-codex", AISettings.RESPONSES_FORMAT), ConnectionModel("chat", AISettings.CHAT_FORMAT)),
            http.list("https://api.openai.com/v1"))
        assertEquals("Bearer fixture", http.headers["Authorization"])
        assertEquals("https://api.openai.com/v1/models", http.urls.single())
    }
    @Test fun tokenHubListsOnlineAndUsesBearerWithEveryProtocol() = runBlocking {
        val http = Catalog("""{"data":[{"id":"hy-mt2-pro","status":"online"},{"id":"retired","status":"offline"}]}""")
        assertEquals(listOf(ConnectionModel("hy-mt2-pro", AISettings.LEGACY_CHAT_FORMAT)),
            http.list("https://tokenhub.tencentmaas.com/v1", AISettings.ANTHROPIC_FORMAT))
        assertEquals("Bearer fixture", http.headers["Authorization"])
        assertFalse("x-api-key" in http.headers)
    }
    @Test fun anthropicAndGeminiPagination() = runBlocking {
        val ant = Catalog("""{"data":[{"id":"a"}],"has_more":true,"last_id":"a"}""", """{"data":[{"id":"b"}],"has_more":false}""")
        assertEquals(listOf("a","b"), ant.list("https://api.anthropic.com/v1", AISettings.ANTHROPIC_FORMAT).map { it.id })
        assertEquals("a", ant.queries[1]["after_id"])
        assertEquals("fixture", ant.headers["x-api-key"])
        val gem = Catalog("""{"models":[{"name":"models/embed","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"n"}""",
            """{"models":[{"name":"models/flash","supportedGenerationMethods":["generateContent"]}]}""")
        assertEquals(listOf("flash"), gem.list("https://generativelanguage.googleapis.com/v1beta", AISettings.GEMINI_FORMAT).map { it.id })
        assertEquals("n", gem.queries[1]["pageToken"])
        assertEquals("fixture", gem.headers["x-goog-api-key"])
    }
    @Test fun openRouterPreferencesAndBailianMetadata() = runBlocking {
        val router = Catalog("""{"data":[{"id":"image","architecture":{"output_modalities":["image"]}},{"id":"text","architecture":{"output_modalities":["text"]},"endpoints":["/api/v1/responses"]}]}""")
        assertEquals(ConnectionModel("text", AISettings.RESPONSES_FORMAT), router.list("https://openrouter.ai/api/v1").single())
        assertEquals("https://openrouter.ai/api/v1/models/user", router.urls.single())
        val ali = Catalog("""{"output":{"total":21,"models":[{"model":"speech","inference_metadata":{"response_modality":["Audio"]}}]}}""",
            """{"output":{"total":21,"models":[{"model":"qwen","inference_metadata":{"response_modality":["Text"]}}]}}""")
        assertEquals("qwen", ali.list("https://ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1").single().id)
        assertEquals("https://ws.cn-beijing.maas.aliyuncs.com/api/v1/models", ali.urls.first())
        assertEquals(listOf(1,2), ali.queries.map { it["page_no"] })
    }
    @Test fun authErrorsAndUnsupportedPlansNeverProduceInventedModels() = runBlocking {
        val http = Catalog()
        assertTrue(ModelDirectory.fetch(http, "https://example.invalid/v1","fixture",AISettings.CHAT_FORMAT).isErr)
        val plan = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"
        assertTrue(ModelDirectory.fetch(http,plan,"fixture",AISettings.CHAT_FORMAT).isErr)
        assertTrue(AISettings(baseUrl = plan, apiKey = "fixture").missingKeyError() is ServiceError.ConfigurationError)
        assertEquals(1, http.urls.size)
    }

    @Test fun selectedTokenHubModelUsesSingleUserTranslationPrompt() = runBlocking {
        val http = object : TextHttpClient() {
            override suspend fun get(url:String, headers:Map<String,String>, queryParams:Map<String,Any?>):Result<String,ServiceError> = error("Unexpected GET")
            override suspend fun post(url:String, headers:Map<String,String>, body:String?, queryParams:Map<String,Any?>):Result<String,ServiceError> {
                assertEquals("https://tokenhub-intl.tencentmaas.com/v1/chat/completions", url)
                val msg = PluginJson.parseToJsonElement(body!!).jsonObject["messages"]!!.jsonArray.single().jsonObject
                assertEquals("user", msg["role"]!!.jsonPrimitive.content)
                assertTrue(msg["content"]!!.jsonPrimitive.content.endsWith("Hello"))
                return Ok("""{"choices":[{"message":{"role":"assistant","content":"你好"}}]}""")
            }
        }
        val plugin = AIPlugin()
        plugin.initialize(FakePluginContext(httpClient = http))
        plugin.onSettingsChanged(AISettings(baseUrl = "https://tokenhub-intl.tencentmaas.com/v1", apiKey = "fixture", model = "hy-mt2-pro"))
        plugin.onEnable()
        val service = plugin.getServices().single { it.key == "ai-translator" } as Translator
        val result = service.translate(TranslationRequest("Hello",LanguageCode.AUTO,LanguageCode.CHINESE_SIMPLIFIED))
        assertEquals("你好",result.getOrElse { fail(it.message) }.translatedText)
    }

    @Test fun legacyHyKeyAdoptedOnlyWhenGeneralConnectionIsAtItsDefaults() = runBlocking {
        val context = FakePluginContext()
        context.secrets.put("hyMtApiKey", "legacy-test-key")
        val plugin = AIPlugin()
        plugin.initialize(context)
        assertEquals("https://tokenhub.tencentmaas.com/v1", plugin.getSettings().baseUrl)
        assertEquals("hy-mt2-pro", plugin.getSettings().model)
        assertEquals("legacy-test-key", context.secrets.get("apiKey"))
        assertEquals(AISettings.LEGACY_CHAT_FORMAT, plugin.getSettings().apiFormat)

        val configured = FakePluginContext()
        configured.settings.put("baseUrl", "https://gateway.example/v1")
        configured.secrets.put("apiKey", "gateway-test-key")
        configured.secrets.put("hyMtApiKey", "legacy-test-key")
        plugin.initialize(configured)
        assertEquals("https://gateway.example/v1", plugin.getSettings().baseUrl)
        assertEquals("gateway-test-key", plugin.getSettings().apiKey)
    }
}
