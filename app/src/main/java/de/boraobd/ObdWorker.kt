package de.boraobd

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

enum class Request { READ_DTC, CLEAR_DTC, LIVE_VALUES, READINESS, ADAPTER_CHECK }

data class DtcResult(
    val stored: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val milOn: Boolean? = null,
    val cleared: Boolean = false,
    val error: String? = null,
    /** Engine values at the moment the (first) fault was stored. */
    val freeze: FreezeFrame? = null,
)

interface ObdListener {
    fun onStatus(text: String, connected: Boolean)
    fun onSample(sample: EngineSample)
    fun onDtc(result: DtcResult)
    fun onLiveValues(values: List<LiveValue>?, error: String?)
    fun onReadiness(result: Readiness?, error: String?)
    fun onVehicle(fingerprint: String)
    fun onAdapterCheck(result: AdapterCheck.Result)
    /** The protocol that worked (e.g. "3" or "4/KW0"), to try it first next time. */
    fun onProtocol(protocol: String) {}
}

/** Data source: real adapter or demo. Runs in its own thread. */
abstract class DataSource(name: String) : Thread(name) {
    @Volatile
    var running = true

    /** Only poll the speed (for the 0-100 measurement: more samples per second). */
    @Volatile
    var speedOnly = false

    /** Lambda test: poll only the probe before the catalyst, as fast as possible. */
    @Volatile
    var lambdaTest = false
    protected val requests = ConcurrentLinkedQueue<Request>()

    fun request(r: Request) {
        requests.add(r)
    }

    fun shutdown() {
        running = false
        interrupt()
    }

    /** Last time the worker talked to the adapter (for the watchdog). */
    @Volatile
    var lastActivityMs = System.currentTimeMillis()

    /** Drops a stuck connection, so the worker reconnects. */
    open fun kick(reason: String) {}
}

/** ELM327 over any link (classic Bluetooth, WLAN or Bluetooth LE). */
class ElmSource(
    private val describe: String,
    private val open: () -> ElmLink,
    private val listener: ObdListener,
    private val log: DiagLog,
    private val savedProtocol: String? = null,
) : DataSource("obd-elm") {

    companion object {
        private val NAMES = mapOf(
            "0" to "automatisch", "3" to "ISO 9141-2", "4" to "KWP2000 (5 Baud)", "5" to "KWP2000 (schnell)",
            "6" to "CAN 11 Bit", "8" to "CAN 29 Bit",
        )

        /** Order of attempts: the one that worked last time, auto, then the K-line protocols. */
        fun attempts(saved: String?): List<String> {
            val base = listOf("0", "3", "4", "5", "3/KW0", "4/KW0", "5/KW0", "6", "8")
            return if (saved != null && saved in base) listOf(saved) + (base - saved) else base
        }

        fun label(p: String) = (NAMES[p.substringBefore('/')] ?: p) + if (p.endsWith("/KW0")) " ohne Keyword-Prüfung" else ""
    }

    /** Tries the protocols one after another until the engine ECU answers 0100. */
    private fun findEcu(): IntArray {
        // After an app restart the ECU may still hold the old K-line session for a few
        // seconds: the known protocol is tried a second time after a short wait before
        // going through all the others.
        val list = attempts(savedProtocol).toMutableList()
        savedProtocol?.takeIf { it != "0" && list.firstOrNull() == it }?.let { list.add(1, "$it#retry") }
        for (entry in list) {
            if (!running) throw InterruptedException()
            val p = entry.substringBefore('#')
            if (entry.endsWith("#retry")) {
                log.add("Bekanntes Protokoll ${label(p)} in 3 s noch einmal")
                Thread.sleep(3000)
            }
            listener.onStatus("Suche Motorsteuergerät: ${label(p)} …", false)
            try {
                command("ATPC")
            } catch (_: IOException) {
            }
            command(if (p.endsWith("/KW0")) "ATKW0" else "ATKW1")
            command("ATSP" + p.substringBefore('/'))
            val reply = try {
                command("0100", if (p == "0") 20000 else 12000)
            } catch (e: IOException) {
                log.add("0100 mit ${label(p)}: ${e.message}")
                continue
            }
            val bitmap = Elm.parsePidReply(reply, Pid.SUPPORTED_01_20)
            if (bitmap != null) {
                activeProtocol = p
                log.add("Steuergerät antwortet mit Protokoll ${label(p)}")
                listener.onProtocol(p)
                return bitmap
            }
            log.add("Keine Antwort mit ${label(p)}: ${DiagLog.clean(reply)}")
        }
        throw IOException("Motorsteuergerät antwortet nicht – Zündung an (besser Motor laufen lassen)?")
    }

    @Volatile
    private var socket: ElmLink? = null

    override fun kick(reason: String) {
        log.add("Wächter: $reason – Verbindung wird neu aufgebaut")
        // Closing the link from here also unblocks a write or connect that never returns
        closeSocket()
    }

    override fun run() {
        log.add("Start, Adapter $describe")
        var failures = 0
        var lastError = ""
        while (running) {
            val sessionStart = System.currentTimeMillis()
            lastActivityMs = System.currentTimeMillis()
            try {
                session()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (!running) break
                log.add("FEHLER: ${e.javaClass.simpleName}: ${e.message} / ${e.cause?.message ?: ""}")
                // A session that ran for a while was a real connection: start counting afresh.
                if (System.currentTimeMillis() - sessionStart > 60_000) failures = 0
                failures++
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                closeSocket()
            }
            // Right after "ignition on" the adapter needs a few seconds: try quickly at first,
            // then calm down so a parked car does not keep Bluetooth busy.
            val waitMs = when {
                failures <= 20 -> 2000L
                failures <= 60 -> 5000L
                else -> 15000L
            }
            if (failures > 0) listener.onStatus("$lastError – neuer Versuch in ${waitMs / 1000} s", false)
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                break
            }
        }
        closeSocket()
        log.add("Verbindung beendet")
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    private fun command(cmd: String, timeoutMs: Long = 4000): String {
        val s = socket ?: throw IOException("Nicht verbunden")
        lastActivityMs = System.currentTimeMillis()
        val input = s.inputStream
        val output = s.outputStream
        while (input.available() > 0) input.read()
        log.add("→ $cmd")
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw IOException("Verbindung getrennt")
                if (c == '>'.code) break
                sb.append(c.toChar())
            } else {
                if (System.currentTimeMillis() > deadline) {
                    log.add("← (Zeitüberschreitung) $sb")
                    throw IOException("Keine Antwort auf $cmd")
                }
                Thread.sleep(5)
            }
        }
        log.add("← $sb")
        lastActivityMs = System.currentTimeMillis()
        return sb.toString()
    }

    private var reinitCount = 0

    /**
     * Closes the protocol and sends 0100 again, which makes the ELM327 do a fresh bus init
     * (about 3 s on ISO 9141). False when the ECU still stays silent (ignition off?); the caller
     * then tries again on a later round.
     */
    @Volatile
    private var activeProtocol: String? = null

    private fun ecuAnswered(reply: String) = Elm.parsePidReply(reply, Pid.SUPPORTED_01_20) != null

    private fun reinitEcu(): Boolean {
        reinitCount++
        log.add("Steuergerät antwortet nicht mehr (NO DATA) – Bus wird neu initialisiert (Versuch $reinitCount)")
        listener.onStatus("Steuergerät antwortet nicht – Verbindung wird erneuert …", false)
        // Quick way: close the protocol, the next request does a fresh bus init.
        try {
            command("ATPC")
        } catch (_: IOException) {
        }
        var reply = command("0100", 12000)
        // The Ricokey clone ignores ATPC: then 0100 answers NO DATA at once, without "BUS INIT".
        // A full adapter reset does force the bus init (seen in every fresh connect).
        if (!ecuAnswered(reply) && !reply.contains("BUS INIT")) {
            log.add("Adapter hat den Bus nicht neu aufgebaut – Adapter wird zurückgesetzt")
            command("ATZ", 5000)
            Thread.sleep(500)
            for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) command(c)
            val p = activeProtocol ?: "3"
            command(if (p.endsWith("/KW0")) "ATKW0" else "ATKW1")
            command("ATSP" + p.substringBefore('/'))
            reply = command("0100", 12000)
        }
        return if (ecuAnswered(reply)) {
            log.add("Steuergerät wieder verbunden")
            reinitCount = 0
            true
        } else {
            log.add("Neuinitialisierung ohne Antwort: ${DiagLog.clean(reply)}")
            // Engine stopped or ignition off: don't hammer the bus every 3 s, after 5 tries every 15 s
            val until = System.currentTimeMillis() + if (reinitCount > 5) 15000 else 2000
            while (running && System.currentTimeMillis() < until) Thread.sleep(250)
            false
        }
    }

    private fun isError(raw: String) =
        raw.contains("UNABLE") || raw.contains("ERROR") || raw.contains("STOPPED") || raw.contains("?")

    private fun readDtc(supported: Set<Int>, cleared: Boolean): DtcResult {
        val raw03 = command("03", 10000)
        if (isError(raw03)) return DtcResult(error = "Fehlerspeicher nicht lesbar: ${raw03.trim()}")
        val stored = Elm.parseDtcReply(raw03, 0x43)
        val pending = try {
            Elm.parseDtcReply(command("07", 6000), 0x47)
        } catch (e: IOException) {
            emptyList()
        }
        val mil = if (Pid.MONITOR_STATUS in supported) {
            Elm.parsePidReply(command("0101"), Pid.MONITOR_STATUS)?.let { Elm.parseMil(it)?.first }
        } else null
        val freeze = if (stored.isNotEmpty()) {
            try {
                readFreezeFrame(supported)
            } catch (e: IOException) {
                log.add("Freeze Frame nicht lesbar: ${e.message}")
                null
            }
        } else null
        return DtcResult(stored, pending, mil, cleared, freeze = freeze)
    }

    /** Mode 02, frame 0: the values stored together with the fault. */
    private fun readFreezeFrame(supported: Set<Int>): FreezeFrame? {
        val dtc = FreezeFrames.dtc(FreezeFrames.parse(command("020200", 6000), 0x02)) ?: return null
        val values = ArrayList<LiveValue>()
        for (pid in FreezeFrames.PIDS.filter { it in supported }) {
            val data = FreezeFrames.parse(command("02" + Pid.hex(pid) + "00"), pid) ?: continue
            values.add(LiveValue(pid, PidCatalog.name(pid), PidCatalog.format(pid, data)))
        }
        return FreezeFrame(dtc, values)
    }

    /** Which ELM327 commands the adapter really knows, and how fast it answers. */
    private fun adapterCheck(): AdapterCheck.Result {
        val ati = try { command("ATI") } catch (e: IOException) { "" }
        val answers = LinkedHashMap<String, String>()
        for (c in AdapterCheck.COMMANDS.keys) {
            answers[c] = try { command(c, 3000) } catch (e: IOException) { "?" }
        }
        val t0 = System.nanoTime()
        var ok = 0
        repeat(10) { if (Elm.parsePidReply(command("010C"), Pid.RPM) != null) ok++ }
        val s = (System.nanoTime() - t0) / 1e9
        return AdapterCheck.evaluate(ati, answers, if (ok > 0) ok / s else null)
    }

    /** Supported PIDs 01-60 (follows the 0120 / 0140 chain). */
    private fun allSupported(first: Set<Int>): Set<Int> {
        val all = HashSet(first)
        var base = 0x20
        while (base in all && base < 0x60) {
            val data = Elm.parsePidReply(command("01" + Pid.hex(base)), base) ?: break
            Elm.parseSupported(data).forEach { all.add(it + base) }
            base += 0x20
        }
        return all
    }

    private fun readLiveValues(supported: Set<Int>): List<LiveValue> {
        val result = ArrayList<LiveValue>()
        for (pid in allSupported(supported).filter { PidCatalog.isValue(it) }.sorted()) {
            val data = Elm.parsePidReply(command("01" + Pid.hex(pid)), pid) ?: continue
            result.add(LiveValue(pid, PidCatalog.name(pid), PidCatalog.format(pid, data)))
        }
        return result
    }

    private fun handleRequests(supported: Set<Int>) {
        while (true) {
            val r = requests.poll() ?: return
            log.add("Anfrage: $r")
            when (r) {
                Request.READ_DTC -> listener.onDtc(readDtc(supported, cleared = false))
                Request.CLEAR_DTC -> {
                    val raw = command("04", 10000)
                    if (raw.replace(" ", "").contains("44")) {
                        listener.onDtc(readDtc(supported, cleared = true))
                    } else {
                        listener.onDtc(DtcResult(error = "Löschen abgelehnt (Motor aus, Zündung an?): ${raw.trim()}"))
                    }
                }
                Request.LIVE_VALUES -> listener.onLiveValues(readLiveValues(supported), null)
                Request.READINESS -> {
                    val data = Elm.parsePidReply(command("0101"), Pid.MONITOR_STATUS)
                    val r2 = data?.let { ReadinessDecoder.decode(it) }
                    if (r2 == null) listener.onReadiness(null, "Steuergerät liefert keine Prüfbereitschaft")
                    else listener.onReadiness(r2, null)
                }
                Request.ADAPTER_CHECK -> listener.onAdapterCheck(adapterCheck())
            }
        }
    }

    private fun session() {
        listener.onStatus("Verbinde mit Adapter …", false)
        socket = open()

        listener.onStatus("Adapter verbunden, initialisiere …", false)
        val id = command("ATZ", 5000)
        Thread.sleep(500)
        log.add("Adapter meldet: ${DiagLog.clean(id)}")
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) command(c)
        val bitmap = findEcu()
        val supported = Elm.parseSupported(bitmap)
        try {
            log.add("Protokoll: ${DiagLog.clean(command("ATDP"))}")
        } catch (_: IOException) {
        }
        log.add("Unterstützte PIDs: " + supported.sorted().joinToString(" ") { Pid.hex(it) })

        val vin = try {
            Vin.parse(command("0902", 6000))
        } catch (e: IOException) {
            null
        }
        log.add("Fahrgestellnummer: ${vin ?: "nicht verfügbar"}")
        listener.onVehicle(Vin.fingerprint(vin, bitmap))

        val airPid = when {
            Pid.MAF in supported -> Pid.MAF
            Pid.MAP in supported -> Pid.MAP
            else -> throw IOException("Auto liefert weder Luftmasse noch Saugrohrdruck")
        }
        val fast = listOf(Pid.RPM, airPid, Pid.SPEED).filter { it in supported }
        val o2Pid = (0x14..0x1B).firstOrNull { it in supported }
        val slow = listOf(Pid.IAT, Pid.STFT, Pid.LTFT, Pid.FUEL_STATUS, Pid.COOLANT, Pid.THROTTLE)
            .filter { it in supported }

        listener.onStatus(
            "Verbunden · Methode: " + if (airPid == Pid.MAF) "Luftmasse (MAF)" else "Saugrohrdruck (MAP)",
            true,
        )
        reinitCount = 0

        val values = HashMap<Int, Double>()
        var voltage: Double? = null
        var mil: Pair<Boolean, Int>? = null
        var cycle = 0
        var failures = 0
        var deadRounds = 0
        var milTried = false
        val connectedText = "Verbunden · Methode: " + if (airPid == Pid.MAF) "Luftmasse (MAF)" else "Saugrohrdruck (MAP)"
        while (running) {
            handleRequests(supported)
            // 0-100 mode: speed as often as possible, rpm and air (pressure or MAF) every 3rd round so
            // consumption and the trip don't run on stale values.
            val focus = lambdaTest && o2Pid != null
            val pids = when {
                focus -> if (cycle % 4 == 0) arrayListOf(o2Pid!!, Pid.RPM) else arrayListOf(o2Pid!!)
                speedOnly && cycle % 3 != 0 -> arrayListOf(Pid.SPEED)
                speedOnly -> ArrayList(fast)
                // Normal driving: every request takes about 0.21 s on the K-line, so a round is kept
                // to three requests. Air (pressure or MAF) and rpm, which make up consumption, come
                // every round; speed and the slow values (temperatures, trims) take turns.
                else -> ArrayList(fast.filter { it != Pid.SPEED }).also { r ->
                    val speedTurn = slow.isEmpty() || cycle % 2 == 0
                    if (speedTurn) {
                        if (Pid.SPEED in fast) r.add(Pid.SPEED)
                    } else {
                        r.add(slow[(cycle / 2) % slow.size])
                    }
                }
            }
            var o2: Double? = null
            var answered = 0
            var noData = 0
            var silentStreak = 0
            for (pid in pids) {
                // Two NO DATA in a row: the ECU has dropped the session, don't waste the rest of the round
                if (silentStreak >= 2) break
                val raw = command("01" + Pid.hex(pid))
                val data = Elm.parsePidReply(raw, pid)
                val v = data?.let { if (pid == o2Pid) it.firstOrNull()?.div(200.0) else Elm.decode(pid, it) }
                if (v != null) {
                    if (pid == o2Pid) o2 = v else values[pid] = v
                    failures = 0
                    answered++
                    silentStreak = 0
                } else if (isError(raw)) {
                    failures++
                } else if (raw.contains("NO DATA")) {
                    noData++
                    silentStreak++
                }
            }
            if (failures > 6) throw IOException("Verbindung zum Steuergerät verloren")
            // K-line (ISO 9141) ECUs sometimes drop the session mid-drive: from then on every request
            // gets NO DATA and cheap ELM327 clones never re-initialise by themselves. Two silent rounds
            // in a row: forget the stale values (else the screen freezes on them) and wake the bus again.
            if (silentStreak >= 2) deadRounds = 2
            else if (answered == 0 && noData > 0) deadRounds++ else if (answered > 0) deadRounds = 0
            if (deadRounds >= 2) {
                values.clear()
                o2 = null
                if (reinitEcu()) {
                    deadRounds = 0
                    listener.onStatus(connectedText, true)
                }
            }
            if (!speedOnly && !focus) {
                // Engine off or cranking: voltage every round, so rest voltage and the
                // cranking dip are caught; otherwise every 15th round.
                val engineOff = (values[Pid.RPM] ?: 0.0) < 300
                if (cycle % 15 == 0 || engineOff) voltage = Elm.parseVoltage(command("ATRV")) ?: voltage
                // Mode 01 PID 01 (warning lamp) made the Bora's K-line ECU drop the session in 3 of 22
                // requests while driving. So only ask right after connecting and while the engine is off.
                if (Pid.MONITOR_STATUS in supported && deadRounds == 0 && (!milTried || (engineOff && cycle % 40 == 0))) {
                    milTried = true
                    Elm.parsePidReply(command("0101"), Pid.MONITOR_STATUS)?.let { mil = Elm.parseMil(it) }
                }
            }
            cycle++

            listener.onSample(
                EngineSample(
                    rpm = values[Pid.RPM],
                    speedKmh = values[Pid.SPEED],
                    mapKpa = values[Pid.MAP],
                    iatC = values[Pid.IAT],
                    mafGs = values[Pid.MAF],
                    stftPct = values[Pid.STFT],
                    ltftPct = values[Pid.LTFT],
                    fuelStatus = values[Pid.FUEL_STATUS]?.toInt(),
                    throttlePct = values[Pid.THROTTLE],
                    coolantC = values[Pid.COOLANT],
                    voltage = voltage,
                    milOn = mil?.first,
                    dtcCount = mil?.second,
                    o2Volts = o2,
                ),
            )
        }
    }
}

/** Demo without car: simulated drive (accelerate, cruise, overrun, idle). */
class DemoSource(private val listener: ObdListener, private val log: DiagLog) : DataSource("obd-demo") {
    private var demoCodes = listOf("P0171", "P0420")

    override fun run() {
        log.add("Demo gestartet")
        listener.onStatus("Demo-Modus (simulierte Fahrt, wird nicht gespeichert)", true)
        var t = 0.0
        while (running) {
            while (true) {
                when (requests.poll() ?: break) {
                    Request.READ_DTC -> listener.onDtc(
                        DtcResult(
                            demoCodes, emptyList(), demoCodes.isNotEmpty(),
                            freeze = if (demoCodes.isEmpty()) null else FreezeFrame(
                                demoCodes.first(),
                                listOf(
                                    LiveValue(0x05, PidCatalog.name(0x05), "86 °C"),
                                    LiveValue(0x0C, PidCatalog.name(0x0C), "2350 U/min"),
                                    LiveValue(0x0D, PidCatalog.name(0x0D), "74 km/h"),
                                    LiveValue(0x0B, PidCatalog.name(0x0B), "38 kPa"),
                                    LiveValue(0x07, PidCatalog.name(0x07), "18,0 %"),
                                ),
                            ),
                        ),
                    )
                    Request.ADAPTER_CHECK -> listener.onAdapterCheck(
                        AdapterCheck.evaluate(
                            "ELM327 v1.5 (Demo)",
                            mapOf("AT@1" to "OBDII to RS232 Interpreter", "ATDPN" to "A5", "ATRV" to "12.4V",
                                "ATPPS" to "00:FF F ...", "ATKW" to "1:8F 2:6B", "ATIGN" to "?", "ATRD" to "?"),
                            3.4,
                        ),
                    )
                    Request.CLEAR_DTC -> {
                        demoCodes = emptyList()
                        listener.onDtc(DtcResult(cleared = true, milOn = false))
                    }
                    Request.LIVE_VALUES -> listener.onLiveValues(
                        listOf(
                            LiveValue(0x04, PidCatalog.name(0x04), "38 %"),
                            LiveValue(0x05, PidCatalog.name(0x05), "88 °C"),
                            LiveValue(0x0B, PidCatalog.name(0x0B), "47 kPa"),
                            LiveValue(0x0C, PidCatalog.name(0x0C), "2650 U/min"),
                            LiveValue(0x0E, PidCatalog.name(0x0E), "24,5 ° v. OT"),
                            LiveValue(0x14, PidCatalog.name(0x14), "0,450 V · 1,6 %"),
                            LiveValue(0x15, PidCatalog.name(0x15), "0,720 V"),
                            LiveValue(0x1C, PidCatalog.name(0x1C), "EOBD (Europa)"),
                        ),
                        null,
                    )
                    Request.READINESS -> listener.onReadiness(
                        ReadinessDecoder.decode(intArrayOf(if (demoCodes.isEmpty()) 0x00 else 0x82, 0x07, 0x65, 0x01)),
                        null,
                    )
                }
            }
            val phase = t % 60
            val speed: Double
            val map: Double
            var fuelStatus = 2
            when {
                phase < 12 -> { speed = phase * 7.5; map = 85.0 }        // accelerate (0-90 in 12 s)
                phase < 37 -> { speed = 90.0; map = 47.0 }               // cruise in 5th gear
                phase < 47 -> { speed = 90 - (phase - 37) * 8; map = 22.0; fuelStatus = 4 } // overrun
                else -> { speed = 0.0; map = 30.0 }                       // idle
            }
            val sample = if (lambdaTest) {
                // standing at 2500 rpm, healthy probe swinging about 0.8 times per second
                EngineSample(
                    rpm = 2500.0, speedKmh = 0.0, mapKpa = 32.0, iatC = 28.0, coolantC = 90.0, voltage = 14.1,
                    o2Volts = 0.45 + 0.38 * kotlin.math.sin(2 * Math.PI * 0.8 * t),
                )
            } else {
                EngineSample(
                    rpm = demoRpm(speed), speedKmh = speed, mapKpa = map, iatC = 28.0,
                    stftPct = 1.5, ltftPct = 2.3, fuelStatus = fuelStatus,
                    coolantC = minOf(90.0, 40 + t), voltage = if (speed > 0 || phase >= 47) 14.1 else 12.5,
                    milOn = demoCodes.isNotEmpty(), dtcCount = demoCodes.size,
                )
            }
            listener.onSample(sample)
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                break
            }
            t += 0.25
        }
        log.add("Demo beendet")
    }
}
