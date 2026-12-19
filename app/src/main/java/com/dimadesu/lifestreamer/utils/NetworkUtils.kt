package com.dimadesu.lifestreamer.utils

object NetworkUtils {
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    fun isLocalHost(host: String): Boolean {
        val cleanHost = host
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .lowercase()
        if (cleanHost == "localhost" || cleanHost.endsWith(".localhost") || cleanHost.endsWith(".local")) {
            return true
        }
        if (cleanHost == "::1" || cleanHost.startsWith("fe80:")) {
            return true
        }
        if (cleanHost.contains(':') &&
            (cleanHost.startsWith("fc") || cleanHost.startsWith("fd"))
        ) {
            return true
        }

        val octets = cleanHost.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return false
        return octets[0] == 10 ||
            octets[0] == 127 ||
            (octets[0] == 169 && octets[1] == 254) ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }
}
