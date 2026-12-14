package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.plugin.PluginSettings
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.ahatem.qtranslate.api.plugin.HttpClient
import com.github.ahatem.qtranslate.api.settings.ConnectionAddress
import com.github.ahatem.qtranslate.api.settings.ConnectionFields
import com.github.ahatem.qtranslate.api.settings.ConnectionModel
import com.github.ahatem.qtranslate.api.settings.ConnectionSettingsEditor
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.ahatem.qtranslate.api.settings.Setting
import com.github.ahatem.qtranslate.api.settings.SettingGroup
import com.github.ahatem.qtranslate.api.settings.SettingGroups
import com.github.ahatem.qtranslate.api.settings.SettingType

/** Text service settings shared by translation and the other AI text tools. */
@SettingGroups(
    SettingGroup(key = "endpoint", title = "服务连接",         order = 10),
    SettingGroup(key = "model",    title = "模型",            order = 20),
    SettingGroup(key = "deepseek", title = "DeepSeek 独立翻译服务", order = 25),
    SettingGroup(key = "advanced", title = "高级设置",         order = 30,
                 collapsible = true, defaultCollapsed = true)
)
data class AISettings(

    @field:Setting(
        label       = "接口地址",
        description = "填写含版本前缀的服务地址，例如 https://api.openai.com/v1 。",
        type         = SettingType.TEXT,
        defaultValue = "https://openrouter.ai/api/v1",
        group        = "endpoint",
        order        = 10
    )
    var baseUrl: String = "https://openrouter.ai/api/v1",

    @field:Setting(
        label       = "API 密钥",
        description = "填写所选服务的 API 密钥；本机 Ollama 等服务可留空。",
        type        = SettingType.PASSWORD,
        // Not marked required, though a hosted endpoint does need one. The dialog refuses to save
        // while a required field is blank, and that made a local endpoint impossible to configure
        // at all — the field said "leave blank for Ollama" and then would not let you. Whether a
        // key is needed depends on the endpoint, which an annotation cannot express, so the check
        // moved to where the endpoint is known: see [missingKeyError].
        isRequired  = false,
        group       = "endpoint",
        order       = 20
    )
    var apiKey: String = "",

    @field:Setting(
        label       = "模型 ID",
        description = "从目录选择模型或填写服务商提供的模型 ID。",
        type         = SettingType.TEXT,
        defaultValue = "openrouter/free",
        isRequired   = true,
        group        = "model",
        order        = 10
    )
    var model: String = "openrouter/free",

    @field:Setting(
        label       = "温度",
        description = "控制输出随机性。部分模型或协议使用服务端默认值。",
        type         = SettingType.SLIDER,
        defaultValue = "0.3",
        minValue     = 0.0,
        maxValue     = 2.0,
        step         = 0.05,
        group        = "advanced",
        order        = 10
    )
    var temperature: Double = 0.3,

    @field:Setting(
        label       = "最大输出 Token 数",
        description = "控制单次请求的最大输出 Token 数。",
        type         = SettingType.NUMBER,
        defaultValue = "4096",
        minValue     = 1.0,
        maxValue     = 131072.0,
        step         = 256.0,
        group        = "advanced",
        order        = 20
    )
    var maxTokens: Int = 4096,

    @field:Setting(
        label       = "自定义请求头（JSON）",
        description = "可选 JSON 对象，例如网关需要的附加请求头。",
        type         = SettingType.TEXTAREA,
        defaultValue = DEFAULT_HEADERS,
        rows         = 4,
        group        = "advanced",
        order        = 30
    )
    var customHeaders: String = DEFAULT_HEADERS,

    @field:Setting(
        label = "DeepSeek API 密钥",
        description = "独立 DeepSeek 服务使用的密钥。",
        type = SettingType.PASSWORD,
        group = "deepseek",
        order = 10
    )
    var deepseekApiKey: String = "",

    @field:Setting(
        label = "DeepSeek 模型",
        description = "默认使用 deepseek-flash。",
        defaultValue = "deepseek-flash",
        group = "deepseek",
        order = 20
    )
    var deepseekModel: String = "deepseek-flash",

    @field:Setting(
        label = "调用协议",
        description = "文本请求使用的协议，可以按服务商要求覆盖。",
        type = SettingType.DROPDOWN,
        options = "$CHAT_FORMAT,$LEGACY_CHAT_FORMAT,$RESPONSES_FORMAT,$ANTHROPIC_FORMAT,$GEMINI_FORMAT",
        defaultValue = CHAT_FORMAT, group = "endpoint", order = 5
    )
    var apiFormat: String = CHAT_FORMAT

) : PluginSettings.Configurable(), ConnectionSettingsEditor {
    internal var directoryHttp: HttpClient? = null
    override val connectionFields get() = ConnectionFields("baseUrl", "apiKey", "model", "apiFormat", "customHeaders")
    override val connectionPresets get() = ModelDirectory.presets
    override val connectionProtocols get() = ModelDirectory.protocols
    override suspend fun listConnectionModels(baseUrl: String, apiKey: String, protocol: String): Result<List<ConnectionModel>, ServiceError> {
        val http = directoryHttp ?: return Err(ServiceError.ConfigurationError("模型目录尚未初始化。"))
        return ModelDirectory.fetch(http, baseUrl, apiKey, protocol)
    }
    internal val endpointHost get() = runCatching { java.net.URI(baseUrl.trim()).host?.lowercase() }.getOrNull()



    companion object {
        const val DEFAULT_HEADERS = """{"HTTP-Referer": "https://github.com/ahatem/QTranslate", "X-Title": "QTranslate", "X-OpenRouter-Title": "QTranslate"}"""
        const val CHAT_FORMAT = "OpenAI Chat Completions"
        const val LEGACY_CHAT_FORMAT = "OpenAI Chat (max_tokens)"
        const val RESPONSES_FORMAT = "OpenAI Responses"
        const val ANTHROPIC_FORMAT = "Anthropic Messages"
        const val GEMINI_FORMAT = "Gemini generateContent"
    }

    internal val isDeepSeekEndpoint: Boolean
        get() = runCatching {
            java.net.URI(baseUrl.trim()).host.equals("api.deepseek.com", ignoreCase = true)
        }.getOrDefault(false)

    internal fun deepSeekPreset(): AISettings = AISettings(
        baseUrl = "https://api.deepseek.com",
        apiKey = deepseekApiKey.trim(),
        model = deepseekModel.trim(),
        temperature = 0.2,
        customHeaders = ""
    )

    /**
     * Whether [baseUrl] points at something running on this machine or network.
     *
     * A local server needs no API key, so requiring one would make Ollama and LM Studio
     * unusable. Matched on the host rather than on a list of known products, since anyone can
     * run an OpenAI-compatible server on any port.
     *
     * Deliberately generous: a private-network address counts, because a model served from
     * another machine on the same LAN is the same privacy story as one served from this one.
     */
    val isLocalEndpoint: Boolean
        get() = ConnectionAddress.isLocal(baseUrl)

    /**
     * The error to report when no key is set, or null when none is needed.
     *
     * A hosted endpoint without a key is "finish setting this up", which is a different problem
     * from a key the provider rejected, and the two deserve different messages. A local endpoint
     * without a key is not a problem at all.
     */
    internal fun addressError(): ServiceError.ConfigurationError? {
        // Private-LAN HTTP is allowed only without credentials, including custom headers.
        val credentials = if (customHeaders.isNotBlank() && customHeaders != DEFAULT_HEADERS) customHeaders else apiKey
        return ModelDirectory.connectionError(baseUrl, credentials)
    }

    fun missingKeyError(): ServiceError? = addressError() ?: if (apiKey.isBlank() && !isLocalEndpoint) {
        ServiceError.ConfigurationError("请在设置 → 插件 → AI Services 中填写此服务的 API 密钥，或配置本机服务。")
    } else {
        null
    }
}
