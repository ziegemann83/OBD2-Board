package de.boraobd

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Ring buffer of the adapter communication, for troubleshooting. Thread-safe. */
class DiagLog(private val maxLines: Int = 5000) {
    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY)
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.GERMANY)
    private var file: java.io.File? = null
    private var writer: java.io.Writer? = null
    private var unflushed = 0
    private var lastFlushMs = 0L

    /**
     * Also appends every line to [f], so the log survives the OttoScreen losing power.
     * When the file grows over [maxBytes] it is moved to "<name>.1" and a new one is started.
     */
    @Synchronized
    fun attach(f: java.io.File, maxBytes: Long = 1_500_000) {
        try {
            if (f.exists() && f.length() > maxBytes) {
                val old = java.io.File(f.path + ".1")
                old.delete()
                f.renameTo(old)
            }
            file = f
            writer = java.io.BufferedWriter(java.io.FileWriter(f, true))
        } catch (e: Exception) {
            writer = null
        }
    }

    @Synchronized
    fun add(message: String, nowMs: Long = System.currentTimeMillis()) {
        val text = clean(message)
        lines.addLast(time.format(Date(nowMs)) + "  " + text)
        while (lines.size > maxLines) lines.removeFirst()
        writer?.let {
            try {
                it.write(stamp.format(Date(nowMs)) + "  " + text + "\n")
                // Flush often: the OttoScreen may lose power at any moment
                if (++unflushed >= 20 || nowMs - lastFlushMs > 3000) flush()
            } catch (e: Exception) {
                writer = null
            }
        }
    }

    /** Writes buffered lines to the file. Returns the file, or null if none is attached. */
    @Synchronized
    fun flush(): java.io.File? {
        try {
            writer?.flush()
        } catch (e: Exception) {
        }
        unflushed = 0
        lastFlushMs = System.currentTimeMillis()
        return file
    }

    @Synchronized
    fun snapshot(last: Int = maxLines): List<String> = lines.toList().takeLast(last)

    @Synchronized
    fun clear() = lines.clear()

    companion object {
        /** Makes line breaks of adapter replies visible on one line. */
        fun clean(raw: String) = raw.trim().replace("\r\n", "⏎").replace('\r', '⏎').replace('\n', '⏎')
    }
}

// ---------- AU / readiness ----------

data class ReadinessItem(val name: String, val supported: Boolean, val complete: Boolean)

data class Readiness(val milOn: Boolean, val dtcCount: Int, val diesel: Boolean, val items: List<ReadinessItem>) {
    val incomplete: List<ReadinessItem>
        get() = items.filter { it.supported && !it.complete }
    val ready: Boolean
        get() = incomplete.isEmpty()
}

object ReadinessDecoder {
    private val CONTINUOUS = listOf("Zündaussetzer", "Kraftstoffsystem", "Bauteile (umfassend)")
    private val SPARK = listOf(
        "Katalysator", "Kat-Heizung", "Tankentlüftung", "Sekundärluft",
        "Klimaanlage", "Lambdasonden", "Lambdasonden-Heizung", "Abgasrückführung",
    )

    /** PID 0101, 4 data bytes A B C D. */
    fun decode(d: IntArray): Readiness? {
        if (d.size < 4) return null
        val (a, b, c, e) = listOf(d[0], d[1], d[2], d[3])
        val items = ArrayList<ReadinessItem>()
        for (i in 0..2) {
            val supported = (b shr i) and 1 == 1
            val incomplete = (b shr (i + 4)) and 1 == 1
            items.add(ReadinessItem(CONTINUOUS[i], supported, supported && !incomplete))
        }
        val diesel = (b shr 3) and 1 == 1
        if (!diesel) {
            for (i in 0..7) {
                val supported = (c shr i) and 1 == 1
                val incomplete = (e shr i) and 1 == 1
                items.add(ReadinessItem(SPARK[i], supported, supported && !incomplete))
            }
        }
        return Readiness(a and 0x80 != 0, a and 0x7F, diesel, items)
    }
}

// ---------- Vehicle identification ----------

object Vin {
    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F'

    /** Reply to 0902 (K-line or CAN) -> 17-character VIN, or null. */
    fun parse(raw: String): String? {
        val sb = StringBuilder()
        for (line in raw.split('\r', '\n')) {
            var l = line.trim().uppercase()
            if (l.contains(':')) l = l.substringAfter(':')
            l = l.replace(" ", "")
            if (l.isEmpty() || l.length % 2 != 0 || !l.all { isHex(it) }) continue
            var bytes = (0 until l.length / 2).map { l.substring(it * 2, it * 2 + 2).toInt(16) }
            if (bytes.size >= 3 && bytes[0] == 0x49 && bytes[1] == 0x02) bytes = bytes.drop(3)
            for (b in bytes) if (b in 0x30..0x39 || b in 0x41..0x5A) sb.append(b.toChar())
        }
        return Regex("[A-HJ-NPR-Z0-9]{17}").find(sb.toString())?.value
    }

    fun fingerprint(vin: String?, supportedBitmap: IntArray): String =
        if (vin != null) "VIN:$vin" else "ECU:" + supportedBitmap.joinToString("") { "%02X".format(it) }
}

// ---------- Live values ----------

data class LiveValue(val pid: Int, val name: String, val value: String)

object PidCatalog {
    private fun f(v: Double, unit: String, digits: Int = 0) =
        (String.format(Locale.GERMANY, "%.${digits}f", v) + " " + unit).trim()

    private fun ab(d: IntArray) = d[0] * 256.0 + d[1]

    private fun fuelStatus(a: Int) = when (a) {
        1 -> "offen (Motor kalt)"
        2 -> "geschlossen (Lambdaregelung)"
        4 -> "offen (Last / Schub)"
        8 -> "offen (Fehler)"
        16 -> "geschlossen, Fehler an Sonde"
        else -> "Code $a"
    }

    private fun standard(a: Int) = when (a) {
        1 -> "OBD-II (CARB)"
        2 -> "OBD (EPA)"
        3 -> "OBD und OBD-II"
        6 -> "EOBD (Europa)"
        7 -> "EOBD und OBD-II"
        9 -> "EOBD, OBD und OBD-II"
        13 -> "JOBD"
        else -> "Code $a"
    }

    fun name(pid: Int): String = when (pid) {
        0x03 -> "Kraftstoffsystem"
        0x04 -> "Motorlast (berechnet)"
        0x05 -> "Kühlmitteltemperatur"
        0x06 -> "Gemischkorrektur kurz"
        0x07 -> "Gemischkorrektur lang"
        0x0B -> "Saugrohrdruck"
        0x0C -> "Drehzahl"
        0x0D -> "Geschwindigkeit"
        0x0E -> "Zündzeitpunkt"
        0x0F -> "Ansauglufttemperatur"
        0x10 -> "Luftmasse"
        0x11 -> "Drosselklappe"
        0x13 -> "Lambdasonden vorhanden"
        in 0x14..0x1B -> "Lambdasonde B${(pid - 0x14) / 4 + 1}S${(pid - 0x14) % 4 + 1}"
        0x1C -> "OBD-Norm"
        0x1F -> "Laufzeit seit Start"
        0x21 -> "Strecke mit Fehlerlampe"
        0x2F -> "Tankfüllstand"
        0x30 -> "Warmläufe seit Löschen"
        0x31 -> "Strecke seit Löschen"
        0x33 -> "Luftdruck"
        0x42 -> "Steuergeräte-Spannung"
        0x43 -> "Absolute Last"
        0x44 -> "Lambda-Sollwert"
        0x45 -> "Drosselklappe relativ"
        0x46 -> "Außentemperatur"
        else -> "PID %02X".format(pid)
    }

    fun format(pid: Int, d: IntArray): String = try {
        when (pid) {
            0x03 -> fuelStatus(d[0])
            0x04, 0x11, 0x2F, 0x45 -> f(d[0] * 100 / 255.0, "%")
            0x05, 0x0F, 0x46 -> f(d[0] - 40.0, "°C")
            0x06, 0x07 -> f((d[0] - 128) * 100 / 128.0, "%", 1)
            0x0B, 0x33 -> f(d[0].toDouble(), "kPa")
            0x0C -> f(ab(d) / 4, "U/min")
            0x0D -> f(d[0].toDouble(), "km/h")
            0x0E -> f(d[0] / 2.0 - 64, "° v. OT", 1)
            0x10 -> f(ab(d) / 100, "g/s", 2)
            0x13 -> (0..7).filter { (d[0] shr it) and 1 == 1 }.joinToString(" ") { "B${it / 4 + 1}S${it % 4 + 1}" }
            in 0x14..0x1B -> f(d[0] / 200.0, "V", 3) + if (d.size > 1 && d[1] != 0xFF) " · " + f((d[1] - 128) * 100 / 128.0, "%", 1) else ""
            0x1C -> standard(d[0])
            0x1F -> f(ab(d), "s")
            0x21, 0x31 -> f(ab(d), "km")
            0x30 -> d[0].toString()
            0x42 -> f(ab(d) / 1000, "V", 2)
            0x43 -> f(ab(d) * 100 / 255, "%")
            0x44 -> f(ab(d) * 2 / 65536, "", 3)
            else -> d.joinToString(" ") { "%02X".format(it) }
        }
    } catch (e: IndexOutOfBoundsException) {
        d.joinToString(" ") { "%02X".format(it) }
    }

    /** PIDs that are not values (support bitmaps, monitor status). */
    fun isValue(pid: Int) = pid % 0x20 != 0 && pid != 0x01 && pid != 0x41
}

// ---------- Maintenance ----------

data class MaintItem(val id: String, val name: String, var intervalKm: Int, var lastDoneKm: Double? = null)

class Maintenance(val items: List<MaintItem>) {
    fun remainingKm(item: MaintItem, odometer: Double): Double? =
        item.lastDoneKm?.let { it + item.intervalKm - odometer }

    /** Items due within [warnBeforeKm] or overdue, most urgent first. */
    fun due(odometer: Double, warnBeforeKm: Double = 500.0): List<Pair<MaintItem, Double>> =
        items.mapNotNull { item -> remainingKm(item, odometer)?.takeIf { it <= warnBeforeKm }?.let { item to it } }
            .sortedBy { it.second }

    fun serialize(): String = items.joinToString(";") { "${it.id},${it.intervalKm},${it.lastDoneKm ?: ""}" }

    companion object {
        fun defaults() = listOf(
            MaintItem("oil", "Ölwechsel", 15000),
            MaintItem("spark", "Zündkerzen", 60000),
            MaintItem("air", "Luftfilter", 60000),
            MaintItem("belt", "Zahnriemen", 90000),
        )

        fun deserialize(s: String?): Maintenance {
            val items = defaults()
            s?.split(';')?.forEach { e ->
                val p = e.split(',')
                if (p.size == 3) {
                    items.find { it.id == p[0] }?.let { item ->
                        p[1].toIntOrNull()?.let { item.intervalKm = it }
                        item.lastDoneKm = p[2].toDoubleOrNull()
                    }
                }
            }
            return Maintenance(items)
        }
    }
}

// ---------- 0-100 km/h ----------

class AccelTimer(private val targetKmh: Double = 100.0) {
    enum class State { WAIT_STOP, READY, RUNNING, DONE }

    var state = State.WAIT_STOP
        private set
    var resultS: Double? = null
        private set
    private var lastT = 0L
    private var lastV = 0.0
    private var startT = 0.0

    /** Feed speed samples. Returns true when the state changed. */
    fun onSpeed(tMs: Long, v: Double): Boolean {
        val before = state
        when (state) {
            State.WAIT_STOP -> if (v < 1) state = State.READY
            State.READY -> if (v >= 1) {
                startT = (lastT + tMs) / 2.0 // start lies between the last standstill and the first moving sample
                state = State.RUNNING
            }
            State.RUNNING -> when {
                v < 1 -> state = State.READY
                v >= targetKmh -> {
                    val frac = if (v > lastV) (targetKmh - lastV) / (v - lastV) else 1.0
                    resultS = (lastT + (tMs - lastT) * frac - startT) / 1000.0
                    state = State.DONE
                }
            }
            State.DONE -> {}
        }
        lastT = tMs
        lastV = v
        return state != before
    }
}

// ---------- Statistics ----------

data class MonthStat(val label: String, val km: Double, val liters: Double, val cost: Double) {
    val avgPer100: Double?
        get() = if (km < 0.5) null else liters / km * 100.0
}

object MonthlyStats {
    private val NAMES = listOf("Jan", "Feb", "Mär", "Apr", "Mai", "Jun", "Jul", "Aug", "Sep", "Okt", "Nov", "Dez")

    fun last(records: List<TripRecord>, nowMs: Long, months: Int = 6): List<MonthStat> {
        val result = ArrayList<MonthStat>()
        for (i in months - 1 downTo 0) {
            val c = Calendar.getInstance(Locale.GERMANY).apply {
                timeInMillis = TripStats.startOfMonth(nowMs)
                add(Calendar.MONTH, -i)
            }
            val start = c.timeInMillis
            val label = NAMES[c.get(Calendar.MONTH)]
            c.add(Calendar.MONTH, 1)
            val end = c.timeInMillis
            val r = records.filter { it.startMs in start until end }
            result.add(MonthStat(label, r.sumOf { it.km }, r.sumOf { it.liters }, r.sumOf { it.cost }))
        }
        return result
    }
}

/** Own price queries per hour of day, to find the cheapest time to fill up. */
class HourlyPrices {
    private val sum = DoubleArray(24)
    private val count = IntArray(24)

    fun add(hour: Int, price: Double) {
        if (hour !in 0..23) return
        sum[hour] += price
        count[hour]++
    }

    /** (hour, average) for hours with at least [minSamples] queries, cheapest first. */
    fun ranking(minSamples: Int = 2): List<Pair<Int, Double>> =
        (0..23).filter { count[it] >= minSamples }.map { it to sum[it] / count[it] }.sortedBy { it.second }

    fun samples() = count.sum()

    fun serialize(): String = (0..23).joinToString(";") { String.format(Locale.US, "%.4f,%d", sum[it], count[it]) }

    companion object {
        fun deserialize(s: String?): HourlyPrices {
            val h = HourlyPrices()
            s?.split(';')?.forEachIndexed { i, e ->
                val p = e.split(',')
                if (i < 24 && p.size == 2) {
                    h.sum[i] = p[0].toDoubleOrNull() ?: 0.0
                    h.count[i] = p[1].toIntOrNull() ?: 0
                }
            }
            return h
        }
    }
}

// ---------- Demo ----------

/** Engine speed for the demo: gear chosen by road speed like a normal driver. */
fun demoRpm(speedKmh: Double): Double {
    if (speedKmh < 1) return 800.0
    val gear = when {
        speedKmh < 18 -> 0
        speedKmh < 35 -> 1
        speedKmh < 55 -> 2
        speedKmh < 75 -> 3
        else -> 4
    }
    return maxOf(900.0, speedKmh / Gears.BORA_APE[gear] * 1000.0)
}

// ---------- App version ----------

/** Version numbers like "v0.5.0" or "0.5.1". Pure logic, unit-tested. */
object Versions {
    fun parse(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V").split('.', '-', ' ')
            .map { part -> part.takeWhile { it.isDigit() } }
            .takeWhile { it.isNotEmpty() }
            .map { it.toInt() }

    /** true if [remote] is a higher version than [local]. */
    fun isNewer(remote: String, local: String): Boolean {
        val r = parse(remote)
        val l = parse(local)
        if (r.isEmpty()) return false
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}

/** Finds a Tankerkönig API key (a UUID) in any text, also inside an RTF file from TextEdit or Word. */
object ApiKeyFile {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    fun extract(text: String): String? = UUID.find(text)?.value?.lowercase()

    /** Files the app looks at: anything starting with "tankerkoenig" or "tankerkönig", any extension. */
    fun matches(fileName: String): Boolean {
        val n = fileName.lowercase()
        return n.startsWith("tankerkoenig") || n.startsWith("tankerkönig")
    }

    /** Shows only the end of a key, for messages. */
    fun masked(key: String) = "…" + key.takeLast(4)
}

/** Finds a Telegram bot token ("123456789:AA…") in any text, also inside RTF. */
object BotTokenFile {
    private val TOKEN = Regex("\\b\\d{6,12}:[A-Za-z0-9_-]{30,40}\\b")

    /** Also finds a token that an editor wrapped onto two lines. */
    fun extract(text: String): String? =
        TOKEN.find(text)?.value ?: TOKEN.find(text.replace(Regex("\\s+"), ""))?.value

    fun matches(fileName: String) = fileName.lowercase().startsWith("telegram")

    fun masked(token: String) = token.substringBefore(':') + ":…" + token.takeLast(3)
}


/**
 * Shrinks the diagnostic log for export: only lines from [fromMs] on, and of the routine
 * mode-01 polls only the first answer per PID every 10 s plus a summary line per minute.
 * Everything else (AT commands, NO DATA, errors, messages) is kept as it is.
 */
object DiagCompact {
    private val TS = Regex("^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3})  (.*)$")

    fun compact(lines: Sequence<String>, fromMs: Long): List<String> {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.GERMANY)
        val out = ArrayList<String>()
        var inRange = false
        var pending: Pair<String, Long>? = null // request line, time
        var pendingPid = ""
        val lastKept = HashMap<String, Long>()
        var minute = ""
        var okCount = 0
        var okTimeSum = 0L
        var dropped = 0
        fun flushMinute() {
            if (okCount > 0) {
                out += "$minute       · $okCount Abfragen ok, Ø " +
                    String.format(java.util.Locale.GERMANY, "%.2f", okTimeSum / 1000.0 / okCount) + " s" +
                    (if (dropped > 0) " ($dropped Routinezeilen ausgelassen)" else "")
            }
            okCount = 0
            okTimeSum = 0
            dropped = 0
        }
        for (line in lines) {
            val m = TS.find(line)
            if (m == null) {
                if (inRange) out += line
                continue
            }
            val t = try { fmt.parse(m.groupValues[1])?.time ?: continue } catch (e: Exception) { continue }
            if (t < fromMs) continue
            inRange = true
            val text = m.groupValues[2]
            val min = m.groupValues[1].substring(0, 16)
            if (min != minute) {
                flushMinute()
                minute = min
            }
            if (text.startsWith("→ 01") && text.length == 6) {
                pending?.let { out += it.first }
                pending = line to t
                pendingPid = text.substring(4)
                continue
            }
            val req = pending
            if (req != null && text.startsWith("← ")) {
                pending = null
                val answer = text.substring(2).replace(" ", "")
                if (answer.startsWith("41" + pendingPid, ignoreCase = true)) {
                    okCount++
                    okTimeSum += t - req.second
                    if (t - (lastKept[pendingPid] ?: 0L) >= 10_000) {
                        lastKept[pendingPid] = t
                        out += req.first
                        out += line
                    } else {
                        dropped += 2
                    }
                    continue
                }
                out += req.first
                out += line
                continue
            }
            req?.let { out += it.first }
            pending = null
            out += line
        }
        pending?.let { out += it.first }
        flushMinute()
        return out
    }
}
