package de.boraobd

import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Pure logic for engine history, routes, coaching and fun features. No Android, unit-tested.

private fun fmt(v: Double, d: Int = 1) = String.format(Locale.GERMANY, "%.${d}f", v)

// ---------- Idle check (dirty throttle body on the APE) ----------

class IdleMonitor {
    private val buf = ArrayList<Double>()
    private val windows = ArrayList<Pair<Double, Double>>() // (mean, std)

    fun reset() {
        buf.clear()
        windows.clear()
    }

    fun update(rpm: Double?, speedKmh: Double?, coolant: Double?) {
        val idle = rpm != null && rpm in 450.0..1500.0 && (speedKmh ?: 0.0) < 2 && (coolant ?: 0.0) >= 80
        if (idle) buf.add(rpm!!) else evaluate()
        if (buf.size >= 40) evaluate()
    }

    private fun evaluate() {
        if (buf.size >= 15) {
            val m = buf.average()
            val sd = sqrt(buf.sumOf { (it - m) * (it - m) } / buf.size)
            windows.add(m to sd)
        }
        buf.clear()
    }

    /** (mean rpm, typical fluctuation) of the warm idle phases, null without enough data. */
    fun result(): Pair<Double, Double>? {
        evaluateCopy()
        if (windows.isEmpty()) return null
        val sds = windows.map { it.second }.sorted()
        return windows.map { it.first }.average() to sds[sds.size / 2]
    }

    private fun evaluateCopy() {
        if (buf.size >= 15) evaluate()
    }

    fun verdict(): String? {
        val (m, sd) = result() ?: return null
        val base = "Leerlauf Ø ${m.toInt()} U/min, schwankt ±${sd.toInt()}"
        return when {
            sd > 45 -> "$base – pendelt. Typisch beim APE: Drosselklappe verschmutzt. Reinigen und danach Grundeinstellung (Anpassung) machen lassen."
            m > 1000 -> "$base – zu hoch. Falschluft oder Drosselklappe prüfen."
            m < 650 -> "$base – eher niedrig, Motor kann ausgehen. Drosselklappe prüfen."
            else -> "$base – ruhig, in Ordnung."
        }
    }
}

// ---------- Engine health over time ----------

data class HealthEntry(
    val ms: Long,
    val odoKm: Double,
    val ltft: Double?,
    val stft: Double?,
    val warmupMin: Double?,
    val chargeV: Double?,
    val restV: Double?,
    val idleRpm: Double?,
    val idleSd: Double?,
) {
    fun toCsv(): String = listOf(ms.toString(), n(odoKm, 0), n(ltft, 1), n(stft, 1), n(warmupMin, 1), n(chargeV, 2), n(restV, 2), n(idleRpm, 0), n(idleSd, 0))
        .joinToString(";")

    companion object {
        private fun n(v: Double?, d: Int) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: ""

        fun fromCsv(line: String): HealthEntry? {
            val p = line.split(';')
            if (p.size < 9) return null
            val ms = p[0].toLongOrNull() ?: return null
            fun d(i: Int) = p[i].toDoubleOrNull()
            return HealthEntry(ms, d(1) ?: 0.0, d(2), d(3), d(4), d(5), d(6), d(7), d(8))
        }
    }
}

enum class HealthValue(val label: String, val unit: String, val get: (HealthEntry) -> Double?) {
    LTFT("Gemischkorrektur lang", "%", { it.ltft }),
    REST_V("Ruhespannung Batterie", "V", { it.restV }),
    CHARGE_V("Ladespannung", "V", { it.chargeV }),
    WARMUP("Warmlaufzeit", "min", { it.warmupMin }),
    IDLE_SD("Leerlauf-Schwankung", "U/min", { it.idleSd }),
}

object HealthTrend {
    /** Mean of the last [recent] values compared with the [before] values before them. */
    fun change(entries: List<HealthEntry>, v: HealthValue, recent: Int = 5, before: Int = 10): Double? {
        val values = entries.mapNotNull { v.get(it) }
        if (values.size < recent + 3) return null
        val r = values.takeLast(recent)
        val b = values.dropLast(recent).takeLast(before)
        return r.average() - b.average()
    }

    fun hints(entries: List<HealthEntry>): List<String> {
        val h = ArrayList<String>()
        change(entries, HealthValue.LTFT)?.let {
            if (it > 4) h += "Gemischkorrektur steigt (+${fmt(it)} %) – Motor bekommt zu wenig Sprit: Falschluft oder alternde Lambdasonde."
            if (it < -4) h += "Gemischkorrektur fällt (${fmt(it)} %) – Gemisch zu fett: Lambdasonde, Temperaturfühler oder Einspritzdüsen."
        }
        change(entries, HealthValue.REST_V)?.let {
            if (it < -0.2) h += "Ruhespannung der Batterie sinkt (${fmt(it, 2)} V) – Batterie altert, vor dem Winter testen lassen."
        }
        change(entries, HealthValue.CHARGE_V)?.let {
            if (it < -0.3) h += "Ladespannung sinkt (${fmt(it, 2)} V) – Lichtmaschine oder Keilrippenriemen prüfen."
        }
        change(entries, HealthValue.IDLE_SD)?.let {
            if (it > 20) h += "Leerlauf wird unruhiger (+${it.toInt()} U/min) – Drosselklappe reinigen."
        }
        change(entries, HealthValue.WARMUP)?.let {
            if (it > 4) h += "Warmlauf dauert länger (+${fmt(it)} min) – im Winter normal, sonst Thermostat."
        }
        return h
    }
}

// ---------- Fault history ----------

data class DtcEntry(val code: String, val firstMs: Long, val lastMs: Long, val count: Int, val firstKm: Double, val freeze: String)

class DtcHistory(entries: List<DtcEntry> = emptyList()) {
    private val map = LinkedHashMap<String, DtcEntry>().apply { entries.forEach { put(it.code, it) } }

    val entries: List<DtcEntry> get() = map.values.sortedByDescending { it.lastMs }

    /** Records the codes of one reading; a code counts again only after 6 hours. */
    fun record(codes: Collection<String>, nowMs: Long, km: Double, freeze: FreezeFrame?): List<String> {
        val newCodes = ArrayList<String>()
        for (c in codes) {
            val e = map[c]
            val ff = if (freeze?.dtc == c) freeze.values.joinToString(", ") { "${it.name} ${it.value}" } else ""
            map[c] = if (e == null) {
                newCodes += c
                DtcEntry(c, nowMs, nowMs, 1, km, ff)
            } else {
                e.copy(lastMs = nowMs, count = if (nowMs - e.lastMs > 6 * 3600_000L) e.count + 1 else e.count, freeze = e.freeze.ifEmpty { ff })
            }
        }
        return newCodes
    }

    fun lastSeenMs(): Long? = map.values.maxOfOrNull { it.lastMs }

    fun serialize(): String = map.values.joinToString("\n") {
        listOf(it.code, it.firstMs, it.lastMs, it.count, String.format(Locale.US, "%.0f", it.firstKm), it.freeze.replace('\n', ' ').replace('|', '/'))
            .joinToString("|")
    }

    companion object {
        fun deserialize(s: String?): DtcHistory = DtcHistory(
            s.orEmpty().lines().mapNotNull { l ->
                val p = l.split('|')
                if (p.size < 6) null else try {
                    DtcEntry(p[0], p[1].toLong(), p[2].toLong(), p[3].toInt(), p[4].toDouble(), p[5])
                } catch (e: NumberFormatException) {
                    null
                }
            },
        )
    }
}

// ---------- Oil by real wear ----------

object OilWear {
    /** Short or cold drives wear the oil more (fuel and water in the oil). */
    fun factor(r: TripRecord): Double = when {
        r.maxCoolant in 0..79 -> 2.0
        r.km < 10 -> 1.5
        else -> 1.0
    }

    /** (effective km, real km) of the drives of [profile] since [sinceMs]. */
    fun since(records: List<TripRecord>, sinceMs: Long, profile: Int): Pair<Double, Double> {
        val rs = records.filter { it.startMs >= sinceMs && (it.vehicle == profile || it.vehicle < 0) }
        return rs.sumOf { it.km * factor(it) } to rs.sumOf { it.km }
    }
}

// ---------- Main inspection (HU) ----------

object Hu {
    /** "05.2027" or "5/27" -> (month, year). */
    fun parse(s: String): Pair<Int, Int>? {
        val m = Regex("""^\s*(\d{1,2})\s*[./-]\s*(\d{2}|\d{4})\s*$""").find(s) ?: return null
        val month = m.groupValues[1].toInt()
        var year = m.groupValues[2].toInt()
        if (year < 100) year += 2000
        return if (month in 1..12) month to year else null
    }

    /** Days until the end of the HU month (negative = overdue). */
    fun daysLeft(month: Int, year: Int, nowMs: Long): Long {
        val c = Calendar.getInstance(Locale.GERMANY).apply {
            clear()
            set(year, month - 1, 1)
            add(Calendar.MONTH, 1)
        }
        return Math.floorDiv(c.timeInMillis - nowMs, 86_400_000L)
    }

    fun advice(month: Int, year: Int, nowMs: Long): Advice? {
        val d = daysLeft(month, year, nowMs)
        val label = String.format(Locale.GERMANY, "%02d/%d", month, year)
        return when {
            d < 0 -> Advice("HU überfällig (fällig $label)", Level.WARN)
            d <= 30 -> Advice("HU fällig bis Ende $label – vorher AU-Check machen", Level.INFO)
            else -> null
        }
    }
}

// ---------- Eco trainer: your own baseline per speed ----------

class EcoBaseline(private val alpha: Double = 0.02) {
    private val mean = DoubleArray(16)
    private val count = IntArray(16)

    private fun band(speed: Double) = (speed / 10).toInt().coerceIn(0, 15)

    fun update(speedKmh: Double?, per100: Double?) {
        if (speedKmh == null || per100 == null || speedKmh < 10 || per100 < 0.5 || per100 > 40) return
        val b = band(speedKmh)
        mean[b] = if (count[b] == 0) per100 else mean[b] + alpha * (per100 - mean[b])
        count[b]++
    }

    /** Current consumption relative to what you usually use at this speed (1.0 = as usual). */
    fun ratio(speedKmh: Double?, per100: Double?): Double? {
        if (speedKmh == null || per100 == null || speedKmh < 10) return null
        val b = band(speedKmh)
        if (count[b] < 60 || mean[b] <= 0) return null
        return per100 / mean[b]
    }

    fun usual(speedKmh: Double): Double? = band(speedKmh).let { if (count[it] >= 60) mean[it] else null }

    fun serialize(): String = (0 until 16).joinToString(";") { String.format(Locale.US, "%.3f,%d", mean[it], count[it]) }

    companion object {
        fun deserialize(s: String?): EcoBaseline {
            val e = EcoBaseline()
            s?.split(';')?.forEachIndexed { i, p ->
                val q = p.split(',')
                if (i < 16 && q.size == 2) {
                    e.mean[i] = q[0].toDoubleOrNull() ?: 0.0
                    e.count[i] = q[1].toIntOrNull() ?: 0
                }
            }
            return e
        }
    }
}

// ---------- Logbook details (tax logbook, routes) ----------

data class TripMeta(
    val startMs: Long,
    /** 0 = privat, 1 = dienstlich, 2 = Arbeitsweg */
    val category: Int = 0,
    val purpose: String = "",
    val startAddr: String = "",
    val endAddr: String = "",
    val odoStart: Double? = null,
    val odoEnd: Double? = null,
    val sLat: Double? = null,
    val sLng: Double? = null,
    val eLat: Double? = null,
    val eLng: Double? = null,
) {
    fun toCsv(): String = listOf(
        startMs.toString(), category.toString(), clean(purpose), clean(startAddr), clean(endAddr),
        n(odoStart, 0), n(odoEnd, 0), n(sLat, 5), n(sLng, 5), n(eLat, 5), n(eLng, 5),
    ).joinToString(";")

    companion object {
        val CATEGORIES = listOf("privat", "dienstlich", "Arbeitsweg")
        private fun clean(s: String) = s.replace(';', ',').replace('\n', ' ')
        private fun n(v: Double?, d: Int) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: ""

        fun fromCsv(line: String): TripMeta? {
            val p = line.split(';')
            if (p.size < 11) return null
            val ms = p[0].toLongOrNull() ?: return null
            fun d(i: Int) = p[i].toDoubleOrNull()
            return TripMeta(ms, p[1].toIntOrNull() ?: 0, p[2], p[3], p[4], d(5), d(6), d(7), d(8), d(9), d(10))
        }

        /** Export for a tax logbook (Fahrtenbuch). */
        fun taxCsv(records: List<TripRecord>, metas: Map<Long, TripMeta>): String {
            val df = java.text.SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY)
            val tf = java.text.SimpleDateFormat("HH:mm", Locale.GERMANY)
            val sb = StringBuilder("Datum;Abfahrt;Ankunft;km-Stand Start;km-Stand Ende;km;Art;Zweck / Kunde;Start;Ziel\n")
            for (r in records) {
                val m = metas[r.startMs] ?: TripMeta(r.startMs)
                val end = r.startMs + r.durationS * 1000
                sb.append(
                    listOf(
                        df.format(java.util.Date(r.startMs)), tf.format(java.util.Date(r.startMs)), tf.format(java.util.Date(end)),
                        n(m.odoStart, 0), n(m.odoEnd, 0), String.format(Locale.GERMANY, "%.1f", r.km),
                        CATEGORIES.getOrElse(m.category) { "privat" }, m.purpose, m.startAddr, m.endAddr,
                    ).joinToString(";"),
                ).append('\n')
            }
            return sb.toString()
        }
    }
}

// ---------- Routes you drive often ----------

data class RouteStats(
    val trips: List<Pair<TripRecord, TripMeta>>,
    val name: String,
) {
    val count get() = trips.size
    val avgKm get() = trips.map { it.first.km }.average()
    val bestConsumption get() = trips.filter { it.first.avgPer100 != null }.minByOrNull { it.first.avgPer100!! }
    val fastest get() = trips.minByOrNull { it.first.durationS }

    /** (label, avg minutes, avg l/100) per time of day with at least 2 drives. */
    fun byTimeOfDay(): List<Triple<String, Double, Double?>> {
        val slots = listOf("früh (5–9)" to 5..8, "tagsüber (9–15)" to 9..14, "nachmittags (15–19)" to 15..18, "abends/nachts" to -1..-1)
        val cal = Calendar.getInstance(Locale.GERMANY)
        return slots.mapNotNull { (label, hours) ->
            val ts = trips.filter { (r, _) ->
                cal.timeInMillis = r.startMs
                val h = cal.get(Calendar.HOUR_OF_DAY)
                if (hours.first < 0) h !in 5..18 else h in hours
            }
            if (ts.size < 2) null else Triple(
                label,
                ts.map { it.first.durationS / 60.0 }.average(),
                ts.mapNotNull { it.first.avgPer100 }.takeIf { it.isNotEmpty() }?.average(),
            )
        }
    }
}

object Routes {
    const val RADIUS_KM = 0.4

    /** Groups drives with the same start and end (within 400 m); routes with at least [minTrips]. */
    fun group(records: List<TripRecord>, metas: Map<Long, TripMeta>, minTrips: Int = 2): List<RouteStats> {
        val groups = ArrayList<MutableList<Pair<TripRecord, TripMeta>>>()
        for (r in records) {
            val m = metas[r.startMs] ?: continue
            if (m.sLat == null || m.sLng == null || m.eLat == null || m.eLng == null) continue
            val g = groups.firstOrNull { grp ->
                val f = grp.first().second
                MapMath.distanceKm(f.sLat!!, f.sLng!!, m.sLat, m.sLng) < RADIUS_KM &&
                    MapMath.distanceKm(f.eLat!!, f.eLng!!, m.eLat, m.eLng) < RADIUS_KM
            }
            if (g != null) g.add(r to m) else groups.add(mutableListOf(r to m))
        }
        return groups.filter { it.size >= minTrips }.map { grp ->
            val f = grp.first().second
            val name = if (f.startAddr.isNotBlank() && f.endAddr.isNotBlank()) "${short(f.startAddr)} → ${short(f.endAddr)}"
            else String.format(Locale.GERMANY, "Strecke %.1f km", grp.map { it.first.km }.average())
            RouteStats(grp, name)
        }.sortedByDescending { it.count }
    }

    private fun short(addr: String) = addr.split(',').firstOrNull()?.trim()?.take(28) ?: addr

    /** The route most often driven from this start point, for the ghost. */
    fun fromStart(routes: List<RouteStats>, lat: Double, lng: Double): RouteStats? =
        routes.filter { r ->
            val f = r.trips.first().second
            MapMath.distanceKm(f.sLat!!, f.sLng!!, lat, lng) < RADIUS_KM
        }.maxByOrNull { it.count }
}

// ---------- Ghost: race your best drive on the same route ----------

class GhostCurve(rows: List<RecRow>) {
    private val km = ArrayList<Double>()
    private val liters = ArrayList<Double>()

    init {
        var k = 0.0
        var l = 0.0
        km.add(0.0)
        liters.add(0.0)
        for (i in 1 until rows.size) {
            val dt = (rows[i].tMs - rows[i - 1].tMs) / 3600_000.0
            if (dt <= 0 || dt > 10.0 / 3600) continue
            k += (rows[i].speed ?: 0.0) * dt
            l += (rows[i].lph ?: 0.0) * dt
            km.add(k)
            liters.add(l)
        }
    }

    val totalKm get() = km.last()
    val totalLiters get() = liters.last()

    fun litersAt(atKm: Double): Double? {
        if (km.size < 2 || atKm > km.last()) return null
        var i = km.binarySearch(atKm)
        if (i >= 0) return liters[i]
        i = -i - 1
        if (i <= 0) return 0.0
        val f = (atKm - km[i - 1]) / (km[i] - km[i - 1]).coerceAtLeast(1e-9)
        return liters[i - 1] + f * (liters[i] - liters[i - 1])
    }
}

// ---------- Budget ----------

object Budget {
    fun advice(monthCost: Double, budget: Double): Advice? {
        if (budget <= 0) return null
        val p = monthCost / budget
        val t = String.format(Locale.GERMANY, "Spritbudget: %.0f von %.0f € verbraucht", monthCost, budget)
        return when {
            p >= 1.0 -> Advice("$t – überschritten", Level.WARN)
            p >= 0.8 -> Advice(t, Level.INFO)
            else -> null
        }
    }
}

// ---------- Fuel cost heat map ----------

data class HeatCell(val lat: Double, val lng: Double, val avg: Double, val n: Int)

class HeatGrid(private val cellLat: Double = 0.0015, private val cellLng: Double = 0.0025) {
    private val sum = HashMap<Pair<Long, Long>, Double>()
    private val count = HashMap<Pair<Long, Long>, Int>()

    private fun key(lat: Double, lng: Double) =
        Pair(kotlin.math.floor(lat / cellLat).toLong(), kotlin.math.floor(lng / cellLng).toLong())

    fun add(lat: Double, lng: Double, per100: Double) {
        if (per100 > 40) return
        val k = key(lat, lng)
        sum[k] = (sum[k] ?: 0.0) + per100
        count[k] = (count[k] ?: 0) + 1
    }

    fun cells(minCount: Int = 5): List<HeatCell> = count.filterValues { it >= minCount }.map { (k, n) ->
        HeatCell((k.first + 0.5) * cellLat, (k.second + 0.5) * cellLng, sum[k]!! / n, n)
    }
}

// ---------- Night mode: sun position ----------

object Sun {
    /** Elevation of the sun in degrees (simple formula, ±1°). */
    fun elevation(lat: Double, lng: Double, ms: Long): Double {
        val days = ms / 86_400_000.0 - 10957.5 // days since 2000-01-01 12:00 UTC
        val g = Math.toRadians((357.529 + 0.98560028 * days) % 360)
        val q = (280.459 + 0.98564736 * days) % 360
        val l = Math.toRadians((q + 1.915 * sin(g) + 0.020 * sin(2 * g)) % 360)
        val e = Math.toRadians(23.439 - 0.00000036 * days)
        val decl = asin(sin(e) * sin(l))
        val ra = kotlin.math.atan2(cos(e) * sin(l), cos(l))
        val gmst = (18.697374558 + 24.06570982441908 * days) % 24
        val ha = Math.toRadians(gmst * 15 + lng) - ra
        val phi = Math.toRadians(lat)
        return Math.toDegrees(asin(sin(phi) * sin(decl) + cos(phi) * cos(decl) * cos(ha)))
    }

    fun isNight(lat: Double, lng: Double, ms: Long) = elevation(lat, lng, ms) < -3
}

// ---------- Shift light ----------

object ShiftLight {
    /** Number of lit LEDs (0..n) and whether to flash. Lights from shift-1500 rpm. */
    fun leds(rpm: Double?, shiftRpm: Int, n: Int = 10): Pair<Int, Boolean> {
        if (rpm == null) return 0 to false
        val start = shiftRpm - 1500.0
        val lit = (((rpm - start) / 1500.0) * n).toInt().coerceIn(0, n)
        return lit to (rpm >= shiftRpm)
    }
}

// ---------- Performance runs ----------

enum class PerfMode(val label: String) { ZERO_100("0–100 km/h"), ELASTIC("80–120 km/h"), QUARTER("Viertelmeile (402 m)") }

/**
 * Times a run from speed samples. Also estimates the power at the wheels
 * from acceleration, air drag and rolling resistance (rough).
 */
class PerfRun(val mode: PerfMode, private val massKg: Double = 1330.0, private val cdA: Double = 0.64) {
    enum class State { WAIT, READY, RUNNING, DONE }

    var state = State.WAIT
        private set
    var resultS: Double? = null
        private set
    var trapKmh: Double? = null
        private set
    var maxPowerPs: Double? = null
        private set
    private var lastT = 0L
    private var lastV = 0.0
    private var startT = 0.0
    private var dist = 0.0
    private var powT = 0L
    private var powV = 0.0

    /** Hint for the screen. */
    fun hint(): String = when (state) {
        State.WAIT -> if (mode == PerfMode.ELASTIC) "Unter 80 km/h fahren (60–79) …" else "Bitte anhalten …"
        State.READY -> if (mode == PerfMode.ELASTIC) "Bereit – Vollgas, die Messung startet bei 80 km/h." else "Bereit – losfahren, wenn es sicher und erlaubt ist."
        State.RUNNING -> "Messung läuft …"
        State.DONE -> "Fertig"
    }

    fun onSpeed(tMs: Long, v: Double): Boolean {
        val before = state
        when (state) {
            State.WAIT -> if (mode == PerfMode.ELASTIC) {
                if (v in 55.0..79.0) state = State.READY
            } else if (v < 1) state = State.READY
            State.READY -> when (mode) {
                PerfMode.ELASTIC -> when {
                    v >= 80 && lastV in 55.0..80.0 -> {
                        val f = if (v > lastV) (80 - lastV) / (v - lastV) else 0.0
                        startT = lastT + (tMs - lastT) * f
                        startRun(tMs, v)
                    }
                    v < 55 || v > 80 -> state = State.WAIT
                }
                else -> if (v >= 1) {
                    startT = (lastT + tMs) / 2.0
                    dist = 0.0
                    startRun(tMs, v)
                }
            }
            State.RUNNING -> {
                power(tMs, v)
                val dtS = (tMs - lastT) / 1000.0
                val dStep = (lastV + v) / 2 / 3.6 * dtS
                when {
                    mode != PerfMode.ELASTIC && v < 1 -> state = State.READY
                    mode == PerfMode.ELASTIC && v < 75 -> state = State.WAIT
                    mode == PerfMode.ZERO_100 && v >= 100 -> finish(tMs, v, 100.0)
                    mode == PerfMode.ELASTIC && v >= 120 -> finish(tMs, v, 120.0)
                    mode == PerfMode.QUARTER && dist + dStep >= 402.3 -> {
                        val f = if (dStep > 0) (402.3 - dist) / dStep else 1.0
                        resultS = (lastT + (tMs - lastT) * f - startT) / 1000.0
                        trapKmh = lastV + (v - lastV) * f
                        state = State.DONE
                    }
                    else -> dist += dStep
                }
            }
            State.DONE -> {}
        }
        lastT = tMs
        lastV = v
        return state != before
    }

    private fun startRun(tMs: Long, v: Double) {
        state = State.RUNNING
        powT = tMs
        powV = v
    }

    private fun finish(tMs: Long, v: Double, target: Double) {
        val f = if (v > lastV) (target - lastV) / (v - lastV) else 1.0
        resultS = (lastT + (tMs - lastT) * f - startT) / 1000.0
        trapKmh = target
        state = State.DONE
    }

    /** Power over steps of at least 0.8 s (sparse samples on the K-line). */
    private fun power(tMs: Long, v: Double) {
        val dt = (tMs - powT) / 1000.0
        if (dt < 0.8) return
        if (dt <= 3.0) {
            val v1 = powV / 3.6
            val v2 = v / 3.6
            val a = (v2 - v1) / dt
            val vm = (v1 + v2) / 2
            val watts = massKg * a * vm + 0.5 * 1.2 * cdA * vm * vm * vm + 0.012 * massKg * 9.81 * vm
            val ps = watts / 735.5
            if (a > 0 && ps > (maxPowerPs ?: 0.0)) maxPowerPs = ps
        }
        powT = tMs
        powV = v
    }
}

// ---------- Achievements ----------

data class Achievement(val id: String, val title: String, val description: String)

data class AchievementInput(
    val records: List<TripRecord>,
    val best0100: Double?,
    val lastFaultMs: Long?,
    val nowMs: Long,
)

object Achievements {
    val ALL = listOf(
        Achievement("first", "Erste Fahrt", "Die erste Fahrt mit OBD2 Board"),
        Achievement("km100", "100 km", "100 km mit der App gefahren"),
        Achievement("km1000", "1000 km", "1000 km mit der App gefahren"),
        Achievement("km5000", "Langstrecke", "5000 km mit der App gefahren"),
        Achievement("eco5", "Sparfuchs", "Eine Fahrt über 10 km unter 5,0 l/100 km"),
        Achievement("eco45", "Spar-Profi", "Eine Fahrt über 10 km unter 4,5 l/100 km"),
        Achievement("avg6", "Dauerhaft sparsam", "1000 km mit Schnitt unter 6,0 l/100 km"),
        Achievement("eco90", "Eco-Ass", "Eco-Note 90 oder besser bei einer Fahrt über 10 km"),
        Achievement("long", "Ausdauer", "Eine Fahrt über 200 km am Stück"),
        Achievement("early", "Frühaufsteher", "Eine Fahrt vor 5 Uhr morgens"),
        Achievement("sprint", "Sprinter", "0–100 km/h unter 13 Sekunden"),
        Achievement("nofault", "Gesund", "30 Tage ohne neuen Fehlercode (mindestens 10 Fahrten)"),
        Achievement("trips100", "Stammgast", "100 Fahrten aufgezeichnet"),
    )

    fun unlocked(input: AchievementInput): Set<String> {
        val r = input.records
        val km = r.sumOf { it.km }
        val cal = Calendar.getInstance(Locale.GERMANY)
        val s = HashSet<String>()
        if (r.isNotEmpty()) s += "first"
        if (km >= 100) s += "km100"
        if (km >= 1000) s += "km1000"
        if (km >= 5000) s += "km5000"
        if (r.any { it.km >= 10 && (it.avgPer100 ?: 99.0) < 5.0 }) s += "eco5"
        if (r.any { it.km >= 10 && (it.avgPer100 ?: 99.0) < 4.5 }) s += "eco45"
        if (km >= 1000 && r.sumOf { it.liters } / km * 100 < 6.0) s += "avg6"
        if (r.any { it.km >= 10 && it.eco >= 90 }) s += "eco90"
        if (r.any { it.km >= 200 }) s += "long"
        if (r.any { cal.timeInMillis = it.startMs; cal.get(Calendar.HOUR_OF_DAY) < 5 }) s += "early"
        if ((input.best0100 ?: 99.0) < 13.0) s += "sprint"
        val since = input.nowMs - 30 * 86_400_000L
        if (r.count { it.startMs >= since } >= 10 && (input.lastFaultMs ?: 0L) < since && r.first().startMs < since) s += "nofault"
        if (r.size >= 100) s += "trips100"
        return s
    }
}

// ---------- Small helpers ----------

object Coach {
    /** "+12 % mehr als sonst" style comparison of a drive with the overall average. */
    fun compare(per100: Double?, usual: Double?): String? {
        if (per100 == null || usual == null || usual <= 0) return null
        val p = (per100 / usual - 1) * 100
        return when {
            abs(p) < 3 -> "so sparsam wie sonst"
            p < 0 -> "${kotlin.math.round(-p).toInt()} % sparsamer als dein Schnitt"
            else -> "${kotlin.math.round(p).toInt()} % mehr als dein Schnitt"
        }
    }

    fun split(cost: Double, persons: Int): String =
        String.format(Locale.GERMANY, "%d Personen: je %.2f €", persons, cost / persons.coerceAtLeast(1))
}

// ---------- Driven tracks for the consumption map ----------

/** One point of a drawn track; [newLine] starts a new line (GPS gap). */
data class TrackPoint(val lat: Double, val lng: Double, val per100: Double?, val newLine: Boolean = false)

object Tracks {
    private fun meters(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val x = Math.toRadians(bLng - aLng) * kotlin.math.cos(Math.toRadians((aLat + bLat) / 2))
        val y = Math.toRadians(bLat - aLat)
        return kotlin.math.sqrt(x * x + y * y) * 6_371_000.0
    }

    /**
     * Thins a recording out to a point every [minMeters] and smooths the consumption
     * over ±[window] samples, so the line changes colour gradually.
     */
    fun simplify(rows: List<RecRow>, minMeters: Double = 15.0, window: Int = 4, gapMs: Long = 30_000): List<TrackPoint> {
        val gps = rows.filter { it.lat != null && it.lng != null }
        if (gps.size < 2) return emptyList()
        val raw = gps.map { it.per100() }
        val smooth = gps.indices.map { i ->
            if (raw[i] == null) null
            else (maxOf(0, i - window)..minOf(gps.size - 1, i + window)).mapNotNull { raw[it] }.average()
        }
        val out = ArrayList<TrackPoint>()
        var last: RecRow? = null
        gps.forEachIndexed { i, r ->
            val prev = last
            val gap = prev != null && r.tMs - prev.tMs > gapMs
            val far = prev == null || meters(prev.lat!!, prev.lng!!, r.lat!!, r.lng!!) >= minMeters
            if (far || gap || i == gps.size - 1) {
                out.add(TrackPoint(r.lat!!, r.lng!!, smooth[i], newLine = prev == null || gap))
                last = r
            }
        }
        return out
    }
}
