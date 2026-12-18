package com.obdcarinfo.app.obd

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns the single connection to the dongle, polls the values the page shows,
 * reads fault codes and the VIN, and hands everything to the page as JSON.
 */
object ObdManager {

    private class Pid(val slow: Boolean, val decode: (IntArray) -> Map<String, Double>?)

    private fun one(key: String, f: (Int) -> Double) = { d: IntArray -> d.getOrNull(0)?.let { mapOf(key to f(it)) } }
    private fun two(key: String, f: (Int, Int) -> Double) =
        { d: IntArray -> if (d.size >= 2) mapOf(key to f(d[0], d[1])) else null }

    /** Standard mode-01 PIDs (SAE J1979) and their formulas. */
    private val PIDS: Map<Int, Pid> = mapOf(
        0x0C to Pid(false, two("rpm") { a, b -> (a * 256 + b) / 4.0 }),
        0x0D to Pid(false, one("spd") { it.toDouble() }),
        0x0B to Pid(false, one("map") { it.toDouble() }),
        0x11 to Pid(false, one("thr") { it * 100.0 / 255 }),
        0x04 to Pid(false, one("load") { it * 100.0 / 255 }),
        0x49 to Pid(false, one("pedal") { it * 100.0 / 255 }),
        0x10 to Pid(false, two("maf") { a, b -> (a * 256 + b) / 100.0 }),
        0x0E to Pid(false, one("adv") { it / 2.0 - 64 }),
        0x06 to Pid(false, one("stft") { (it - 128) * 100.0 / 128 }),
        0x5E to Pid(false, two("rate") { a, b -> (a * 256 + b) / 20.0 }),
        0x05 to Pid(true, one("cool") { it - 40.0 }),
        0x0F to Pid(true, one("iat") { it - 40.0 }),
        0x33 to Pid(true, one("baro") { it.toDouble() }),
        0x5C to Pid(true, one("oil") { it - 40.0 }),
        0x2F to Pid(true, one("fuel") { it * 100.0 / 255 }),
        0x46 to Pid(true, one("amb") { it - 40.0 }),
        0x07 to Pid(true, one("ltft") { (it - 128) * 100.0 / 128 }),
        0x3C to Pid(true, two("cat") { a, b -> (a * 256 + b) / 10.0 - 40 }),
        0x1F to Pid(true, two("run") { a, b -> (a * 256 + b).toDouble() }),
    )

    /** Which PIDs each tile on the page needs. */
    private val TILE_PIDS = mapOf(
        "rpm" to listOf(0x0C), "boost" to listOf(0x0B, 0x33), "cool" to listOf(0x05), "iat" to listOf(0x0F),
        "spd" to listOf(0x0D), "thr" to listOf(0x11), "load" to listOf(0x04), "pedal" to listOf(0x49),
        "oil" to listOf(0x5C), "fuel" to listOf(0x2F), "rate" to listOf(0x5E, 0x10), "maf" to listOf(0x10),
        "mapabs" to listOf(0x0B), "baro" to listOf(0x33), "amb" to listOf(0x46), "adv" to listOf(0x0E),
        "stft" to listOf(0x06), "ltft" to listOf(0x07), "cat" to listOf(0x3C), "run" to listOf(0x1F),
    )

    private const val RETRY_DELAY_MS = 5000L

    @Volatile var direction: DirectionDetector? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var transport: ObdTransport? = null

    @Volatile private var status = "off"
    @Volatile private var message = ""
    @Volatile private var desc = ""
    private val readings = ConcurrentHashMap<String, Double>()
    @Volatile private var mil: Boolean? = null
    @Volatile private var dtcs: List<Pair<String, String>>? = null
    @Volatile private var vin: String? = null

    @Volatile private var wanted: Set<String> = setOf("rpm", "boost", "cool", "iat", "spd", "bat")
    @Volatile private var clearRequested = false
    @Volatile private var readRequested = false

    fun setWanted(keys: Set<String>) { wanted = keys }
    fun requestClearCodes() { clearRequested = true }
    fun requestReadCodes() { readRequested = true }

    /** Starts connecting (and keeps retrying) unless already running. */
    @Synchronized
    fun connect(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = scope.launch { runWithRetry(app) }
    }

    @Synchronized
    fun reconnect(context: Context) {
        disconnect()
        connect(context)
    }

    @Synchronized
    fun disconnect() {
        job?.cancel()
        job = null
        transport?.close() // unblocks a pending Bluetooth/TCP connect
        transport = null
        setStatus("off", "")
        vin = null
    }

    private fun setStatus(s: String, msg: String) {
        status = s
        message = msg
        if (s != "connected") {
            readings.clear(); mil = null; dtcs = null; direction?.reset()
        }
    }

    /** Everything the page needs, as a JSON object literal. */
    fun stateJson(): String {
        val o = JSONObject()
        o.put("status", status)
        o.put("message", message)
        o.put("desc", desc)
        val r = JSONObject()
        for ((k, v) in readings) if (v.isFinite()) r.put(k, v)
        o.put("readings", r)
        o.put("mil", mil ?: JSONObject.NULL)
        val list = dtcs
        o.put("dtcs", if (list == null) JSONObject.NULL else JSONArray().apply {
            list.forEach { (code, type) -> put(JSONObject().put("code", code).put("type", type)) }
        })
        val d = direction
        o.put("dir", if (status == "connected") d?.gear ?: "P" else "P")
        o.put("braking", status == "connected" && d?.braking == true)
        vin?.let { v ->
            val info = Vin.decode(v)
            o.put("vin", v)
            o.put("make", info.make ?: JSONObject.NULL)
            o.put("model", info.model ?: JSONObject.NULL)
            o.put("year", info.year ?: JSONObject.NULL)
        }
        return o.toString()
    }

    private suspend fun runWithRetry(context: Context) {
        while (currentCoroutineContext().isActive) {
            try {
                runOnce(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                setStatus("error", e.message ?: e.javaClass.simpleName)
            }
            delay(RETRY_DELAY_MS)
        }
    }

    private suspend fun runOnce(context: Context) {
        val config = DongleConfig.load(context)
            ?: throw IOException("Choose your dongle in Settings first")
        setStatus("connecting", "")
        val t = config.createTransport(context)
        transport = t
        try {
            t.open()
            val elm = Elm327(t)
            val id = elm.initialize()
            val supported = elm.supportedPids()
            val protocol = elm.protocolName()
            currentCoroutineContext().ensureActive()
            desc = "$id · $protocol"
            setStatus("connected", "")
            vin = runCatching { elm.readVin() }.getOrNull()
            readCodes(elm)
            poll(elm, supported)
        } finally {
            t.close()
            if (transport === t) transport = null
        }
    }

    private suspend fun poll(elm: Elm327, supported: Set<Int>) {
        var cycle = 0
        while (currentCoroutineContext().isActive) {
            if (clearRequested) {
                clearRequested = false
                elm.clearDtcs()
                delay(1000)
                readCodes(elm)
            }
            if (readRequested) {
                readRequested = false
                readCodes(elm)
            }
            val w = wanted
            // Speed and RPM are always read: they drive the car animation and P/D/R.
            val pids = (listOf(0x0D, 0x0C) + w.flatMap { TILE_PIDS[it].orEmpty() }).distinct().filter { it in supported }
            for (p in pids) if (PIDS[p]?.slow == false) read(elm, p)
            if (cycle % 10 == 0) {
                for (p in pids) if (PIDS[p]?.slow == true) read(elm, p)
                if ("bat" in w) elm.batteryVoltage()?.let { readings["bat"] = it.toDouble() }
            }
            if (cycle > 0 && cycle % 200 == 0) checkMil(elm)
            cycle++
            if (pids.isEmpty()) delay(500)
        }
    }

    private suspend fun read(elm: Elm327, pid: Int) {
        val data = elm.queryPid(pid) ?: return
        currentCoroutineContext().ensureActive()
        PIDS[pid]?.decode?.invoke(data)?.forEach { (k, v) -> readings[k] = v }
        if (pid == 0x0D) data.getOrNull(0)?.let { direction?.onSpeed(it.toDouble()) }
    }

    /** Check-engine light and code count (PID 01); re-reads codes if the count changed. */
    private suspend fun checkMil(elm: Elm327) {
        val d = elm.queryPid(0x01) ?: return
        val a = d.getOrNull(0) ?: return
        mil = a and 0x80 != 0
        val stored = dtcs?.count { it.second == "Stored" }
        if (stored != (a and 0x7F)) readCodes(elm)
    }

    private suspend fun readCodes(elm: Elm327) {
        val stored = runCatching { elm.readDtcs("03") }.getOrDefault(emptyList())
        val pending = runCatching { elm.readDtcs("07") }.getOrDefault(emptyList())
        dtcs = stored.map { it to "Stored" } + pending.filter { it !in stored }.map { it to "Pending" }
        elm.queryPid(0x01)?.getOrNull(0)?.let { mil = it and 0x80 != 0 }
    }
}
