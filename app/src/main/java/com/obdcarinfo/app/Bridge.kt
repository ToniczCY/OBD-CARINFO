package com.obdcarinfo.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import com.obdcarinfo.app.obd.DongleConfig
import com.obdcarinfo.app.obd.ObdManager
import org.json.JSONArray
import org.json.JSONObject

/** Methods the page calls as `Android.xxx()`. They run on a background thread. */
class Bridge(private val activity: MainActivity) {

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun listDongles(): String {
        val arr = JSONArray()
        if (!activity.needsBtPermission()) {
            val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter
            val paired = runCatching { adapter?.bondedDevices.orEmpty() }.getOrDefault(emptySet())
            paired.sortedBy { runCatching { it.name }.getOrNull() ?: "" }.forEach {
                val cfg = DongleConfig.bluetooth(it.address, runCatching { it.name }.getOrNull())
                arr.put(JSONObject().put("id", cfg.id).put("name", cfg.displayName))
            }
        }
        val wifi = DongleConfig.wifi()
        arr.put(JSONObject().put("id", wifi.id).put("name", wifi.displayName))
        return arr.toString()
    }

    @JavascriptInterface
    fun getSelectedDongle(): String = DongleConfig.load(activity)?.id ?: ""

    @JavascriptInterface
    fun connect(id: String, name: String) {
        val saved = DongleConfig.load(activity)
        val label = name.ifBlank { if (saved?.id == id) saved.btName ?: "" else "" }
        val cfg = DongleConfig.fromId(id, label) ?: return
        cfg.save(activity)
        ObdManager.reconnect(activity)
    }

    @JavascriptInterface
    fun disconnect() = ObdManager.disconnect()

    @JavascriptInterface
    fun setWanted(csv: String) = ObdManager.setWanted(csv.split(',').filter { it.isNotBlank() }.toSet())

    @JavascriptInterface
    fun clearCodes() = ObdManager.requestClearCodes()

    @JavascriptInterface
    fun readCodes() = ObdManager.requestReadCodes()

    @JavascriptInterface
    fun needsPermission(): Boolean = activity.needsBtPermission()

    @JavascriptInterface
    fun requestPermission() = activity.runOnUiThread { activity.requestBtPermission() }

    @JavascriptInterface
    fun openBluetoothSettings() = activity.runOnUiThread {
        runCatching { activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
    }
}
