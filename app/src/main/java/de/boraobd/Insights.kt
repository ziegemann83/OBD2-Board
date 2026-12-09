package de.boraobd

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.tan

// Pure logic for freeze frame, adapter check, gears, recordings and the trip map. Unit-tested.

// ---------- Freeze frame (mode 02) ----------

data class FreezeFrame(val dtc: String?, val values: List<LiveValue>)

object FreezeFrames {
    /** PIDs read from the freeze frame (only those the engine supports in mode 01). */
    val PIDS = listOf(0x03, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11)

    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F'

    /** Reply "42 <pid> 00 <data>" -> data bytes; null for NO DATA and other answers. */
    fun parse(raw: String, pid: Int): IntArray? {
        val prefix = "42" + Pid.hex(pid) + "00"
        for (line in raw.split('\r', '\n')) {
            val l = line.replace(" ", "").trim().uppercase()
            if (!l.startsWith(prefix) || !l.all { isHex(it) }) continue
            val data = l.substring(prefix.length)
            if (data.isEmpty() || data.length % 2 != 0) continue
            return IntArray(data.length / 2) { data.substring(it * 2, it * 2 + 2).toInt(16) }
        }
        return null
    }

    /** PID 02 of the freeze frame: the code that caused it, null if no frame is stored. */
    fun dtc(data: IntArray?): String? {
        if (data == null || data.size < 2 || (data[0] == 0 && data[1] == 0)) return null
        return Elm.decodeDtc(data[0], data[1])
    }
}

// ---------- Adapter check ----------

/**
 * ELM327 clones often claim "v1.5" or "v2.1" but only know the commands of v1.0–1.3.
 * We send commands that do not change the adapter state and see which ones it knows.
 */
object AdapterCheck {
    /** Command -> ELM327 version that introduced it. */
    val COMMANDS = linkedMapOf(
        "AT@1" to 1.0,
        "ATDPN" to 1.0,
        "ATRV" to 1.0,
        "ATPPS" to 1.1,
        "ATKW" to 1.3,
        "ATIGN" to 1.4,
        "ATRD" to 1.4,
    )

    fun claimedVersion(ati: String): Double? =
        Regex("""ELM327\s*v?(\d+)\.(\d)""", RegexOption.IGNORE_CASE).find(ati)?.let {
            "${it.groupValues[1]}.${it.groupValues[2]}".toDoubleOrNull()
        }

    fun known(reply: String): Boolean {
        val r = reply.trim().uppercase()
        return r.isNotEmpty() && r != "?" && !r.endsWith("?") && !r.contains("ERROR")
    }

    data class Result(val claimed: Double?, val realAtLeast: Double, val failed: List<String>, val lines: List<String>)

    /**
     * [answers]: reply per command, [ati]: reply to ATI,
     * [requestsPerS]: measured engine requests per second (null if not measured).
     */
    fun evaluate(ati: String, answers: Map<String, String>, requestsPerS: Double?): Result {
        val claimed = claimedVersion(ati)
        val failed = COMMANDS.keys.filter { cmd -> answers[cmd]?.let { !known(it) } ?: false }
        // highest version below which every tested command works
        var real = 1.0
        for (v in COMMANDS.values.distinct().sorted()) {
            val cmds = COMMANDS.filterValues { it == v }.keys
            if (cmds.all { c -> answers[c]?.let { known(it) } ?: true }) real = v else break
        }
        val lines = ArrayList<String>()
        lines += "Adapter meldet: ${ati.trim().ifEmpty { "–" }}"
        COMMANDS.forEach { (cmd, v) ->
            val a = answers[cmd] ?: return@forEach
            lines += (if (known(a)) "✓ " else "✗ ") + "$cmd (ab v$v): ${a.trim().take(30)}"
        }
        lines += ""
        lines += when {
            claimed == null -> "Kein ELM327-Versionstext – Adapter unbekannt."
            failed.isEmpty() -> "Alle geprüften Befehle bis v${real} funktionieren – unauffällig."
            claimed > real -> "Gibt v$claimed an, kann aber nur Befehle bis etwa v$real – typischer Klon. " +
                "Für Motorwerte und Fehlercodes reicht das meist."
            else -> "Einige Befehle fehlen (${failed.joinToString()})."
        }
        requestsPerS?.let {
            lines += String.format(Locale.GERMANY, "Geschwindigkeit: %.1f Abfragen pro Sekunde", it) + when {
                it < 2 -> " – langsam (K-Leitung oder schwacher Adapter)."
                it < 5 -> " – normal für die K-Leitung."
                else -> " – schnell."
            }
        }
        return Result(claimed, real, failed, lines)
    }
}

// ---------- Gears ----------

object Gears {
    /** km/h per 1000 rpm, gears 1–5 (5-speed gearboxes 02K/02J, approximate). */
    val BORA_APE = doubleArrayOf(7.5, 13.5, 20.0, 27.0, 34.0)
    val OCTAVIA_16 = doubleArrayOf(7.6, 13.8, 20.6, 27.6, 34.7)

    fun table(profile: Int): DoubleArray = if (profile == 1) OCTAVIA_16 else BORA_APE

    /** Gear 1..n, or null for clutch pressed / neutral / standing (ratio fits no gear). */
    fun detect(speedKmh: Double?, rpm: Double?, table: DoubleArray, tolerance: Double = 0.10): Int? {
        if (speedKmh == null || rpm == null || speedKmh < 5 || rpm < 600) return null
        val ratio = speedKmh / rpm * 1000
        var best: Int? = null
        var bestErr = Double.MAX_VALUE
        table.forEachIndexed { i, r ->
            val err = abs(ratio - r) / r
            if (err < bestErr) {
                bestErr = err
                best = i + 1
            }
        }
        return if (bestErr <= tolerance) best else null
    }

    /** Shift-up hint: warm engine, light load, rpm above 2500 and a higher gear left. */
    fun shiftUp(gear: Int?, rpm: Double?, mapKpa: Double?, coolant: Double?, gears: Int): Int? {
        if (gear == null || rpm == null || gear >= gears) return null
        if (rpm < 2500 || (mapKpa != null && mapKpa > 70) || (coolant != null && coolant < 60)) return null
        return gear + 1
    }
}

// ---------- Recording ----------

/** One recorded sample (about once per second while driving). */
data class RecRow(
    val tMs: Long,
    val speed: Double?,
    val rpm: Double?,
    val mapKpa: Double?,
    val coolant: Double?,
    val iat: Double?,
    val voltage: Double?,
    val lph: Double?,
    val throttle: Double?,
    val gear: Int?,
    val lat: Double?,
    val lng: Double?,
) {
    fun per100(): Double? = if (lph == null || speed == null || speed < 5) null else lph / speed * 100

    fun toCsv(): String = listOf(
        tMs.toString(), n(speed, 1), n(rpm, 0), n(mapKpa, 0), n(coolant, 0), n(iat, 0),
        n(voltage, 2), n(lph, 2), n(throttle, 0), gear?.toString() ?: "", n(lat, 6), n(lng, 6),
    ).joinToString(";")

    companion object {
        const val HEADER = "zeit_ms;kmh;upm;saugrohr_kpa;kuehlwasser_c;ansaugluft_c;volt;l_h;drosselklappe_pct;gang;lat;lng"

        private fun n(v: Double?, d: Int) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: ""

        fun fromCsv(line: String): RecRow? {
            val p = line.split(';')
            if (p.size < 12) return null
            val t = p[0].toLongOrNull() ?: return null
            fun d(i: Int) = p[i].toDoubleOrNull()
            return RecRow(t, d(1), d(2), d(3), d(4), d(5), d(6), d(7), d(8), p[9].toIntOrNull(), d(10), d(11))
        }
    }
}

/** What can be shown as a curve of a recording. */
enum class Channel(val label: String, val unit: String, val get: (RecRow) -> Double?) {
    CONSUMPTION("Verbrauch", "l/100 km", { it.per100()?.coerceAtMost(30.0) }),
    SPEED("Geschwindigkeit", "km/h", { it.speed }),
    RPM("Drehzahl", "U/min", { it.rpm }),
    COOLANT("Kühlwasser", "°C", { it.coolant }),
    VOLTAGE("Batterie", "V", { it.voltage }),
    MAP("Saugrohrdruck", "kPa", { it.mapKpa }),
    IAT("Ansaugluft", "°C", { it.iat }),
    GEAR("Gang", "", { it.gear?.toDouble() }),
}

object Recordings {
    private val NAME = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.GERMANY)

    fun fileName(startMs: Long): String = "fahrt_" + NAME.format(Date(startMs)) + ".csv"

    /** Economy by speed band: (band start km/h, average l/100 km), bands of 10 km/h, at least 30 s each. */
    fun consumptionBySpeed(rows: List<RecRow>): List<Pair<Int, Double>> {
        val sum = HashMap<Int, Double>()
        val n = HashMap<Int, Int>()
        for (r in rows) {
            val v = r.speed ?: continue
            val c = r.per100() ?: continue
            if (v < 10) continue
            val band = (v / 10).toInt() * 10
            sum[band] = (sum[band] ?: 0.0) + c
            n[band] = (n[band] ?: 0) + 1
        }
        return n.filterValues { it >= 30 }.keys.sorted().map { it to sum[it]!! / n[it]!! }
    }

    fun gpx(rows: List<RecRow>, name: String): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"OBD2 Board\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("<trk><name>").append(name).append("</name><trkseg>\n")
        for (r in rows) {
            val lat = r.lat ?: continue
            val lng = r.lng ?: continue
            sb.append(String.format(Locale.US, "<trkpt lat=\"%.6f\" lon=\"%.6f\"><time>%s</time></trkpt>\n", lat, lng, iso.format(Date(r.tMs))))
        }
        sb.append("</trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }
}

// ---------- Map (web mercator, OpenStreetMap tiles) ----------

object MapMath {
    const val TILE = 256

    /** World pixel coordinates at [zoom]. */
    fun lngToX(lng: Double, zoom: Int): Double = (lng + 180) / 360 * TILE * (1 shl zoom)

    fun latToY(lat: Double, zoom: Int): Double {
        val r = lat * PI / 180
        return (1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 * TILE * (1 shl zoom)
    }

    fun yToLat(y: Double, zoom: Int): Double {
        val n = PI - 2 * PI * y / (TILE * (1 shl zoom))
        return 180 / PI * atan(0.5 * (exp(n) - exp(-n)))
    }

    /** Highest zoom (max 17) at which the box fits into width x height pixels. */
    fun fitZoom(minLat: Double, maxLat: Double, minLng: Double, maxLng: Double, width: Int, height: Int): Int {
        for (z in 17 downTo 1) {
            val w = lngToX(maxLng, z) - lngToX(minLng, z)
            val h = latToY(minLat, z) - latToY(maxLat, z)
            if (w <= width * 0.9 && h <= height * 0.9) return z
        }
        return 1
    }

    /** Distance in km between two points (haversine). */
    fun distanceKm(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = (lat2 - lat1) * PI / 180
        val dLng = (lng2 - lng1) * PI / 180
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * PI / 180) * cos(lat2 * PI / 180) * sin(dLng / 2) * sin(dLng / 2)
        return 6371.0 * 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
    }
}
