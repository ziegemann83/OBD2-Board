package de.boraobd

import java.util.Locale

// Vehicle checks for an older petrol engine. Pure logic, no Android, unit-tested.

private fun f1(v: Double) = String.format(Locale.GERMANY, "%.1f", v)

// ---------- Thermostat ----------

/**
 * Watches the coolant temperature during one drive.
 * - warm-up: time from a cold start (< 40 °C) until 80 °C
 * - cools down while driving: after being warm, below 75 °C for 2 minutes at > 50 km/h
 *   (typical for a thermostat stuck open)
 */
class ThermostatMonitor {
    var startCoolant: Double? = null
        private set
    var warmupS: Double? = null
        private set
    var drivingS = 0.0
        private set
    var maxCoolant: Double? = null
        private set

    /** Restores the highest temperature after a power loss. */
    fun restoreMax(v: Double?) {
        if (v != null) maxCoolant = maxOf(maxCoolant ?: v, v)
    }
    private var warm = false
    private var coolS = 0.0
    var coolsWhileDriving = false
        private set

    /** Outside temperature (internet or intake air at a cold start); null if unknown. */
    var outsideC: Double? = null

    /** Highest coolant temperature after 15 minutes of driving (the "warm" level). */
    var lateMax: Double? = null
        private set

    fun reset() {
        startCoolant = null; warmupS = null; drivingS = 0.0; maxCoolant = null
        warm = false; coolS = 0.0; coolsWhileDriving = false; lateMax = null
    }

    private fun outsideText() = outsideC?.let { " bei ${it.toInt()} °C draußen" } ?: ""

    fun update(dtS: Double, coolant: Double?, speedKmh: Double?, running: Boolean) {
        if (!running || coolant == null || dtS <= 0 || dtS > 10) return
        if (startCoolant == null) startCoolant = coolant
        maxCoolant = maxOf(maxCoolant ?: coolant, coolant)
        drivingS += dtS
        if (drivingS >= 15 * 60) lateMax = maxOf(lateMax ?: coolant, coolant)
        if (!warm && coolant >= 80) {
            warm = true
            if ((startCoolant ?: 99.0) < 40) warmupS = drivingS
        }
        if (warm && (speedKmh ?: 0.0) > 50 && coolant < 75) {
            coolS += dtS
            if (coolS >= 120) coolsWhileDriving = true
        } else if (coolant >= 80) {
            coolS = 0.0
        }
    }

    /** Expected minutes from a cold start to 80 °C at this outside temperature. */
    val expectedWarmupMin: Double get() = expectedWarmupMin(outsideC)

    /** Cold start that has not reached 80 °C long after the expected warm-up time. */
    val slowWarmup: Boolean
        get() = (startCoolant ?: 99.0) < 40 && !warm && drivingS >= maxOf(15.0, expectedWarmupMin + 6) * 60

    /**
     * Warm, but after 20 minutes of driving still clearly below the usual ~90 °C.
     * A working thermostat holds that level whatever the weather; only in hard frost a bit less.
     */
    val runsCool: Boolean
        get() {
            val m = lateMax ?: return false
            val limit = if ((outsideC ?: 5.0) < -5) 83.0 else 86.0
            return drivingS >= 20 * 60 && m < limit
        }

    fun advice(): Advice? = when {
        coolsWhileDriving -> Advice("Motor kühlt bei der Fahrt aus – Thermostat prüfen", Level.WARN)
        slowWarmup -> Advice("Motor wird nicht warm – Thermostat prüfen", Level.WARN)
        else -> null
    }

    /** Verdict for the vehicle check, null when this drive says nothing. */
    fun verdict(): String? = when {
        coolsWhileDriving -> "Kühlwasser fiel bei der Fahrt unter 75 °C${outsideText()} – Thermostat bleibt vermutlich offen."
        slowWarmup -> "Nach ${(drivingS / 60).toInt()} min Fahrt noch keine 80 °C${outsideText()} " +
            "(erwartet etwa ${expectedWarmupMin.toInt()} min) – Thermostat bleibt vermutlich offen."
        runsCool -> "Nach 20 min Fahrt höchstens ${lateMax!!.toInt()} °C${outsideText()} – normal hält der Motor etwa 90 °C. " +
            "Thermostat öffnet vermutlich zu früh oder schließt nicht ganz."
        warmupS != null -> {
            val min = warmupS!! / 60
            val expected = expectedWarmupMin
            if (min > expected + 4) "Warmlauf ${f1(min)} min${outsideText()} – eher lang (erwartet etwa ${expected.toInt()} min)."
            else "Warmlauf ${f1(min)} min${outsideText()} – in Ordnung (erwartet etwa ${expected.toInt()} min)."
        }
        else -> null
    }

    companion object {
        /** About 6 min at 15 °C, 11 min at 0 °C, 15 min at −10 °C; 10 min if unknown. */
        fun expectedWarmupMin(outsideC: Double?): Double =
            outsideC?.let { (6 + (15 - it) * 0.35).coerceIn(5.0, 20.0) } ?: 10.0
    }
}

// ---------- Battery ----------

/**
 * Battery and alternator from the adapter voltage (OBD pin 16).
 * - rest: ignition on, engine off
 * - crank: lowest value while starting (only caught if the adapter is fast enough)
 * - charge: engine running > 60 s above 1200 rpm
 */
class BatteryMonitor {
    var restV: Double? = null
        private set
    var crankMinV: Double? = null
        private set
    var chargeV: Double? = null
        private set
    private var offMinV: Double? = null
    private var runS = 0.0
    private var offS = 0.0
    private var chargeSum = 0.0
    private var chargeN = 0

    fun reset() {
        restV = null; crankMinV = null; chargeV = null; offMinV = null
        runS = 0.0; offS = 0.0; chargeSum = 0.0; chargeN = 0
    }

    fun update(dtS: Double, rpm: Double?, voltage: Double?) {
        if (voltage == null || rpm == null) return
        val dt = if (dtS in 0.0..10.0) dtS else 0.0
        if (rpm < 300) {
            if (runS > 0) {
                // engine stopped: after 30 s off, the next start is measured again
                offS += dt
                if (offS >= 30) {
                    runS = 0.0; offMinV = null; restV = null
                }
                return
            }
            // before the start: highest value = rest voltage, lowest = cranking dip
            restV = maxOf(restV ?: voltage, voltage)
            offMinV = minOf(offMinV ?: voltage, voltage)
            return
        }
        offS = 0.0
        if (runS == 0.0) {
            val rest = restV
            val low = offMinV
            if (rest != null && low != null && low < rest - 0.8) crankMinV = low
            runS = 0.001
        }
        runS += dt
        if (runS >= 60 && rpm >= 1200) {
            chargeSum += voltage
            chargeN++
            chargeV = chargeSum / chargeN
        }
    }

    fun verdicts(): List<String> {
        val out = ArrayList<String>()
        restV?.let {
            out += when {
                it < 12.0 -> "Ruhespannung ${f1(it)} V – Batterie stark entladen oder defekt."
                it < 12.4 -> "Ruhespannung ${f1(it)} V – Batterie nur halb geladen. Längere Fahrt oder Ladegerät."
                else -> "Ruhespannung ${f1(it)} V – in Ordnung."
            }
        }
        crankMinV?.let {
            out += if (it < 9.6) "Beim Anlassen bis ${f1(it)} V eingebrochen – Batterie wird schwach."
            else "Beim Anlassen mindestens ${f1(it)} V – in Ordnung."
        }
        chargeV?.let {
            out += when {
                it < 13.2 -> "Ladespannung ${f1(it)} V – Lichtmaschine lädt zu wenig."
                it > 14.8 -> "Ladespannung ${f1(it)} V – zu hoch, Regler prüfen."
                else -> "Ladespannung ${f1(it)} V – in Ordnung."
            }
        }
        return out
    }
}

// ---------- Lambda probe test ----------

/**
 * Narrowband probe before the catalyst (0–1 V). Warm engine at about 2500 rpm:
 * a healthy probe swings between below 0.2 V and above 0.7 V roughly once per second.
 */
class LambdaTest(private val durationMs: Long = 20_000) {
    private val samples = ArrayList<Pair<Long, Double>>()
    private var startMs = -1L

    fun add(tMs: Long, volts: Double) {
        if (startMs < 0) startMs = tMs
        samples.add(tMs to volts)
    }

    fun progress(nowMs: Long): Double = if (startMs < 0) 0.0 else ((nowMs - startMs).toDouble() / durationMs).coerceIn(0.0, 1.0)

    fun done(nowMs: Long) = startMs >= 0 && nowMs - startMs >= durationMs

    data class Result(val min: Double, val max: Double, val switchesPer10s: Double, val samples: Int, val verdict: String)

    fun result(): Result? {
        if (samples.size < 10) return null
        val v = samples.map { it.second }
        val min = v.min()
        val max = v.max()
        var switches = 0
        var high = v[0] > 0.45
        for (x in v) {
            val h = x > 0.45
            if (h != high) {
                switches++
                high = h
            }
        }
        val spanS = (samples.last().first - samples.first().first) / 1000.0
        val per10 = if (spanS > 0) switches / spanS * 10 else 0.0
        val verdict = when {
            max < 0.2 -> "Spannung bleibt unter 0,2 V – Gemisch mager (Falschluft?) oder Sonde defekt."
            min > 0.7 -> "Spannung bleibt über 0,7 V – Gemisch fett oder Sonde defekt."
            max < 0.7 || min > 0.25 -> "Sonde schwingt nur schwach (${f1(min)}–${f1(max)} V) – vermutlich verschlissen."
            per10 < 3 -> "Sonde reagiert träge (${f1(per10)} Wechsel / 10 s) – vermutlich verschlissen."
            else -> "Sonde arbeitet normal (${f1(per10)} Wechsel / 10 s)."
        }
        return Result(min, max, per10, samples.size, verdict)
    }
}

// ---------- Short trips ----------

object ShortTrips {
    /** Of the last [n] drives, how many ended before the engine was warm (< 80 °C). */
    fun coldShare(records: List<TripRecord>, n: Int = 10): Pair<Int, Int> {
        val known = records.filter { it.maxCoolant >= 0 }.takeLast(n)
        return known.count { it.maxCoolant < 80 } to known.size
    }

    fun verdict(records: List<TripRecord>): String? {
        val (cold, total) = coldShare(records)
        if (total < 5) return null
        return if (cold * 2 > total) {
            "$cold von $total Fahrten endeten mit kaltem Motor. Viele Kurzstrecken verdünnen das Öl mit Sprit: " +
                "Ölwechsel eher früher, und ab und zu 20 min am Stück fahren."
        } else {
            "$cold von $total Fahrten mit kaltem Motor – unkritisch."
        }
    }
}

// ---------- Eco score ----------

/** Score 0–100 per drive with the biggest losses as hints. */
class EcoScore {
    private var totalS = 0.0
    private var idleS = 0.0
    private var highRpmS = 0.0
    private var coldHighRpmS = 0.0
    private var hardAccelS = 0.0
    private var lastSpeed: Double? = null
    private var sinceAccelS = 99.0
    /** Hard braking shortly after accelerating: fuel turned into brake heat. */
    var wastedBrakes = 0
        private set

    fun reset() {
        totalS = 0.0; idleS = 0.0; highRpmS = 0.0; coldHighRpmS = 0.0; hardAccelS = 0.0; lastSpeed = null
        sinceAccelS = 99.0; wastedBrakes = 0
    }

    /** Saves the counters, so a trip cut off by a power loss still gets its score. */
    fun serialize(): String = listOf(totalS, idleS, highRpmS, coldHighRpmS, hardAccelS, wastedBrakes).joinToString(",")

    fun restore(s: String?) {
        val p = s?.split(',')?.takeIf { it.size == 6 } ?: return
        try {
            totalS = p[0].toDouble(); idleS = p[1].toDouble(); highRpmS = p[2].toDouble()
            coldHighRpmS = p[3].toDouble(); hardAccelS = p[4].toDouble(); wastedBrakes = p[5].toInt()
        } catch (e: NumberFormatException) {
            reset()
        }
    }

    fun update(dtS: Double, rpm: Double?, speedKmh: Double?, coolant: Double?) {
        if (rpm == null || rpm < 300 || dtS <= 0 || dtS > 10) {
            lastSpeed = null
            return
        }
        totalS += dtS
        val v = speedKmh ?: 0.0
        if (v < 3) idleS += dtS
        if (rpm > 3200) highRpmS += dtS
        if (rpm > 3000 && coolant != null && coolant < 60) coldHighRpmS += dtS
        sinceAccelS += dtS
        lastSpeed?.let {
            val a = (v - it) / dtS // km/h per second
            if (a > 9) hardAccelS += dtS // > 2.5 m/s²
            if (a > 5) sinceAccelS = 0.0
            if (a < -11 && sinceAccelS < 10) { // > 3 m/s² braking within 10 s of accelerating
                wastedBrakes++
                sinceAccelS = 99.0
            }
        }
        lastSpeed = v
    }

    private fun share(x: Double) = if (totalS <= 0) 0.0 else x / totalS

    /** null for drives shorter than 2 minutes. */
    fun score(): Int? {
        if (totalS < 120) return null
        val penalty = (share(idleS) - 0.10).coerceAtLeast(0.0) * 100 +
            share(highRpmS) * 150 + share(hardAccelS) * 200 + share(coldHighRpmS) * 300 +
            wastedBrakes * 600.0 / totalS * 2
        return (100 - penalty).coerceIn(0.0, 100.0).toInt()
    }

    fun hints(): List<String> {
        val h = ArrayList<String>()
        if (share(coldHighRpmS) > 0.01) h += "kalten Motor hochgedreht"
        if (share(highRpmS) > 0.05) h += "oft über 3200 U/min – früher schalten"
        if (share(hardAccelS) > 0.03) h += "viel starkes Beschleunigen"
        if (wastedBrakes >= 3) h += "$wastedBrakes× Gas gegeben und gleich hart gebremst – vorausschauender fahren"
        if (share(idleS) > 0.20) h += "${(share(idleS) * 100).toInt()} % der Zeit im Stand – Motor bei langem Warten aus"
        return h
    }
}
