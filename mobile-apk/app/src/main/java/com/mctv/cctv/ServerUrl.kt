package com.mctv.cctv

object ServerUrl {
    fun normalize(raw: String): Pair<String, String> {
        val trimmed = raw.trim().trimEnd('/')
        val useTls = when {
            trimmed.startsWith("https://", true) || trimmed.startsWith("wss://", true) -> true
            trimmed.startsWith("http://", true) || trimmed.startsWith("ws://", true) -> false
            else -> {
                val hostOnly = trimmed.substringBefore("/")
                val isIp = hostOnly.substringBefore(":").all { it.isDigit() || it == '.' }
                !isIp && !hostOnly.startsWith("localhost", true)
            }
        }
        val cleanHost = trimmed
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .trimEnd('/')
        val httpBase = "${if (useTls) "https" else "http"}://$cleanHost"
        val wsUrl = "${if (useTls) "wss" else "ws"}://$cleanHost/ws/device"
        return httpBase to wsUrl
    }
}
