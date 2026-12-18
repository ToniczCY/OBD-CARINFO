package com.obdcarinfo.app.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** A byte pipe to an ELM327 dongle. */
interface ObdTransport {
    val input: InputStream
    val output: OutputStream
    fun open()
    fun close()
}

/** Bluetooth Classic (SPP) ELM327 dongle — the most common cheap kind. */
class BluetoothTransport(
    private val context: Context,
    private val address: String,
) : ObdTransport {

    @Volatile private var socket: BluetoothSocket? = null

    override val input: InputStream
        get() = socket?.inputStream ?: throw IOException("Not connected")
    override val output: OutputStream
        get() = socket?.outputStream ?: throw IOException("Not connected")

    @SuppressLint("MissingPermission")
    override fun open() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Bluetooth permission missing. Open OBD CarInfo and allow Bluetooth access.")
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("This phone has no Bluetooth")
        if (!adapter.isEnabled) throw IOException("Bluetooth is turned off")

        val device = adapter.getRemoteDevice(address)
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
            // Needs BLUETOOTH_SCAN on Android 12+; not essential.
        }

        val standard = device.createRfcommSocketToServiceRecord(SPP_UUID)
        socket = try {
            standard.connect()
            standard
        } catch (e: IOException) {
            runCatching { standard.close() }
            // Some ELM327 clones only answer on RFCOMM channel 1.
            val fallback = try {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            } catch (_: Exception) {
                throw IOException("Couldn't connect to the dongle over Bluetooth. Is the ignition on?", e)
            }
            try {
                fallback.connect()
                fallback
            } catch (e2: IOException) {
                runCatching { fallback.close() }
                throw IOException("Couldn't connect to the dongle over Bluetooth. Is the ignition on?", e2)
            }
        }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/** Wi-Fi ELM327 dongle (usually 192.168.0.10:35000). */
class WifiTransport(
    private val context: Context,
    private val host: String,
    private val port: Int,
) : ObdTransport {

    @Volatile private var socket: Socket? = null

    override val input: InputStream
        get() = socket?.getInputStream() ?: throw IOException("Not connected")
    override val output: OutputStream
        get() = socket?.getOutputStream() ?: throw IOException("Not connected")

    override fun open() {
        val s = Socket()
        socket = s
        try {
            // The dongle's Wi-Fi has no internet, so Android may route over mobile data.
            // Bind the socket to the Wi-Fi network explicitly.
            val cm = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            val wifi = cm?.allNetworks?.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            wifi?.bindSocket(s)
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 5000)
        } catch (e: IOException) {
            close()
            throw IOException("Couldn't reach the Wi-Fi dongle at $host:$port. Is the phone on its Wi-Fi?", e)
        }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }
}
