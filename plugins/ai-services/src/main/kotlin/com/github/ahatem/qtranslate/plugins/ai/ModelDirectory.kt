package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.plugin.HttpClient
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.settings.ConnectionAddress
import com.github.ahatem.qtranslate.api.settings.ConnectionModel
import com.github.ahatem.qtranslate.api.settings.ConnectionPreset
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.serialization.json.*
import java.net.URI

/** Looks up model IDs without issuing inference requests. All pages stay on the user's endpoint. */
internal object ModelDirectory {
    private const val CHAT = AISettings.CHAT_FORMAT
    private const val LEGACY = AISettings.LEGACY_CHAT_FORMAT
    private const val RESPONSES = AISettings.RESPONSES_FORMAT
    private const val ANTHROPIC = AISettings.ANTHROPIC_FORMAT
    private const val GEMINI = AISettings.GEMINI_FORMAT

    val protocols = listOf(CHAT, LEGACY, RESPONSES, ANTHROPIC, GEMINI)
    private val tokenHubProtocols = listOf(LEGACY, CHAT, RESPONSES, ANTHROPIC)
    val presets = listOf(
        ConnectionPreset("OpenAI（含 Codex API 模型）", "https://api.openai.com/v1", listOf(RESPONSES, CHAT)),
        ConnectionPreset("腾讯云 TokenHub（广州）", "https://tokenhub.tencentmaas.com/v1", tokenHubProtocols, "hy-mt2-pro"),
        ConnectionPreset("腾讯云 TokenHub（新加坡）", "https://tokenhub-intl.tencentmaas.com/v1", tokenHubProtocols),
        ConnectionPreset("阿里云百炼（北京，按量）", "https://dashscope.aliyuncs.com/compatible-mode/v1", listOf(LEGACY, CHAT)),
        ConnectionPreset("DeepSeek", "https://api.deepseek.com", listOf(LEGACY, CHAT), "deepseek-flash"),
        ConnectionPreset("OpenRouter", "https://openrouter.ai/api/v1", listOf(CHAT, LEGACY, RESPONSES), "openrouter/free"),
        ConnectionPreset("Anthropic Claude", "https://api.anthropic.com/v1", listOf(ANTHROPIC)),
        ConnectionPreset("Google Gemini", "https://generativelanguage.googleapis.com/v1beta", listOf(GEMINI)),
        ConnectionPreset("Ollama（本机）", "http://localhost:11434/v1", listOf(LEGACY, CHAT))
    )

    fun isTokenHub(host: String?) = host in setOf("tokenhub.tencentmaas.com", "tokenhub-intl.tencentmaas.com")

    private enum class Directory { OPENAI, ANTHROPIC, GEMINI, BAILIAN }

    suspend fun fetch(http: HttpClient, address: String, key: String, protocol: String): Result<List<ConnectionModel>, ServiceError> {
        val base = address.trim().trimEnd('/')
        connectionError(base, key)?.let { return Err(it) }
        val host = URI(base).host.lowercase()
        val dir = when {
            (host.endsWith(".maas.aliyuncs.com") || host in setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com")) && base.endsWith("/compatible-mode/v1") -> Directory.BAILIAN
            isTokenHub(host) -> Directory.OPENAI
            protocol == GEMINI -> Directory.GEMINI
            protocol == ANTHROPIC -> Directory.ANTHROPIC
            else -> Directory.OPENAI
        }
        val endpoint = when {
            dir == Directory.BAILIAN -> base.removeSuffix("/compatible-mode/v1") + "/api/v1/models"
            host == "openrouter.ai" && key.isNotBlank() -> "$base/models/user"
            else -> "$base/models"
        }
        val headers = buildMap {
            if (dir == Directory.ANTHROPIC) put("anthropic-version", "2023-06-01")
            if (key.isNotBlank()) when (dir) {
                Directory.ANTHROPIC -> put("x-api-key", key.trim())
                Directory.GEMINI -> put("x-goog-api-key", key.trim())
                else -> put("Authorization", "Bearer ${key.trim()}")
            }
        }
        val result = linkedMapOf<String, ConnectionModel>()
        val used = mutableSetOf<String>()
        var cursor: String? = null
        for (page in 1..100) {
            val params = buildMap<String, Any?> {
                when (dir) {
                    Directory.ANTHROPIC -> { put("limit", 100); cursor?.let { put("after_id", it) } }
                    Directory.GEMINI -> { put("pageSize", 100); cursor?.let { put("pageToken", it) } }
                    Directory.BAILIAN -> { put("page_no", page); put("page_size", 20) }
                    Directory.OPENAI -> if (host == "openrouter.ai") put("output_modalities", "text")
                }
            }
            val raw = http.get(endpoint, headers, params).getOrElse { return Err(it) }
            val root = runCatching { PluginJson.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: return invalid()
            val container = if (dir == Directory.BAILIAN) root["output"] as? JsonObject ?: return invalid() else root
            val items = container[if (dir == Directory.GEMINI || dir == Directory.BAILIAN) "models" else "data"] as? JsonArray
                ?: return invalid()
            for (entry in items.filterIsInstance<JsonObject>()) {
                if (isTokenHub(host) && entry.text("status")?.let { it != "online" } == true) continue
                val id = when (dir) {
                    Directory.GEMINI -> {
                        if ("generateContent" !in entry.strings("supportedGenerationMethods")) continue
                        entry.text("name")?.removePrefix("models/")
                    }
                    Directory.BAILIAN -> {
                        val meta = entry["inference_metadata"] as? JsonObject
                        if (meta != null && !meta.allowsText("response_modality")) continue
                        entry.text("model")
                    }
                    else -> {
                        val arch = entry["architecture"] as? JsonObject
                        if (arch != null && (!arch.allowsText("output_modalities") || !arch.allowsText("input_modalities"))) continue
                        entry.text("id")
                    }
                }?.takeIf { it.isNotBlank() } ?: continue
                val advertised = entry.strings("endpoints") + entry.strings("supported_endpoints")
                val endpoints = advertised.mapNotNull(::formatOf)
                if (advertised.isNotEmpty() && endpoints.isEmpty()) continue
                val suggested = when {
                    isTokenHub(host) && id == "hy-mt2-pro" -> LEGACY
                    protocol in endpoints -> protocol
                    endpoints.isNotEmpty() -> endpoints.first()
                    host == "api.openai.com" && id.contains("codex", true) -> RESPONSES
                    dir == Directory.BAILIAN -> LEGACY
                    else -> null
                }
                result[id] = ConnectionModel(id, suggested)
            }
            cursor = when (dir) {
                Directory.ANTHROPIC -> if (root.text("has_more") == "true") root.text("last_id") ?: return invalid() else null
                Directory.GEMINI -> root.text("nextPageToken")
                Directory.BAILIAN -> if (page * 20 < (container.text("total")?.toIntOrNull() ?: return invalid())) page.toString() else null
                Directory.OPENAI -> null
            }?.takeIf { it.isNotBlank() }
            if (cursor == null) return Ok(result.values.toList())
            if (!used.add(cursor)) return invalid()
        }
        return Err(ServiceError.InvalidResponseError("模型目录超出分页上限，未返回不完整列表。"))
    }

    fun connectionError(base: String, key: String): ServiceError.ConfigurationError? {
        val uri = runCatching { URI(base.trim()) }.getOrNull()
        val host = uri?.host?.lowercase()
        val path = uri?.path.orEmpty().trimEnd('/')
        val message = when {
            !ConnectionAddress.accepts(base, key) ->
                "地址无效，请使用 HTTPS 或本机地址；无密钥的私有网络可使用 HTTP。"
            tokenPlanHost(host) -> TOKEN_PLAN_MESSAGE
            listOf("/chat/completions", "/responses", "/messages", "/models", ":generateContent").any(path::endsWith) ->
                "请填写基础地址（含 API 版本），移除 /models、/chat/completions 等操作路径。"
            else -> return null
        }
        return ServiceError.ConfigurationError(message)
    }

    const val TOKEN_PLAN_MESSAGE = "阿里云 Token Plan/Coding Plan 限编程或智能体工具使用。划词翻译请选百炼按量端点和对应的 API Key。"

    fun tokenPlanHost(host: String?) = host == "coding.dashscope.aliyuncs.com" ||
        (host?.startsWith("token-plan.") == true && host.endsWith(".maas.aliyuncs.com"))

    private fun formatOf(endpoint: String): String? = when (endpoint.lowercase().removePrefix("/api/v1/").removePrefix("/v1/").removePrefix("/")) {
        "chat/completions", "openai", "chat_completions" -> CHAT
        "responses", "openai-response", "openai-responses" -> RESPONSES
        "anthropic", "messages" -> ANTHROPIC
        "gemini", "generatecontent" -> GEMINI
        else -> null
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.strings(key: String) =
        (get(key) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    private fun JsonObject.allowsText(key: String) = key !in this || strings(key).any { it.equals("text", true) }
    private fun invalid(): Result<List<ConnectionModel>, ServiceError> =
        Err(ServiceError.InvalidResponseError("服务返回的模型目录格式异常；也可以手动填写模型 ID。"))
}
