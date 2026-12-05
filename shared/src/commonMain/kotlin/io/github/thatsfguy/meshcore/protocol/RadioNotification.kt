package io.github.thatsfguy.meshcore.protocol

/** Local companion variables advertised only by firmware with the corresponding hardware. */
enum class RadioNotification(val variable: String) {
    Led("notify_led"),
    Buzzer("notify_buzzer"),
}

data class RadioNotificationSettings(
    val led: Boolean? = null,
    val buzzer: Boolean? = null,
) {
    operator fun get(notification: RadioNotification): Boolean? = when (notification) {
        RadioNotification.Led -> led
        RadioNotification.Buzzer -> buzzer
    }

    internal companion object {
        fun parse(wire: String): RadioNotificationSettings {
            val entries = wire.split(',')
            fun setting(notification: RadioNotification): Boolean? {
                val key = notification.variable
                val entry = entries.singleOrNull { it.substringBefore(':').trim() == key }
                return when (entry) {
                    "$key:1" -> true
                    "$key:0" -> false
                    else -> null
                }
            }
            return RadioNotificationSettings(setting(RadioNotification.Led), setting(RadioNotification.Buzzer))
        }
    }
}
