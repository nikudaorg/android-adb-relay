package dev.adbrelay

/** Extracts the local port displayed by Android's Wireless debugging screens.
 * The host is never used as a forwarding destination. */
object AdbEndpointParser {
    private val address = Regex("""(?:[0-9]{1,3}\.){3}[0-9]{1,3}:([0-9]{2,5})""")
    fun port(value: String): Int? = address.find(value)?.groupValues?.get(1)
        ?.toIntOrNull()?.takeIf { it in 1024..65535 }
}
