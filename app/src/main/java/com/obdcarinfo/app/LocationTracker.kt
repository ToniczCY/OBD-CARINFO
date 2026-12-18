package com.obdcarinfo.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import org.json.JSONObject

/** Phone GPS position for the map, navigation and sunset times. */
object LocationTracker : LocationListener {

    @Volatile private var last: Location? = null
    private var lm: LocationManager? = null
    private var running = false

    fun hasPermission(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (running || !hasPermission(ctx)) return
        val m = ctx.getSystemService(LocationManager::class.java) ?: return
        lm = m
        running = true
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                if (m.isProviderEnabled(p)) {
                    m.getLastKnownLocation(p)?.let { if (last == null || it.time > last!!.time) last = it }
                    m.requestLocationUpdates(p, 1000L, 0f, this, Looper.getMainLooper())
                }
            }
        }
    }

    fun stop() {
        runCatching { lm?.removeUpdates(this) }
        running = false
    }

    override fun onLocationChanged(location: Location) {
        val l = last
        // Prefer GPS; take network fixes only when GPS is stale.
        if (l == null || location.provider == LocationManager.GPS_PROVIDER || location.time - l.time > 10_000) last = location
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    fun json(): Any {
        val l = last ?: return JSONObject.NULL
        return JSONObject().put("lat", l.latitude).put("lon", l.longitude).put("acc", l.accuracy.toDouble())
            .put("spd", if (l.hasSpeed()) l.speed.toDouble() else 0.0)
            .put("brg", if (l.hasBearing()) l.bearing.toDouble() else 0.0)
            .put("age", (System.currentTimeMillis() - l.time) / 1000)
    }
}
