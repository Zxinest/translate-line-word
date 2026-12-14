package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.language.LanguageCode
import com.github.ahatem.qtranslate.api.plugin.HttpClient
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.translator.TranslationRequest
import com.github.ahatem.qtranslate.api.translator.TranslationResponse
import com.github.ahatem.qtranslate.plugins.common.PluginJson
import com.github.ahatem.qtranslate.plugins.common.sendJson
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

class HyMtTranslator internal constructor(
    private val httpClient: HttpClient,
    private val baseUrl: String = TOKENHUB_URL,
    private val apiKey: () -> String
) {

    suspend fun validate() = translate(
        TranslationRequest("Hello", LanguageCode.ENGLISH, LanguageCode.CHINESE_SIMPLIFIED)
    ).map { }

    suspend fun translate(request: TranslationRequest): Result<TranslationResponse, ServiceError> {
        val token = apiKey().trim()
        if (token.isEmpty()) return Err(ServiceError.ConfigurationError("请在 AI 翻译服务的连接设置中填写 TokenHub API 密钥。"))
        val targetName = languageNames[request.targetLanguage.tag] ?: return unsupported(request.targetLanguage)
        val sourceName = languageNames[request.sourceLanguage.tag]
        if (request.sourceLanguage != LanguageCode.AUTO && sourceName == null) return unsupported(request.sourceLanguage)

        // The translation model expects one user message and returns plain text, including for AUTO.
        val instruction = if (sourceName == null) "请将以下文本译为$targetName" else "请将以下${sourceName}文本译为$targetName"
        val prompt = "$instruction。仅返回译文，保留原文换行。\n\n${request.text}"
        val body = Request("hy-mt2-pro", listOf(ChatMessage("user", prompt)))
        val raw = httpClient.sendJson(
            "$baseUrl/chat/completions",
            headers = mapOf("Authorization" to "Bearer $token"),
            body = body
        ).getOrElse { return Err(it) }

        val response = try {
            PluginJson.decodeFromString<ChatCompletionResponse>(raw)
        } catch (_: SerializationException) {
            return Err(ServiceError.InvalidResponseError("TokenHub returned an invalid Chat Completions response."))
        }
        response.error?.let {
            val detail = it.message.replace(token, "[redacted]").take(400)
            return Err(ServiceError.UnknownError("TokenHub rejected the translation request: $detail"))
        }
        val choice = response.choices.firstOrNull()
        if (choice?.finishReason == "length") {
            return Err(ServiceError.InvalidInputError("The translation exceeded the model output limit. Select a shorter passage."))
        }
        val text = choice?.message?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Err(ServiceError.InvalidResponseError("TokenHub returned no translation."))
        return Ok(TranslationResponse(translatedText = text))
    }

    private fun unsupported(language: LanguageCode): Result<TranslationResponse, ServiceError> =
        Err(ServiceError.UnsupportedLanguageError(language, "HY-MT2-Pro 暂不支持此语言：${language.tag}。"))

    @Serializable
    private data class Request(val model: String, val messages: List<ChatMessage>)

    internal companion object {
        const val TOKENHUB_URL = "https://tokenhub.tencentmaas.com/v1"
        // Tencent Hy-MT2 model card. Keep QTranslate's BCP-47 tags separate from prompt labels.
        private val languageNames = mapOf(
            "zh-Hans" to "简体中文", "zh-Hant" to "繁体中文", "en" to "英语", "fr" to "法语",
            "pt" to "葡萄牙语", "es" to "西班牙语", "ja" to "日语", "tr" to "土耳其语",
            "ru" to "俄语", "ar" to "阿拉伯语", "ko" to "韩语", "th" to "泰语",
            "it" to "意大利语", "de" to "德语", "vi" to "越南语", "ms" to "马来语",
            "id" to "印尼语", "tl" to "菲律宾语", "hi" to "印地语", "pl" to "波兰语",
            "cs" to "捷克语", "nl" to "荷兰语", "km" to "高棉语", "my" to "缅甸语",
            "fa" to "波斯语", "gu" to "古吉拉特语", "ur" to "乌尔都语", "te" to "泰卢固语",
            "mr" to "马拉地语", "he" to "希伯来语", "bn" to "孟加拉语", "ta" to "泰米尔语",
            "uk" to "乌克兰语", "bo" to "藏语", "mn-Mong" to "传统蒙古语", "yue" to "粤语",
            "kk-Arab" to "阿拉伯字母哈萨克语", "ug" to "维吾尔语",
            "zh" to "中文", "fil" to "菲律宾语", "pt-BR" to "巴西葡萄牙语", "pt-PT" to "欧洲葡萄牙语"
        )
    }
}
