package com.obdcarinfo.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import org.json.JSONObject

/**
 * Watches phone calls so the dashboard can show them as a bar with Answer and Decline,
 * and brings the dashboard back to the front when a call ends.
 */
object CallWatcher {

    @Volatile private var state = "idle"
    @Volatile private var number: String? = null
    @Volatile private var name: String? = null
    @Volatile private var since = 0L
    private var app: Context? = null
    private var tm: TelephonyManager? = null
    private var started = false
    private val main = Handler(Looper.getMainLooper())

    fun hasPermission(ctx: Context) = listOf(
        Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS,
    ).all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Suppress("DEPRECATION")
    private val listener = object : PhoneStateListener() {
        @Deprecated("Deprecated in Java")
        override fun onCallStateChanged(s: Int, phoneNumber: String?) {
            val was = state
            state = when (s) {
                TelephonyManager.CALL_STATE_RINGING -> "ringing"
                TelephonyManager.CALL_STATE_OFFHOOK -> "active"
                else -> "idle"
            }
            if (state != was) since = System.currentTimeMillis()
            if (!phoneNumber.isNullOrBlank()) {
                number = phoneNumber
                name = lookup(phoneNumber)
            }
            if (state == "idle") {
                number = null; name = null
                if (was != "idle") bringBack(1200)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun start(ctx: Context) {
        app = ctx.applicationContext
        if (started || ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val t = ctx.getSystemService(TelephonyManager::class.java) ?: return
        runCatching { t.listen(listener, PhoneStateListener.LISTEN_CALL_STATE); tm = t; started = true }
    }

    private fun lookup(num: String): String? {
        val c = app ?: return null
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num))
            c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    fun answer() {
        val c = app ?: return
        runCatching { c.getSystemService(TelecomManager::class.java)?.acceptRingingCall() }
        bringBack(1500) // the phone app may jump in front when a call is answered
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun end() {
        val c = app ?: return
        runCatching { c.getSystemService(TelecomManager::class.java)?.endCall() }
    }

    /** Brings the dashboard to the front, if the user turned that on and allowed it. */
    private fun bringBack(delayMs: Long) {
        val c = app ?: return
        if (!UiPrefs.get(c, "calls") || !Settings.canDrawOverlays(c)) return
        main.postDelayed({
            runCatching {
                c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
        }, delayMs)
    }

    fun json(): JSONObject = JSONObject().put("state", state).put("number", number ?: "").put("name", name ?: "").put("since", since)
}

/** Simple on/off settings shared by the page and the native side. */
object UiPrefs {
    fun get(ctx: Context, key: String) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean(key, key == "calls")
    fun set(ctx: Context, key: String, v: Boolean) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean(key, v).apply()
}
