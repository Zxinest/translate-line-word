package com.github.ahatem.qtranslate.plugins.common

import com.github.ahatem.qtranslate.api.plugin.ServiceError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Test-only transport for opt-in, environment-credential integration tests. Never logs requests. */
class LiveTestHttpClient : TextHttpClient() {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()

    override suspend fun get(
        url: String, headers: Map<String, String>, queryParams: Map<String, Any?>
    ): Result<String, ServiceError> = error("Integration tests only send POST requests")

    override suspend fun post(
        url: String, headers: Map<String, String>, body: String?, queryParams: Map<String, Any?>
    ): Result<String, ServiceError> {
        require(queryParams.isEmpty())
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(90))
        // java.net.http derives Host from the URI and forbids setting it manually.
        headers.filterKeys { !it.equals("Host", ignoreCase = true) }
            .forEach { (key, value) -> request.header(key, value) }
        return try {
            val response = client.send(
                request.POST(HttpRequest.BodyPublishers.ofString(body.orEmpty())).build(),
                HttpResponse.BodyHandlers.ofString()
            )
            if (response.statusCode() == 200) Ok(response.body())
            else Err(ServiceError.UnknownError("Integration endpoint returned HTTP ${response.statusCode()}"))
        } catch (_: java.io.IOException) {
            Err(ServiceError.NetworkError("Integration endpoint could not be reached"))
        }
    }
}
