package de.boraobd

import java.util.Locale
import java.util.TimeZone

/**
 * E5 prices per day (mean of all queries that day) and the 7-day average.
 * Pure logic, covered by unit tests.
 */
class PriceHistory {
    private val days = sortedMapOf<Long, Pair<Double, Int>>() // epochDay -> (sum, count)

    fun add(epochDay: Long, price: Double) {
        val (sum, n) = days[epochDay] ?: Pair(0.0, 0)
        days[epochDay] = Pair(sum + price, n + 1)
        days.keys.filter { it < epochDay - 14 }.forEach { days.remove(it) }
    }

    /** Mean of the daily means of the last 7 days (incl. today). */
    fun weeklyAverage(today: Long): Double? {
        val daily = days.filterKeys { it in (today - 6)..today }.values.map { it.first / it.second }
        return if (daily.isEmpty()) null else daily.average()
    }

    fun daysWithData(today: Long): Int = days.keys.count { it in (today - 6)..today }

    fun serialize(): String = days.entries.joinToString(";") { (d, v) ->
        "$d," + String.format(Locale.US, "%.4f", v.first) + "," + v.second
    }

    companion object {
        fun deserialize(s: String?): PriceHistory {
            val h = PriceHistory()
            s?.split(';')?.forEach { e ->
                val p = e.split(',')
                if (p.size == 3) {
                    val d = p[0].toLongOrNull()
                    val sum = p[1].toDoubleOrNull()
                    val n = p[2].toIntOrNull()
                    if (d != null && sum != null && n != null && n > 0) h.days[d] = Pair(sum, n)
                }
            }
            return h
        }

        fun epochDay(ms: Long, tz: TimeZone = TimeZone.getDefault()): Long =
            Math.floorDiv(ms + tz.getOffset(ms), 86_400_000L)

        /** Mean of the station prices; ignores closed stations (0) and nonsense values. */
        fun stationAverage(prices: List<Double>): Double? {
            val valid = prices.filter { !it.isNaN() && it in 0.8..4.0 }
            return if (valid.isEmpty()) null else valid.average()
        }
    }
}

