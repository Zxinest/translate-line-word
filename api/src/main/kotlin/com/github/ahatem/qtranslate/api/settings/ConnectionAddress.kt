package com.github.ahatem.qtranslate.api.settings

import java.net.URI

/** Accept HTTPS anywhere, loopback HTTP, and keyless private-LAN HTTP for local model servers. */
public object ConnectionAddress {
    public fun accepts(address: String, apiKey: String): Boolean {
        val uri = runCatching { URI(address.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false
        return uri.scheme.equals("https", true) || (uri.scheme.equals("http", true) &&
            (loopback(host) || (apiKey.isBlank() && localHost(host))))
    }

    public fun isLocal(address: String): Boolean = runCatching {
        URI(address.trim()).host?.lowercase()?.let(::localHost) == true
    }.getOrDefault(false)

    private fun loopback(host: String): Boolean = host in setOf("localhost", "[::1]", "[0:0:0:0:0:0:0:1]") ||
        ipv4(host)?.first() == 127

    private fun localHost(host: String): Boolean {
        if (loopback(host) || host.endsWith(".local")) return true
        val octets = ipv4(host) ?: return false
        return octets[0] == 10 || (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31)
    }

    private fun ipv4(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        }
    }
}
