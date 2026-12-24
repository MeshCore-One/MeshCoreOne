package one.meshcore.tools

import one.meshcore.settings.RadioCliKey

object RadioCliPassthrough {
    fun shouldSend(line: String): Boolean {
        val parts = line.split(WHITESPACE).filter { it.isNotEmpty() }.map { it.lowercase() }
        val verb = parts.getOrNull(VERB)
        val key = parts.getOrNull(KEY)
        if (verb == null || key == null || key.startsWith(ESCAPE_PREFIX)) return false
        return allowed(verb, key)
    }

    private fun allowed(verb: String, key: String): Boolean = when (verb) {
        GET -> key in GET_SET_KEYS || key in GET_ONLY_KEYS
        SET -> key in GET_SET_KEYS || key in SET_ONLY_KEYS
        else -> false
    }

    private const val VERB = 0
    private const val KEY = 1
    private const val GET = "get"
    private const val SET = "set"
    private const val ESCAPE_PREFIX = "_"
    private val WHITESPACE = Regex("\\s+")

    val GET_SET_KEYS = setOf(
        "af",
        "dutycycle",
        "int.thresh",
        "cad",
        "radio.rxgain",
        "radio.rxps",
        "rxdelay",
        "agc.reset.interval",
        "txdelay",
        "direct.txdelay",
        RadioCliKey.TIMEZONE_OFFSET,
        RadioCliKey.WIFI_SSID,
        RadioCliKey.WIFI_PASSWORD,
        RadioCliKey.WIFI_ENABLED,
        "radio.fem.rxgain",
        "radio.fem.txgain",
        "fan",
        "ble.name",
        "adc.multiplier",
        "buzzer",
        "ui.show_clock",
        "ui.auto_off_delay",
        "ui.backlight_delay",
        "ui.backlight_on_keys",
        "ui.backlight_on_msgs",
        "ui.auto_off_blank",
        "ui.auto_off_keep_msgs",
        "ui.max_partial",
        "ui.nd_name",
        "ui.gps_action",
    )

    val GET_ONLY_KEYS = setOf(RadioCliKey.WIFI_STATUS, RadioCliKey.WIFI_IP)

    val SET_ONLY_KEYS = setOf("pin", RadioCliKey.WIFI_CLEAR, "fan.lo", "fan.hi")
}
