package de.boraobd

import java.io.File
import java.util.Calendar
import java.util.Locale

/** One finished drive in the logbook. */
data class TripRecord(
    val startMs: Long,
    val durationS: Long,
    val km: Double,
    val liters: Double,
    val cost: Double,
    /** Index of the vehicle profile, -1 = unknown (older entries). */
    val vehicle: Int = -1,
    /** Highest coolant temperature of the drive, -1 = unknown. */
    val maxCoolant: Int = -1,
    /** Eco score 0-100, -1 = unknown or drive too short. */
    val eco: Int = -1,
) {
    val avgPer100: Double?
        get() = if (km < 0.5) null else liters / km * 100.0

    fun toCsv(): String = listOf(
        startMs.toString(),
        durationS.toString(),
        String.format(Locale.US, "%.3f", km),
        String.format(Locale.US, "%.3f", liters),
        String.format(Locale.US, "%.2f", cost),
        vehicle.toString(),
        maxCoolant.toString(),
        eco.toString(),
    ).joinToString(";")

    companion object {
        const val CSV_HEADER = "start_ms;dauer_s;km;liter;kosten_eur;fahrzeug;max_kuehlwasser;eco"

        fun fromCsv(line: String): TripRecord? {
            val p = line.trim().split(';')
            if (p.size < 5) return null
            return try {
                TripRecord(
                    p[0].toLong(), p[1].toLong(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble(),
                    p.getOrNull(5)?.toIntOrNull() ?: -1,
                    p.getOrNull(6)?.toIntOrNull() ?: -1,
                    p.getOrNull(7)?.toIntOrNull() ?: -1,
                )
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

/**
 * Detects drives automatically: starts when the engine runs,
 * ends when the engine has been off (or no data) for [engineOffTimeoutMs].
 */
class TripTracker(
    private val engineOffTimeoutMs: Long = 120_000,
    private val minKm: Double = 0.2,
) {
    var active = false
        private set
    var startMs = 0L
        private set
    private var lastActiveMs = 0L
    var km = 0.0
        private set
    var liters = 0.0
        private set
    var cost = 0.0
        private set

    val avgPer100: Double?
        get() = if (km < 0.5) null else liters / km * 100.0

    /** Returns a finished trip when one ended, otherwise null. */
    fun update(nowMs: Long, rpm: Double?, lph: Double?, speedKmh: Double?, dtS: Double, pricePerL: Double): TripRecord? {
        val running = rpm != null && rpm >= 300
        if (!running) return checkTimeout(nowMs)
        var finished: TripRecord? = null
        if (active && nowMs - lastActiveMs > engineOffTimeoutMs) finished = finish()
        if (!active) {
            active = true
            startMs = nowMs
            km = 0.0; liters = 0.0; cost = 0.0
        }
        lastActiveMs = nowMs
        if (lph != null && dtS > 0 && dtS <= 10) {
            val l = lph * dtS / 3600.0
            liters += l
            cost += l * pricePerL
            km += (speedKmh ?: 0.0) * dtS / 3600.0
        }
        return finished
    }

    /** Ends the trip when the engine has been off longer than [timeoutMs] (shorter when the ignition is off). */
    fun checkTimeout(nowMs: Long, timeoutMs: Long = engineOffTimeoutMs): TripRecord? =
        if (active && nowMs - lastActiveMs > timeoutMs) finish() else null

    var vehicle = -1

    fun finish(): TripRecord? {
        if (!active) return null
        active = false
        val rec = TripRecord(startMs, (lastActiveMs - startMs) / 1000, km, liters, cost, vehicle)
        return if (rec.km >= minKm) rec else null
    }

    fun saveState(): String = listOf(
        if (active) "1" else "0", startMs, lastActiveMs, km, liters, cost,
    ).joinToString(";")

    fun restoreState(s: String?) {
        val p = s?.split(';') ?: return
        if (p.size < 6) return
        try {
            active = p[0] == "1"
            startMs = p[1].toLong()
            lastActiveMs = p[2].toLong()
            km = p[3].toDouble()
            liters = p[4].toDouble()
            cost = p[5].toDouble()
        } catch (e: NumberFormatException) {
            active = false
        }
    }
}

/** Fuel since the last fill-up: range and calibration from the fuel receipt. */
class FuelTank(
    var tankSizeL: Double = 55.0,
    var usedL: Double = 0.0,
    var km: Double = 0.0,
    var hasFill: Boolean = false,
    /** True after filling up to full; false when the level was only estimated from the gauge. */
    var exact: Boolean = true,
) {
    /** Level estimated from the fuel gauge (0..1); no calibration suggestion at the next fill-up. */
    fun setLevel(fraction: Double) {
        usedL = tankSizeL * (1 - fraction.coerceIn(0.0, 1.0))
        km = 0.0
        hasFill = true
        exact = false
    }

    /** Rest in the tank entered by hand (e.g. "about 40 l left"). */
    fun setRestLiters(liters: Double) = setLevel(liters / tankSizeL)

    companion object {
        /** Plausible consumption for the range: the logbook average after 50 km, else [default]. */
        fun fallback(totalKm: Double, totalLiters: Double, default: Double = 7.5): Double {
            if (totalKm < 50) return default
            return (totalLiters / totalKm * 100).coerceIn(4.0, 15.0)
        }
    }

    fun add(liters: Double, kilometers: Double) {
        usedL += liters
        km += kilometers
    }

    val restL: Double?
        get() = if (hasFill) (tankSizeL - usedL).coerceAtLeast(0.0) else null

    /** Range in km. Uses the average since fill-up, after 30 km; before that [fallbackPer100]. */
    fun rangeKm(fallbackPer100: Double?): Double? {
        val rest = restL ?: return null
        val avg = if (km >= 30 && exact) usedL / km * 100.0 else fallbackPer100
        if (avg == null || avg <= 0.5) return null
        return rest / avg * 100.0
    }

    /**
     * After filling up to full: returns a suggested new calibration factor
     * (if there was a previous fill-up with enough fuel used), then resets.
     */
    fun refuel(tankedL: Double, currentCalibration: Double): Double? {
        val suggestion = if (hasFill && exact && usedL >= 5 && tankedL > 0) currentCalibration * tankedL / usedL else null
        usedL = 0.0
        km = 0.0
        hasFill = true
        exact = true
        return suggestion?.takeIf { it in 0.5..1.5 }
    }
}

data class Summary(val trips: Int, val km: Double, val liters: Double, val cost: Double) {
    val avgPer100: Double?
        get() = if (km < 0.5) null else liters / km * 100.0
}

object TripStats {
    fun summarize(records: List<TripRecord>, fromMs: Long = 0): Summary {
        val r = records.filter { it.startMs >= fromMs }
        return Summary(r.size, r.sumOf { it.km }, r.sumOf { it.liters }, r.sumOf { it.cost })
    }

    fun startOfWeek(nowMs: Long): Long = Calendar.getInstance(Locale.GERMANY).apply {
        timeInMillis = nowMs
        firstDayOfWeek = Calendar.MONDAY
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
        if (timeInMillis > nowMs) add(Calendar.WEEK_OF_YEAR, -1)
    }.timeInMillis

    fun startOfMonth(nowMs: Long): Long = Calendar.getInstance(Locale.GERMANY).apply {
        timeInMillis = nowMs
        set(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

/** Logbook as a CSV file in the app folder. */
class TripStore(private val file: File) {
    fun load(): List<TripRecord> =
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { TripRecord.fromCsv(it) }

    fun append(r: TripRecord) {
        if (!file.exists()) file.writeText(TripRecord.CSV_HEADER + "\n")
        else if (file.bufferedReader().use { it.readLine() } != TripRecord.CSV_HEADER) replaceAll(file.readText())
        file.appendText(r.toCsv() + "\n")
    }

    fun csv(): String = if (file.exists()) file.readText() else TripRecord.CSV_HEADER + "\n"

    /** Replaces the logbook (restore from backup); only valid lines are kept. */
    fun replaceAll(csv: String) {
        val records = csv.lines().mapNotNull { TripRecord.fromCsv(it) }
        file.writeText(TripRecord.CSV_HEADER + "\n" + records.joinToString("") { it.toCsv() + "\n" })
    }
}
