package com.github.ahatem.qtranslate.plugins.ai

import com.github.ahatem.qtranslate.api.plugin.Plugin
import com.github.ahatem.qtranslate.api.plugin.HttpClient
import com.github.ahatem.qtranslate.api.plugin.PluginContext
import com.github.ahatem.qtranslate.api.plugin.Service
import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

/** Provides configurable AI text services and an independent DeepSeek translator. */
class AIPlugin : Plugin<AISettings> {

    private lateinit var pluginContext: PluginContext
    private val httpClient: HttpClient get() = pluginContext.http
    private lateinit var serviceClient: AIServiceClient

    private var settings: AISettings = AISettings()
    private var activeServices: List<Service> = emptyList()

    override suspend fun initialize(context: PluginContext): Result<Unit, ServiceError> {
        pluginContext = context

        settings = migrateLegacyHyConnection(AISettings(
            apiFormat     = context.settings.getString(KEY_API_FORMAT) ?: AISettings.CHAT_FORMAT,
            baseUrl       = context.settings.getString(KEY_BASE_URL) ?: AISettings().baseUrl,
            apiKey        = context.secrets.get(KEY_API_KEY) ?: "",
            model         = context.settings.getString(KEY_MODEL) ?: AISettings().model,
            temperature   = context.settings.getDouble(KEY_TEMPERATURE, 0.3),
            maxTokens     = context.settings.getInt(KEY_MAX_TOKENS, 4096),
            customHeaders = context.settings.getString(KEY_CUSTOM_HEADERS) ?: AISettings().customHeaders,
            deepseekApiKey = context.secrets.get(KEY_DEEPSEEK_API_KEY).orEmpty(),
            deepseekModel = context.settings.getString(KEY_DEEPSEEK_MODEL) ?: AISettings().deepseekModel
        ))


        serviceClient = AIServiceClient(
            pluginContext = context,
            httpClient    = httpClient,
            settings      = { this.settings }
        )

        pluginContext.logger.info(
            "AI Plugin initialized [baseUrl=${settings.baseUrl}, model=${settings.model}]"
        )
        return Ok(Unit)
    }

    override suspend fun onEnable(): Result<Unit, ServiceError> {
        // Only a warning when a key is actually needed. A local endpoint runs perfectly well
        // without one, and warning there would send someone hunting for a problem that is not
        // there.
        if (settings.missingKeyError() != null) {
            pluginContext.logger.warn(
                "AI Plugin enabled without an API key for ${settings.baseUrl} — " +
                    "services will report a configuration error until a key is set."
            )
        }
        buildServices()
        pluginContext.logger.info("AI Plugin enabled with ${activeServices.size} services")
        return Ok(Unit)
    }

    override suspend fun onSettingsChanged(settings: AISettings): Result<Unit, ServiceError> {
        val error = validateSettings(settings)
        if (error != null) return Err(error)

        pluginContext.settings.put(KEY_API_FORMAT, settings.apiFormat)
        pluginContext.settings.put(KEY_BASE_URL, settings.baseUrl)
        pluginContext.secrets.put(KEY_API_KEY, settings.apiKey)
        pluginContext.settings.put(KEY_MODEL, settings.model)
        pluginContext.settings.put(KEY_TEMPERATURE, settings.temperature)
        pluginContext.settings.put(KEY_MAX_TOKENS, settings.maxTokens)
        pluginContext.settings.put(KEY_CUSTOM_HEADERS, settings.customHeaders)
        if (settings.deepseekApiKey.isBlank()) {
            pluginContext.secrets.remove(KEY_DEEPSEEK_API_KEY)
        } else {
            pluginContext.secrets.put(KEY_DEEPSEEK_API_KEY, settings.deepseekApiKey.trim())
        }
        pluginContext.settings.put(KEY_DEEPSEEK_MODEL, settings.deepseekModel.trim())

        this.settings = settings

        pluginContext.logger.info(
            "AI Plugin settings updated [baseUrl=${settings.baseUrl}, model=${settings.model}]"
        )
        return Ok(Unit)
    }

    override suspend fun onDisable() {
        pluginContext.logger.info("AI Plugin disabled")
        activeServices = emptyList()
    }

    override suspend fun shutdown() {
        pluginContext.logger.info("AI Plugin shutting down")

    }

    override fun getServices(): List<Service> = activeServices

    override fun getSettings(): AISettings = settings.also { it.directoryHttp = httpClient }

    private suspend fun migrateLegacyHyConnection(current: AISettings): AISettings {
        if (pluginContext.settings.getBoolean(KEY_HY_MIGRATED, false)) return current
        val legacyKey = pluginContext.secrets.get(KEY_HY_MT_API_KEY)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return current
        // Adopt the old Key only if the general connection is still the factory default.
        val defaults = AISettings()
        if (current.apiKey.isNotBlank() || current.baseUrl != defaults.baseUrl ||
            current.model != defaults.model || current.apiFormat != defaults.apiFormat ||
            current.customHeaders != defaults.customHeaders) {
            pluginContext.settings.put(KEY_HY_MIGRATED, true)
            return current
        }
        val migrated = current.copy(
            baseUrl = HyMtTranslator.TOKENHUB_URL,
            apiKey = legacyKey,
            model = "hy-mt2-pro",
            apiFormat = AISettings.LEGACY_CHAT_FORMAT,
            customHeaders = ""
        )
        pluginContext.settings.put(KEY_BASE_URL, migrated.baseUrl)
        pluginContext.settings.put(KEY_MODEL, migrated.model)
        pluginContext.settings.put(KEY_API_FORMAT, migrated.apiFormat)
        pluginContext.settings.put(KEY_CUSTOM_HEADERS, migrated.customHeaders)
        pluginContext.secrets.put(KEY_API_KEY, migrated.apiKey)
        pluginContext.settings.put(KEY_HY_MIGRATED, true)
        return migrated
    }

    private fun buildServices() {
        activeServices = listOf(
            AITranslatorService(client = serviceClient, hyMt = {
                val current = settings
                if (current.model.trim() == "hy-mt2-pro" && ModelDirectory.isTokenHub(current.endpointHost) &&
                    current.addressError() == null && current.apiFormat in listOf(AISettings.CHAT_FORMAT, AISettings.LEGACY_CHAT_FORMAT)) {
                    HyMtTranslator(httpClient, current.baseUrl.trim().trimEnd('/')) { current.apiKey }
                } else null
            }),
            AITranslatorService(
                client = AIServiceClient(pluginContext, httpClient) { settings.deepSeekPreset() },
                key = "deepseek-translator",
                name = "DeepSeek"
            ),
            AISummarizerService(client = serviceClient),
            AIRewriterService(client = serviceClient),
            AISpellCheckerService(client = serviceClient),
            AIDictionaryService(client = serviceClient),
            AIVisionOcrService(client = serviceClient)
        )
    }

    private fun validateSettings(settings: AISettings): ServiceError.ValidationError? = when {
        settings.addressError() != null ->
            ServiceError.ValidationError(requireNotNull(settings.addressError()).message)
        settings.model.isBlank() ->
            ServiceError.ValidationError("请选择模型或填写模型 ID。")
        settings.deepseekModel.isBlank() ->
            ServiceError.ValidationError("请填写 DeepSeek 模型 ID。")
        settings.temperature !in 0.0..2.0 ->
            ServiceError.ValidationError("温度范围为 0 至 2。")
        settings.maxTokens < 1 ->
            ServiceError.ValidationError("最大输出 Token 数至少为 1。")
        else -> null
    }

    private companion object {
        const val KEY_API_FORMAT = "apiFormat"
        const val KEY_HY_MT_API_KEY = "hyMtApiKey"
        const val KEY_HY_MIGRATED = "legacyHyConnectionMigrated"
        const val KEY_BASE_URL       = "baseUrl"
        const val KEY_API_KEY        = "apiKey"
        const val KEY_MODEL          = "model"
        const val KEY_TEMPERATURE    = "temperature"
        const val KEY_MAX_TOKENS     = "maxTokens"
        const val KEY_CUSTOM_HEADERS = "customHeaders"
        const val KEY_DEEPSEEK_API_KEY = "deepseekApiKey"
        const val KEY_DEEPSEEK_MODEL = "deepseekModel"
    }
}
