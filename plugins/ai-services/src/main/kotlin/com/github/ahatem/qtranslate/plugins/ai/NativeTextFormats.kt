package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.plugin.HttpClient
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.sendJson
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.serialization.json.*

/** Non-streaming text requests using each provider's native REST format. */
internal object NativeTextFormats {
    suspend fun complete(
        settings: AISettings,
        http: HttpClient,
        customHeaders: Map<String, String>,
        system: String,
        user: String
    ): Result<String, ServiceError> {
        val base = settings.baseUrl.trim().trimEnd('/')
        val headers = mutableMapOf("Content-Type" to "application/json")
        val endpoint: String
        val body: JsonObject
        when (settings.apiFormat) {
            AISettings.RESPONSES_FORMAT -> {
                endpoint = "$base/responses"
                if (settings.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${settings.apiKey.trim()}"
                body = buildJsonObject {
                    put("model", settings.model)
                    put("instructions", system)
                    put("input", user)
                    put("max_output_tokens", settings.maxTokens)
                    put("store", false)
                }
            }
            AISettings.ANTHROPIC_FORMAT -> {
                endpoint = "$base/messages"
                headers["anthropic-version"] = "2023-06-01"
                if (settings.apiKey.isNotBlank()) headers["x-api-key"] = settings.apiKey.trim()
                body = buildJsonObject {
                    put("model", settings.model)
                    put("system", system)
                    put("max_tokens", settings.maxTokens)
                    putJsonArray("messages") {
                        addJsonObject { put("role", "user"); put("content", user) }
                    }
                }
            }
            AISettings.GEMINI_FORMAT -> {
                val model = settings.model.trim().removePrefix("models/")
                if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]*").matches(model))
                    return Err(ServiceError.ConfigurationError("Enter the Gemini model ID, e.g. models/gemini-2.5-flash."))
                endpoint = "$base/models/$model:generateContent"
                if (settings.apiKey.isNotBlank()) headers["x-goog-api-key"] = settings.apiKey.trim()
                body = buildJsonObject {
                    putJsonObject("systemInstruction") {
                        putJsonArray("parts") { addJsonObject { put("text", system) } }
                    }
                    putJsonArray("contents") {
                        addJsonObject {
                            put("role", "user")
                            putJsonArray("parts") { addJsonObject { put("text", user) } }
                        }
                    }
                    putJsonObject("generationConfig") {
                        put("maxOutputTokens", settings.maxTokens)
                        put("temperature", settings.temperature)
                    }
                }
            }
            else -> return Err(ServiceError.ConfigurationError("Choose a supported AI API format."))
        }
        headers.putAll(customHeaders)
        val raw = http.sendJson(endpoint, headers, body).getOrElse { return Err(it) }
        return parse(settings.apiFormat, raw)
    }

    internal fun parse(format: String, raw: String): Result<String, ServiceError> {
        val root = runCatching { PluginJson.parseToJsonElement(raw).jsonObject }.getOrElse {
            return Err(ServiceError.InvalidResponseError("$format returned invalid JSON."))
        }
        val apiError = root["error"] as? JsonObject
        if (apiError != null) {
            val type = apiError.string("type") ?: apiError.string("status") ?: apiError.string("code") ?: "unknown"
            return Err(ServiceError.InvalidResponseError("$format reported an API error ($type)."))
        }
        val text = when (format) {
            AISettings.RESPONSES_FORMAT -> {
                if (root.string("status")?.let { it != "completed" } == true)
                    return Err(ServiceError.InvalidResponseError("OpenAI response did not complete."))
                root.objects("output").filter { it.string("type") == "message" }
                    .flatMap { it.objects("content") }.filter { it.string("type") == "output_text" }
                    .mapNotNull { it.string("text") }.joinToString("")
            }
            AISettings.ANTHROPIC_FORMAT -> {
                if (root.string("stop_reason") in setOf("max_tokens", "refusal", "pause_turn"))
                    return Err(ServiceError.InvalidResponseError("Anthropic stopped before completing the translation."))
                root.objects("content").filter { it.string("type") == "text" }
                    .mapNotNull { it.string("text") }.joinToString("")
            }
            AISettings.GEMINI_FORMAT -> {
                val candidate = root.objects("candidates").firstOrNull()
                if (candidate?.string("finishReason")?.let { it != "STOP" } == true)
                    return Err(ServiceError.InvalidResponseError("Gemini stopped before completing the translation."))
                (candidate?.get("content") as? JsonObject)?.objects("parts").orEmpty()
                    .filter { it.string("thought") != "true" }
                    .mapNotNull { it.string("text") }.joinToString("")
            }
            else -> return Err(ServiceError.ConfigurationError("Choose a supported AI API format."))
        }
        return if (text.isNotBlank()) Ok(text) else Err(ServiceError.InvalidResponseError("$format returned no translated text."))
    }

    private fun JsonObject.objects(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
