package com.obdcarinfo.app.obd

import kotlinx.coroutines.delay
import java.io.IOException

/** The dongle didn't finish replying in time (it may still be busy). */
class DongleTimeout(cmd: String) : IOException("Dongle didn't answer \"$cmd\"")

/** Talks the ELM327 AT-command protocol over any transport. */
class Elm327(private val t: ObdTransport) {

    /** True when the car talks CAN (most cars from 2008 on), which changes how some answers are laid out. */
    var isCan = true
        private set

    /** True for 11-bit CAN (ELM protocols 6 and 8), where manufacturer requests below work. */
    var isCan11 = true
        private set

    /** Header (CAN ID) requests currently go to; 7DF = all engine modules (normal OBD). */
    private var header = "7DF"

    /**
     * Points requests at one module, e.g. "7E1" (gearbox) or "726" (body). Also sets the
     * receive filter to that module's reply ID (request ID + 8), or back to normal for 7DF.
     */
    suspend fun useHeader(h: String) {
        val want = h.uppercase()
        if (want == header) return
        command("ATSH$want")
        if (want == "7DF") command("ATCRA") else command("ATCRA" + (want.toInt(16) + 8).toString(16).uppercase())
        header = want
    }

    /** Result of asking a module for one value (mode 22). */
    enum class Probe { DATA, REFUSED, SILENT }

    /** Asks [module] for value [did]; returns the data bytes, or null if there's no such value. */
    suspend fun readDid(module: String, did: Int, timeoutMs: Long = 2500): IntArray? {
        if (!isCan11) return null
        useHeader(module)
        val d = "%04X".format(did)
        val tag = "62$d"
        val m = messages(commandOrNull("22$d", timeoutMs) ?: return null).firstOrNull { it.startsWith(tag) } ?: return null
        val hex = m.substring(tag.length)
        if (hex.length < 2) return null
        return IntArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16) }
    }

    /** Like [readDid] but also tells a refusal ("no such value") apart from no answer, and keeps the raw reply. */
    suspend fun probeDid(module: String, did: Int): Triple<Probe, IntArray?, String> {
        if (!isCan11) return Triple(Probe.SILENT, null, "not CAN 11-bit")
        useHeader(module)
        val d = "%04X".format(did)
        val tag = "62$d"
        val raw = commandOrNull("22$d", 2500) ?: return Triple(Probe.SILENT, null, "(no reply in 2.5 s)")
        val msgs = messages(raw)
        msgs.firstOrNull { it.startsWith(tag) }?.let { m ->
            val hex = m.substring(tag.length)
            if (hex.length >= 2) return Triple(Probe.DATA, IntArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16) }, raw)
        }
        return Triple(if (msgs.any { it.startsWith("7F22") }) Probe.REFUSED else Probe.SILENT, null, raw)
    }

    /** Checks a module is there with "tester present" (3E 00) and a standard ID request. Returns the raw replies. */
    suspend fun pingModule(module: String): Pair<Boolean, String> {
        useHeader(module)
        val a = commandOrNull("3E00", 2500) ?: ""
        val b = commandOrNull("22F190", 2500) ?: ""
        val present = messages(a).any { it.startsWith("7E") || it.startsWith("7F") } ||
            messages(b).any { it.startsWith("62") || it.startsWith("7F") }
        return present to "3E00 → ${a.trim().ifEmpty { "(nothing)" }} | 22F190 → ${b.trim().ifEmpty { "(nothing)" }}".take(200)
    }

    /** Shorter reply timeout while scanning (100 ms); back to the default (200 ms) after. */
    suspend fun fastTimeout(on: Boolean) { command(if (on) "ATST19" else "ATST32") }

    /** Resets and configures the dongle, then wakes the car's ECU. Returns the dongle's ID string. */
    suspend fun initialize(): String {
        drain()
        val id = command("ATZ", 4000) // full reset
        header = "7DF"
        delay(500)
        drain()
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) {
            command(c) // echo off, linefeeds off, spaces off, headers off, adaptive timing, auto protocol
        }
        // The first real request makes the dongle search for the car's protocol; this can take a while.
        val r = command("0100", 15000)
        if (!compact(r).contains("4100")) throw IOException(explain(r))
        val pn = compact(command("ATDPN")).removePrefix("A")
        isCan = pn.firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: true
        isCan11 = pn.firstOrNull()?.let { it == '6' || it == '8' } ?: true
        return id.lines().firstOrNull { it.contains("ELM", ignoreCase = true) }?.trim() ?: "ELM327"
    }

    /** Set of supported mode-01 PIDs, read from the 0100 / 0120 / 0140 bitmasks. */
    suspend fun supportedPids(): Set<Int> {
        val result = mutableSetOf<Int>()
        for (base in listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0)) {
            val d = queryPid(base) ?: break
            if (d.size < 4) break
            for (i in 0 until 32) {
                val byte = d[i / 8]
                val bit = 7 - (i % 8)
                if ((byte shr bit) and 1 == 1) result += base + i + 1
            }
            if ((base + 0x20) !in result) break
        }
        return result
    }

    suspend fun protocolName(): String =
        command("ATDP").lines().lastOrNull { it.isNotBlank() }?.trim()?.removePrefix("AUTO, ") ?: "auto"

    /** Battery voltage measured by the dongle itself (works on every car). */
    suspend fun batteryVoltage(): Float? =
        Regex("""\d+(\.\d+)?""").find(command("ATRV"))?.value?.toFloatOrNull()

    /** Sends a mode-01 request for [pid]; returns the data bytes, or null if the car didn't answer. */
    suspend fun queryPid(pid: Int): IntArray? {
        useHeader("7DF")
        val resp = command("01%02X".format(pid))
        val prefix = "41%02X".format(pid)
        val line = resp.lines().map { compact(it) }.firstOrNull { it.startsWith(prefix) } ?: return null
        val hex = line.substring(prefix.length).filter { it.isDigit() || it in 'A'..'F' }
        if (hex.length < 2) return null
        return IntArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16) }
    }

    /** Manufacturer request (mode 22), e.g. module "7E1" (gearbox) and value "11B3". */
    suspend fun queryMode22(module: String, did: String): IntArray? = readDid(module, did.toInt(16), 1500)

    /** Reads trouble codes: mode "03" (stored, answer 43) or "07" (pending, answer 47). */
    suspend fun readDtcs(mode: String): List<String> {
        useHeader("7DF")
        val tag = if (mode == "03") "43" else "47"
        val out = mutableListOf<String>()
        for (m in messages(command(mode, 6000))) {
            if (!m.startsWith(tag)) continue
            var data = m.substring(2)
            if (isCan) {
                // CAN answers start with the number of codes.
                if (data.length < 2) continue
                val n = data.substring(0, 2).toIntOrNull(16) ?: continue
                data = data.substring(2).take(n * 4)
            }
            var i = 0
            while (i + 4 <= data.length) {
                val chunk = data.substring(i, i + 4)
                if (chunk != "0000") out += decodeDtc(chunk)
                i += 4
            }
        }
        return out.distinct()
    }

    /** Clears stored trouble codes and turns off the check engine light (mode 04). */
    suspend fun clearDtcs() {
        useHeader("7DF")
        command("04", 6000)
    }

    /** Reads the 17-character VIN (mode 09, PID 02). */
    suspend fun readVin(): String? {
        useHeader("7DF")
        val msgs = messages(command("0902", 6000)).filter { it.startsWith("4902") }
        if (msgs.isEmpty()) return null
        val hex = StringBuilder()
        if (isCan) {
            val body = msgs.first().substring(4)
            hex.append(if (body.startsWith("01")) body.substring(2) else body)
        } else {
            msgs.filter { it.length >= 6 }.sortedBy { it.substring(4, 6) }.forEach { hex.append(it.substring(6)) }
        }
        val chars = StringBuilder()
        var i = 0
        while (i + 2 <= hex.length) {
            val c = hex.substring(i, i + 2).toInt(16).toChar()
            if (c.isLetterOrDigit()) chars.append(c)
            i += 2
        }
        val vin = chars.toString().takeLast(17)
        return if (vin.length == 17) vin.uppercase() else null
    }

    /** Sends one command and reads until the '>' prompt. */
    suspend fun command(cmd: String, timeoutMs: Long = 2500): String {
        val out = t.output
        out.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        val input = t.input
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)
        while (true) {
            val available = input.available()
            if (available > 0) {
                val n = input.read(buf, 0, minOf(available, buf.size))
                if (n < 0) throw IOException("Dongle disconnected")
                for (i in 0 until n) {
                    val c = (buf[i].toInt() and 0xFF).toChar()
                    when (c) {
                        '>' -> return sb.toString().replace('\r', '\n').trim()
                        '\u0000' -> Unit // some clones send NUL bytes
                        else -> sb.append(c)
                    }
                }
            } else {
                if (System.currentTimeMillis() > deadline) throw DongleTimeout(cmd)
                delay(5) // also makes the loop cancellable
            }
        }
    }

    /**
     * Listens to the car's own broadcast messages for [ms] milliseconds (ELM "monitor all").
     * [cra] picks which message IDs to hear, e.g. "4XX" = 0x400–0x4FF, or one exact ID like "3B2".
     * Returns the frames heard (ID and data bytes) and whether the dongle's buffer overflowed.
     */
    suspend fun monitor(cra: String, ms: Long, stopAfterFirst: Boolean = false): Pair<List<Pair<Int, IntArray>>, Boolean> {
        command("ATH1")
        command("ATCRA$cra")
        header = "?" // receive filter changed: the next useHeader() sets it again
        drain()
        val frames = ArrayList<Pair<Int, IntArray>>()
        var overflow = false
        val line = StringBuilder()
        fun take() {
            val l = line.toString().uppercase().filterNot { it.isWhitespace() }
            line.setLength(0)
            if (l.isEmpty()) return
            if ("BUFFER" in l || "FULL" in l) { overflow = true; return }
            if (l.length < 5 || !l.all { it.isDigit() || it in 'A'..'F' }) return
            val id = l.substring(0, 3).toInt(16)
            val hex = l.substring(3)
            frames += id to IntArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16) }
        }
        val input = t.input
        t.output.write("ATMA\r".toByteArray(Charsets.US_ASCII)); t.output.flush()
        val end = System.currentTimeMillis() + ms
        val buf = ByteArray(512)
        while (System.currentTimeMillis() < end && !(stopAfterFirst && frames.isNotEmpty())) {
            val n = input.available()
            if (n > 0) {
                val r = input.read(buf, 0, minOf(n, buf.size))
                for (i in 0 until r) {
                    when (val c = (buf[i].toInt() and 0xFF).toChar()) {
                        '\r', '\n' -> take()
                        '>' -> Unit
                        else -> line.append(c)
                    }
                }
            } else delay(5)
        }
        // any key stops monitoring; wait for the prompt
        t.output.write("\r".toByteArray()); t.output.flush()
        val stopBy = System.currentTimeMillis() + 2000
        var prompt = false
        while (!prompt && System.currentTimeMillis() < stopBy) {
            val n = input.available()
            if (n > 0) {
                val r = input.read(buf, 0, minOf(n, buf.size))
                for (i in 0 until r) {
                    when (val c = (buf[i].toInt() and 0xFF).toChar()) {
                        '>' -> prompt = true
                        '\r', '\n' -> take()
                        else -> line.append(c)
                    }
                }
            } else delay(5)
        }
        if (!prompt) resync()
        command("ATH0")
        command("ATCRA")
        return frames to overflow
    }

    /** First broadcast frame with exactly this ID, or null if none arrives within [ms]. */
    suspend fun readFrame(id: Int, ms: Long = 400): IntArray? =
        monitor("%03X".format(id), ms, stopAfterFirst = true).first.firstOrNull { it.first == id }?.second

    /**
     * Like [command], but a slow or missing reply returns null instead of failing. Afterwards it
     * waits for the dongle's prompt so the next request doesn't get this reply.
     */
    suspend fun commandOrNull(cmd: String, timeoutMs: Long): String? = try {
        command(cmd, timeoutMs)
    } catch (e: DongleTimeout) {
        resync()
        null
    }

    private suspend fun resync() {
        val input = t.input
        val deadline = System.currentTimeMillis() + 3000
        // a carriage return makes most dongles stop and print the prompt
        runCatching { t.output.write("\r".toByteArray()); t.output.flush() }
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val c = input.read()
                if (c == '>'.code) { delay(50); drain(); return }
            } else delay(10)
        }
    }

    private fun drain() {
        val input = t.input
        while (input.available() > 0) input.read()
    }

    private fun compact(s: String) = s.uppercase().filterNot { it.isWhitespace() }

    /**
     * Splits an answer into messages. Joins CAN multi-frame lines ("0:", "1:", …)
     * and drops the byte-count line that comes before them.
     */
    private fun messages(resp: String): List<String> {
        val out = mutableListOf<String>()
        var current: StringBuilder? = null
        val frame = Regex("^([0-9A-F]):(.*)$")
        for (raw in resp.uppercase().lines()) {
            val line = raw.filterNot { it.isWhitespace() }
            if (line.isEmpty() || line.startsWith("SEARCHING")) continue
            val m = frame.find(line)
            if (m != null) {
                if (m.groupValues[1] == "0") {
                    current?.let { out += it.toString() }
                    current = StringBuilder()
                }
                val cur = current ?: StringBuilder().also { current = it }
                cur.append(m.groupValues[2])
            } else if (line.length <= 3 && line.all { it.isDigit() || it in 'A'..'F' }) {
                // byte count before a multi-frame answer
            } else {
                current?.let { out += it.toString() }
                current = null
                out += line
            }
        }
        current?.let { out += it.toString() }
        return out.map { msg -> msg.filter { it.isDigit() || it in 'A'..'F' } }
    }

    private fun decodeDtc(chunk: String): String {
        val a = chunk.substring(0, 2).toInt(16)
        val letter = "PCBU"[a shr 6]
        val d1 = (a shr 4) and 3
        return "$letter$d1${chunk[1]}${chunk.substring(2)}"
    }

    private fun explain(r: String): String {
        val c = compact(r)
        return when {
            "UNABLETOCONNECT" in c || "NODATA" in c ->
                "The dongle can't talk to the car. Is the ignition on?"
            "BUSERROR" in c || "CANERROR" in c ->
                "The dongle reports a bus error. Check it's fully plugged in."
            else -> "Unexpected answer from dongle: ${r.take(40)}"
        }
    }
}
