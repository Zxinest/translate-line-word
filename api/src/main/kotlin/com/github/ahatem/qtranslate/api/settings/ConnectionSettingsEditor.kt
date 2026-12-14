package com.github.ahatem.qtranslate.api.settings

import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.michaelbull.result.Result

/** Optional capability of a plugin settings instance. Lookup uses the current, unsaved form values. */
public interface ConnectionSettingsEditor {
    public val connectionFields: ConnectionFields
    public val connectionPresets: List<ConnectionPreset>
    public val connectionProtocols: List<String>

    /** Read-only model discovery. Must not persist credentials or perform inference. */
    public suspend fun listConnectionModels(
        baseUrl: String, apiKey: String, protocol: String
    ): Result<List<ConnectionModel>, ServiceError>
}

/** Names of the annotated plugin settings populated by the connection form. */
public data class ConnectionFields(
    val baseUrl: String, val apiKey: String, val model: String, val protocol: String, val headers: String? = null
)

public data class ConnectionPreset(
    val name: String, val baseUrl: String, val protocols: List<String>, val defaultModel: String = ""
)

public data class ConnectionModel(val id: String, val suggestedProtocol: String? = null)
