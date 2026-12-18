package com.obdcarinfo.app.obd

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Tells whether the car is stopped (N), moving forwards (D) or reversing (R). The car only reports speed, not direction, so this learns which way
 * "forward" is from the phone's motion sensor (the phone must sit fixed in a mount) and
 * then checks which way the car moves off. A best guess, not a reading from the gearbox.
 * Also estimates braking from how quickly the speed drops.
 */
class DirectionDetector(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(SensorManager::class.java)
    private val sensor = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val prefs = context.getSharedPreferences("direction", Context.MODE_PRIVATE)

    private val acc = FloatArray(3)   // smoothed phone acceleration
    private val axis = FloatArray(3)  // learned forward direction (sum)
    private var axisCount = 0

    @Volatile var motion = "N"; private set
    /** Smoothed change in road speed, m/s². */
    @Volatile var accel = 0.0; private set
    @Volatile var braking = false; private set

    private var lastSpeed = 0.0
    private var lastTime = 0L
    private var stoppedSince = 0L
    private var carAccel = 0.0

    init {
        for (i in 0..2) axis[i] = prefs.getFloat("a$i", 0f)
        axisCount = prefs.getInt("n", 0)
    }

    fun start() {
        sensor?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() {
        sm?.unregisterListener(this)
        save()
    }

    @Synchronized
    fun reset() {
        motion = "N"; braking = false; lastSpeed = 0.0; lastTime = 0L; stoppedSince = 0L; carAccel = 0.0
    }

    override fun onSensorChanged(e: SensorEvent) {
        synchronized(this) { for (i in 0..2) acc[i] = acc[i] * 0.85f + e.values[i] * 0.15f }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Called with every new speed reading from the car, in km/h. */
    @Synchronized
    fun onSpeed(kmh: Double) {
        val now = SystemClock.elapsedRealtime()
        if (lastTime != 0L) {
            val dt = (now - lastTime) / 1000.0
            if (dt > 0.05) carAccel = carAccel * 0.6 + ((kmh - lastSpeed) / 3.6 / dt) * 0.4
        }
        // Learn which way is forward. Above 15 km/h the car can't be reversing.
        if (kmh > 15 && abs(carAccel) > 0.8 && motion != "R") {
            val s = sign(carAccel).toFloat()
            for (i in 0..2) axis[i] = axis[i] * 0.995f + acc[i] * s
            axisCount++
            if (axisCount % 50 == 0) save()
        }
        braking = carAccel < -1.2 && kmh > 2
        if (kmh < 1) {
            if (stoppedSince == 0L) stoppedSince = now
            if (now - stoppedSince > 1500) motion = "N"
        } else {
            stoppedSince = 0L
            if (motion == "N") motion = if (movingBackward()) "R" else "D"
            if (kmh > 20) motion = "D"
        }
        accel = carAccel
        lastSpeed = kmh
        lastTime = now
    }

    private fun movingBackward(): Boolean {
        if (axisCount < 20) return false // not learned yet: assume forward
        val n = sqrt(axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2])
        if (n < 1e-3f) return false
        val dot = (acc[0] * axis[0] + acc[1] * axis[1] + acc[2] * axis[2]) / n
        return dot < -0.25f
    }

    private fun save() {
        prefs.edit().apply {
            for (i in 0..2) putFloat("a$i", axis[i])
            putInt("n", axisCount)
        }.apply()
    }
}
