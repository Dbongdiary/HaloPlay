package com.shilapi.xcertplay.diagnostics

/** Keep useful transport state without placing phone payloads in Android's system log. */
object ReceiverLogPrivacy {
    private val privateData = Regex(
        "(?i)(pass(word|phrase)?|token|private.?key|certificate|pair.?record|ssid|body=|payload=|hex=|NMEA|latitude|longitude)",
    )
    private val namedDevice = Regex("(?i)(phone|device|peer|host)?name[=:]")
    private val mac = Regex("(?i)(?<![0-9a-f])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f])")
    private val identifier = Regex("(?i)\\b[0-9a-f]{24,}\\b|\\b[0-9a-f]{8}-[0-9a-f-]{27,}\\b|\\b[0-9a-f]{8}-[0-9a-f]{16}\\b")
    private val ipv4 = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")
    private val ipv6 = Regex("(?i)(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}")

    fun redact(message: String): String? {
        if (message.contains('\n') || message.contains('\r') || message.contains("TRACE ") ||
            message.contains("PHONE ") || privateData.containsMatchIn(message) ||
            namedDevice.containsMatchIn(message)) return null
        return message.replace(mac, "[address]").replace(identifier, "[identifier]")
            .replace(ipv4, "[ip]").replace(ipv6, "[ip]").take(700)
    }
}
