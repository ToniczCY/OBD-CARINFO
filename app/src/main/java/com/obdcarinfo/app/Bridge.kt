package com.obdcarinfo.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import com.obdcarinfo.app.obd.CodeLearner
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

    // ---- Find car codes ----

    @JavascriptInterface
    fun learnInfo(): String = CodeLearner.info()

    /** Returns "" when started, otherwise the reason it can't start. */
    @JavascriptInterface
    fun learnScan(modulesCsv: String, full: Boolean): String {
        if (!ObdManager.isConnected()) return "Connect to the car first"
        return CodeLearner.requestScan(modulesCsv.split(',').filter { it.isNotBlank() }, full) ?: ""
    }

    @JavascriptInterface
    fun learnRecord(func: String, state: String, listen: Boolean): String {
        if (!ObdManager.isConnected()) return "Connect to the car first"
        return CodeLearner.requestRecord(func, state, listen) ?: ""
    }

    @JavascriptInterface
    fun learnAnalyze(func: String): String = CodeLearner.analyse(func)

    @JavascriptInterface
    fun learnTest(json: String) = CodeLearner.test(json.ifBlank { null })

    @JavascriptInterface
    fun learnSave(json: String) = CodeLearner.saveSignal(json)

    @JavascriptInterface
    fun learnForget(func: String) = CodeLearner.forget(func)

    @JavascriptInterface
    fun learnClear(func: String) = CodeLearner.clearRecordings(func)

    @JavascriptInterface
    fun learnCancel() = CodeLearner.cancelOp()

    // ---- maps, music, calls, settings ----

    /** Web request for map search and routes, made natively so it carries an app User-Agent. */
    @JavascriptInterface
    fun fetch(url: String, id: String) = activity.httpGet(url, id)

    @JavascriptInterface
    fun openWaze(lat: Double, lon: Double) = activity.runOnUiThread { activity.openWaze(lat, lon) }

    @JavascriptInterface
    fun media(cmd: String, arg: Double) = MediaWatcher.command(cmd, arg.toLong())

    @JavascriptInterface
    fun callAnswer() = CallWatcher.answer()

    @JavascriptInterface
    fun callEnd() = CallWatcher.end()

    @JavascriptInterface
    fun perms(): String = activity.permsJson()

    @JavascriptInterface
    fun askPerm(name: String) = activity.runOnUiThread { activity.askPerm(name) }

    @JavascriptInterface
    fun getPrefs(): String = JSONObject().apply {
        for (k in listOf("fullscreen", "dnd", "calls", "home")) put(k, UiPrefs.get(activity, k))
    }.toString()

    /** Returns "" when done, or why it couldn't be turned on. */
    @JavascriptInterface
    fun setPref(key: String, on: Boolean): String {
        var result = ""
        val latch = java.util.concurrent.CountDownLatch(1)
        activity.runOnUiThread { result = activity.applyPref(key, on); latch.countDown() }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return result
    }

    @JavascriptInterface
    fun openBluetoothSettings() = activity.runOnUiThread {
        runCatching { activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
    }
}
