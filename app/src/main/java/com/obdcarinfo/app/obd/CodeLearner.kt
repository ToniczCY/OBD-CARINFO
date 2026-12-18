package com.obdcarinfo.app.obd

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds manufacturer-specific codes by training. Only reads from the car (mode 22).
 *
 * 1. Scan: asks each module for every value in the usual ranges and remembers which ones answer.
 * 2. Record: while you hold a function in one state (handbrake on, say), reads all those values.
 * 3. Analyse: finds a byte (and bits) that is the same every time a state is recorded and
 *    different between states. Those are the candidates.
 * 4. Test and save: shows a candidate live; once saved, the app reads it while driving.
 */
object CodeLearner {

    /** Modules on the main (HS-CAN) network of most Fords from about 2008. */
    val MODULES = linkedMapOf(
        "7E0" to "Engine (PCM)", "7E1" to "Gearbox (TCM)", "760" to "ABS and brakes",
        "726" to "Body (BCM)", "720" to "Instrument cluster", "730" to "Power steering", "737" to "Airbags",
    )

    /** Functions you can train, and their states. */
    val FUNCS = linkedMapOf(
        "handbrake" to listOf("Off", "On"),
        "brake" to listOf("Released", "Pressed"),
        "lowbeam" to listOf("Off", "On"),
        "highbeam" to listOf("Off", "On"),
        "lever" to listOf("P", "R", "N", "D"),
    )

    /** Value ranges Ford modules commonly use (about 5,600 per module). */
    private val STANDARD_RANGES = listOf(0x1000..0x1FFF, 0x2800..0x28FF, 0x4000..0x41FF, 0x5900..0x59FF, 0xD100..0xD1FF, 0xDD00..0xDEFF)

    data class Signal(val func: String, val module: String, val did: Int, val byte: Int, val mask: Int, val states: Map<String, Int>) {
        fun decode(data: IntArray?): String? {
            val v = data?.getOrNull(byte) ?: return null
            val m = v and mask
            return states.entries.firstOrNull { it.value == m }?.key
        }

        val broadcast get() = module == "CAN"

        fun describe() = if (broadcast) "Broadcast message %03X · byte ${byte + 1} · mask %02X".format(did, mask)
        else "${MODULES[module] ?: module} $module · value %04X · byte ${byte + 1} · mask %02X".format(did, mask)

        suspend fun read(elm: Elm327): IntArray? = if (broadcast) elm.readFrame(did) else elm.readDid(module, did)

        fun toJson(): JSONObject = JSONObject().put("func", func).put("module", module).put("did", did).put("byte", byte)
            .put("mask", mask).put("states", JSONObject(states as Map<*, *>)).put("text", describe())

        companion object {
            fun fromJson(o: JSONObject): Signal {
                val st = o.getJSONObject("states")
                return Signal(o.getString("func"), o.getString("module"), o.getInt("did"), o.getInt("byte"), o.getInt("mask"),
                    st.keys().asSequence().associateWith { st.getInt(it) })
            }
        }
    }

    private sealed interface Op {
        data class Scan(val modules: List<String>, val full: Boolean) : Op
        data class Record(val func: String, val state: String, val listen: Boolean) : Op
    }

    private lateinit var prefs: SharedPreferences
    private val scanned = ConcurrentHashMap<String, List<Int>>()
    private val signals = ConcurrentHashMap<String, Signal>()
    /** func → recordings; each maps a key (module:value or CAN:id) to every reading seen. */
    private val recordings = ConcurrentHashMap<String, MutableList<Pair<String, Map<String, List<IntArray>>>>>()
    @Volatile private var lastOverflow = false

    @Volatile private var pending: Op? = null
    @Volatile private var cancel = false
    @Volatile var busy = false; private set
    @Volatile private var opText = ""
    @Volatile private var progress = 0
    @Volatile private var total = 0
    @Volatile private var message = ""
    @Volatile private var done = 0
    @Volatile private var testSignal: Signal? = null
    @Volatile private var testValue: String? = null
    @Volatile private var testRaw: String? = null
    @Volatile private var report = ""

    /** Current state of each saved function, read while driving. */
    val live = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("learn", Context.MODE_PRIVATE)
        runCatching {
            val sc = JSONObject(prefs.getString("scanned", "{}")!!)
            sc.keys().forEach { k -> val a = sc.getJSONArray(k); scanned[k] = (0 until a.length()).map { a.getInt(it) } }
            val sg = JSONObject(prefs.getString("signals", "{}")!!)
            sg.keys().forEach { k -> signals[k] = Signal.fromJson(sg.getJSONObject(k)) }
            report = prefs.getString("report", "") ?: ""
        }
    }

    private fun save() {
        val sc = JSONObject(); scanned.forEach { (k, v) -> sc.put(k, JSONArray(v)) }
        val sg = JSONObject(); signals.forEach { (k, v) -> sg.put(k, v.toJson()) }
        prefs.edit().putString("scanned", sc.toString()).putString("signals", sg.toString()).apply()
    }

    fun hasSignal(func: String) = signals.containsKey(func)

    // ---- requests from the page ----

    fun requestScan(modules: List<String>, full: Boolean): String? {
        if (busy || pending != null) return "Busy, try again in a moment"
        pending = Op.Scan(modules.filter { it.matches(Regex("[0-9A-Fa-f]{3}")) }.map { it.uppercase() }, full)
        return null
    }

    fun requestRecord(func: String, state: String, listen: Boolean): String? {
        if (busy || pending != null) return "Busy, try again in a moment"
        if (listen) {
            if (FUNCS[func]?.contains(state) != true) return "Unknown function"
            pending = Op.Record(func, state, true)
            return null
        }
        if (scanned.isEmpty()) return "Scan the modules first (step 1), and wait for it to finish"
        if (scanned.values.all { it.isEmpty() }) return "The last scan found no values in any module. Open Scan details below to see what the car answered"
        if (FUNCS[func]?.contains(state) != true) return "Unknown function"
        pending = Op.Record(func, state, false)
        return null
    }

    fun cancelOp() { cancel = true; pending = null }
    fun clearRecordings(func: String) { recordings.remove(func) }
    fun forget(func: String) { signals.remove(func); live.remove(func); save() }
    fun test(json: String?) { testSignal = json?.let { runCatching { Signal.fromJson(JSONObject(it)) }.getOrNull() }; testValue = null; testRaw = null }
    fun saveSignal(json: String) { val s = Signal.fromJson(JSONObject(json)); signals[s.func] = s; testSignal = null; save() }

    fun info(): String {
        val o = JSONObject()
        o.put("modules", JSONObject(MODULES as Map<*, *>))
        o.put("funcs", JSONObject().apply { FUNCS.forEach { (k, v) -> put(k, JSONArray(v)) } })
        o.put("scanned", JSONObject().apply { scanned.forEach { (k, v) -> put(k, v.size) } })
        o.put("signals", JSONObject().apply { signals.forEach { (k, v) -> put(k, v.describe()) } })
        o.put("recordings", JSONObject().apply { recordings.forEach { (k, v) -> put(k, JSONArray(v.map { it.first })) } })
        o.put("standardCount", STANDARD_RANGES.sumOf { it.count() })
        o.put("report", report)
        return o.toString()
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("busy", busy || pending != null).put("op", opText).put("progress", progress).put("total", total)
        .put("message", message).put("done", done)
        .put("overflow", lastOverflow)
        .put("test", testValue ?: JSONObject.NULL).put("testRaw", testRaw ?: JSONObject.NULL)

    // ---- work, run from the polling loop while connected ----

    /** Runs a waiting scan or recording. Normal polling pauses meanwhile. */
    suspend fun runPending(elm: Elm327) {
        val op = pending ?: return
        pending = null
        busy = true; cancel = false; message = ""; progress = 0; total = 0
        try {
            when (op) {
                is Op.Scan -> scan(elm, op)
                is Op.Record -> if (op.listen) listen(elm, op) else record(elm, op)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = e.message ?: "Failed"
        } finally {
            runCatching { elm.useHeader("7DF") }
            busy = false
            done++
        }
    }

    private suspend fun scan(elm: Elm327, op: Op.Scan) {
        if (!elm.isCan11) { message = "This car doesn't use the kind of network these requests need (11-bit CAN)."; return }
        val dids: List<Int> = if (op.full) (0x0000..0xFFFF).toList() else STANDARD_RANGES.flatMap { it.toList() }
        total = dids.size * op.modules.size
        val notes = mutableListOf<String>()
        val rep = StringBuilder()
        try {
            for (module in op.modules) {
                val label = MODULES[module] ?: module
                opText = "Checking $label"
                val (present, pingRaw) = elm.pingModule(module)
                rep.append("$label ($module): $pingRaw\n")
                if (!present) {
                    notes += "$label: no answer. It may be on Ford's second network (MS-CAN), which needs a dongle with an MS-CAN switch."
                    progress += dids.size
                    continue
                }
                opText = "Scanning $label"
                val found = mutableListOf<Int>()
                var silent = 0; var refused = 0; var shown = 0; var quietRun = 0
                for (did in dids) {
                    if (cancel) { message = "Scan stopped"; return }
                    val (r, _, raw) = elm.probeDid(module, did)
                    quietRun = if (raw.startsWith("(no reply")) quietRun + 1 else 0
                    if (quietRun >= 25) {
                        rep.append("  stopped: 25 requests in a row with no reply\n")
                        notes += "$label: stopped replying after ${found.size} values. Try again, or a better dongle may help."
                        progress += dids.size - (dids.indexOf(did) + 1)
                        break
                    }
                    when (r) {
                        Elm327.Probe.DATA -> found += did
                        Elm327.Probe.REFUSED -> refused++
                        Elm327.Probe.SILENT -> silent++
                    }
                    if (shown < 6 && (r != Elm327.Probe.REFUSED || shown < 3)) {
                        rep.append("  22%04X → %s\n".format(did, raw.replace("\n", " ").trim().take(60).ifEmpty { "(nothing)" }))
                        shown++
                    }
                    progress++
                }
                rep.append("  values: ${found.size}, refused: $refused, no reply: $silent\n")
                scanned[module] = found
                save()
                notes += "$label: ${found.size} values" + if (found.isEmpty()) " (it answered, but had no values in these ranges; try Full scan)" else ""
            }
        } finally {
            report = rep.toString()
            prefs.edit().putString("report", report).apply()
        }
        message = notes.joinToString("\n")
    }

    private suspend fun record(elm: Elm327, op: Op.Record) {
        opText = "Recording ${op.state}"
        val list = scanned.entries.filter { it.value.isNotEmpty() }
        total = list.sumOf { it.value.size }
        val snap = HashMap<String, List<IntArray>>()
        for ((module, dids) in list) {
            for (did in dids) {
                if (cancel) { message = "Recording stopped"; return }
                elm.readDid(module, did)?.let { snap["$module:$did"] = listOf(it) }
                progress++
            }
        }
        recordings.getOrPut(op.func) { mutableListOf() }.add(op.state to snap)
    }

    /** Listens to broadcast messages, one block of 256 IDs at a time, and keeps everything heard. */
    private suspend fun listen(elm: Elm327, op: Op.Record) {
        if (!elm.isCan11) { message = "This car doesn't use the kind of network listening needs (11-bit CAN)."; return }
        opText = "Listening: ${op.state}"
        total = 8
        val snap = HashMap<String, MutableList<IntArray>>()
        var overflow = false
        for (block in 0..7) {
            if (cancel) { message = "Recording stopped"; return }
            val (frames, of) = elm.monitor("${block}XX", 900)
            overflow = overflow || of
            for ((id, data) in frames) snap.getOrPut("CAN:$id") { mutableListOf() }.add(data)
            progress++
        }
        lastOverflow = overflow
        if (snap.isEmpty()) {
            message = "Heard no messages. The dongle may not support listening, or this network is quiet with the ignition off."
            return
        }
        recordings.getOrPut(op.func) { mutableListOf() }.add(op.state to snap)
    }

    /** Reads the candidate being tested and the saved functions. */
    suspend fun pollSignals(elm: Elm327, cycle: Int) {
        testSignal?.let { s ->
            val d = s.read(elm)
            testValue = s.decode(d) ?: if (d == null) "no answer" else "unknown"
            testRaw = d?.getOrNull(s.byte)?.let { "%02X".format(it) }
        }
        if (cycle % 3 != 0) return
        for (s in signals.values.sortedBy { it.module }) {
            val v = s.decode(s.read(elm))
            if (v != null) live[s.func] = v else live.remove(s.func)
        }
    }

    /**
     * Finds a byte, and the bits in it, that stay the same every time a state is recorded and
     * differ between states. Works for both asked values and broadcast messages (where a message
     * is heard many times per recording). Returns up to 8 candidates as JSON, best first.
     */
    fun analyse(func: String): String {
        val recs = recordings[func].orEmpty()
        val states = FUNCS[func] ?: return "[]"
        val byState = states.associateWith { st -> recs.filter { it.first == st }.map { it.second } }
        if (byState.values.any { it.isEmpty() }) return "[]"
        val keys = recs.map { it.second.keys }.reduce { a, b -> a intersect b }
        data class Cand(val sig: Signal, val score: Int)
        val out = mutableListOf<Cand>()
        for (key in keys) {
            val (module, idStr) = key.split(":")
            val id = idStr.toInt()
            val all = recs.flatMap { it.second[key]!! }
            val len = all.minOf { it.size }
            for (b in 0 until len) {
                var common = 0xFF
                val first = HashMap<String, Int>()
                for ((st, snaps) in byState) {
                    val vals = snaps.flatMap { it[key]!! }.map { it[b] }
                    val v0 = vals.first()
                    var changing = 0
                    for (v in vals) changing = changing or (v xor v0)
                    common = common and changing.inv() and 0xFF
                    first[st] = v0
                }
                if (common == 0) continue
                val base = first.values.first() and common
                var mask = 0
                for (v in first.values) mask = mask or ((v and common) xor base)
                if (mask == 0) continue
                val masked = first.mapValues { it.value and mask }
                if (masked.values.toSet().size != states.size) continue
                val repeats = byState.values.minOf { it.size }
                val score = 100 - Integer.bitCount(mask) * 8 + (if (repeats >= 2) 30 else 0) +
                    (if (module == "CAN") minOf(15, all.size / 5) else if (module in listOf("726", "7E1", "760", "720")) 5 else 0)
                out += Cand(Signal(func, module, id, b, mask, masked), score)
            }
        }
        return JSONArray(out.sortedByDescending { it.score }.take(8).map { it.sig.toJson().put("score", it.score) }).toString()
    }

    fun overflowed() = lastOverflow
}
