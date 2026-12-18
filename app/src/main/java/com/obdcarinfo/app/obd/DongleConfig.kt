package com.obdcarinfo.app.obd

import android.content.Context
import java.io.IOException

/** Which dongle to use, chosen in the app's settings. */
data class DongleConfig(
    val type: Type,
    val btAddress: String? = null,
    val btName: String? = null,
    val wifiHost: String = DEFAULT_WIFI_HOST,
    val wifiPort: Int = DEFAULT_WIFI_PORT,
) {
    enum class Type { BLUETOOTH, WIFI }

    /** Stable id shared with the page: "bt:<address>" or "wifi:<host>:<port>". */
    val id: String
        get() = when (type) {
            Type.BLUETOOTH -> "bt:$btAddress"
            Type.WIFI -> "wifi:$wifiHost:$wifiPort"
        }

    val displayName: String
        get() = when (type) {
            Type.BLUETOOTH -> "${btName ?: btAddress} (Bluetooth)"
            Type.WIFI -> "Wi-Fi dongle ($wifiHost:$wifiPort)"
        }

    fun createTransport(context: Context): ObdTransport = when (type) {
        Type.BLUETOOTH -> BluetoothTransport(
            context,
            btAddress ?: throw IOException("No Bluetooth dongle chosen. Pick one in Settings."),
        )
        Type.WIFI -> WifiTransport(context, wifiHost, wifiPort)
    }

    fun save(context: Context) {
        prefs(context).edit()
            .putString(KEY_TYPE, type.name)
            .putString(KEY_BT_ADDRESS, btAddress)
            .putString(KEY_BT_NAME, btName)
            .putString(KEY_WIFI_HOST, wifiHost)
            .putInt(KEY_WIFI_PORT, wifiPort)
            .apply()
    }

    companion object {
        const val DEFAULT_WIFI_HOST = "192.168.0.10"
        const val DEFAULT_WIFI_PORT = 35000

        private const val PREFS = "dongle"
        private const val KEY_TYPE = "type"
        private const val KEY_BT_ADDRESS = "bt_address"
        private const val KEY_BT_NAME = "bt_name"
        private const val KEY_WIFI_HOST = "wifi_host"
        private const val KEY_WIFI_PORT = "wifi_port"

        fun bluetooth(address: String, name: String?) =
            DongleConfig(Type.BLUETOOTH, btAddress = address, btName = name)

        fun wifi(host: String = DEFAULT_WIFI_HOST, port: Int = DEFAULT_WIFI_PORT) =
            DongleConfig(Type.WIFI, wifiHost = host, wifiPort = port)

        /** Builds a config from a page id; [name] is the label shown in the list (may be blank). */
        fun fromId(id: String, name: String?): DongleConfig? = when {
            id.startsWith("bt:") -> bluetooth(id.removePrefix("bt:"), name?.removeSuffix(" (Bluetooth)")?.ifBlank { null })
            id.startsWith("wifi:") -> {
                val parts = id.removePrefix("wifi:").split(":")
                wifi(parts.getOrNull(0)?.ifBlank { null } ?: DEFAULT_WIFI_HOST, parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_WIFI_PORT)
            }
            else -> null
        }

        fun load(context: Context): DongleConfig? {
            val p = prefs(context)
            val type = p.getString(KEY_TYPE, null)
                ?.let { runCatching { Type.valueOf(it) }.getOrNull() } ?: return null
            return DongleConfig(
                type = type,
                btAddress = p.getString(KEY_BT_ADDRESS, null),
                btName = p.getString(KEY_BT_NAME, null),
                wifiHost = p.getString(KEY_WIFI_HOST, DEFAULT_WIFI_HOST) ?: DEFAULT_WIFI_HOST,
                wifiPort = p.getInt(KEY_WIFI_PORT, DEFAULT_WIFI_PORT),
            )
        }

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
