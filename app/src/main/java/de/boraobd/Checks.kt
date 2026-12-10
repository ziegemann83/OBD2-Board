package de.boraobd

import java.util.Locale

/**
 * Four checks from the live data: radiator fan, idle misfires, speedometer against GPS,
 * and a winter start forecast for the battery. Pure logic, unit-tested.
 */

private fun f0(v: Double) = String.format(Locale.GERMANY, "%.0f", v)
private fun f1(v: Double) = String.format(Locale.GERMANY, "%.1f", v)

// ---------- Radiator fan ----------

/**
 * Standing with the engine running, nothing cools the radiator but the fan. When the temperature
 * climbs and then drops again while standing, the fan works. When it keeps climbing past 110 °C,
 * the fan (or its thermal switch) has very likely failed.
 */
class FanCheck {
    /** Temperature at which the fan was last seen to kick in. */
    var cycleAtC: Double? = null
        private set
    var alarm = false
        private set
    private var peak: Double? = null

    companion object {
        const val CYCLE_MIN_C = 97.0
        const val ALARM_C = 110.0
    }

    fun reset() {
        peak = null
        alarm = false
        cycleAtC = null
    }

    /** Returns true the moment the alarm starts. */
    fun update(coolantC: Double?, speedKmh: Double?, rpm: Double?): Boolean {
        val standing = (speedKmh ?: 99.0) < 3 && (rpm ?: 0.0) >= 400
        if (coolantC == null || !standing) {
            peak = null // the wind while driving cools the radiator, start over
            return false
        }
        val p = maxOf(peak ?: coolantC, coolantC)
        peak = p
        if (p >= CYCLE_MIN_C && coolantC <= p - 2) {
            cycleAtC = p
            peak = coolantC
            alarm = false
        }
        if (coolantC >= ALARM_C && !alarm) {
            alarm = true
            return true
        }
        if (coolantC < ALARM_C - 5) alarm = false
        return false
    }

    fun finding(): Finding? = when {
        alarm -> Finding(
            Severity.WARN, "Kühlerlüfter springt vermutlich nicht an",
            "Im Stand ist die Kühlmitteltemperatur über ${f0(ALARM_C)} °C gestiegen, ohne wieder zu fallen.",
            "Motor abstellen und abkühlen lassen. Lüfter, seine Sicherung und den Thermoschalter am Kühler prüfen lassen. " +
                "Ein defekter Lüfter kann im Stau die Zylinderkopfdichtung kosten.",
        )
        cycleAtC != null -> Finding(
            Severity.OK, "Kühlerlüfter arbeitet",
            "Im Stand ist die Temperatur bei etwa ${f0(cycleAtC!!)} °C wieder gefallen, der Lüfter ist also angesprungen.",
        )
        else -> null
    }
}

// ---------- Idle misfires ----------

/**
 * A misfire at idle shows up as a short dip in rpm that recovers immediately.
 * Counts such dips per minute of warm idle. With about one rpm value per second
 * over the K-line this is coarse: it catches frequent misfires, not single ones.
 */
class MisfireWatch {
    private val last = ArrayDeque<Double>()
    private var prevWasDip = false
    var dips = 0
        private set
    var idleS = 0.0
        private set

    fun reset() {
        last.clear(); prevWasDip = false; dips = 0; idleS = 0.0
    }

    fun update(dtS: Double, rpm: Double?, speedKmh: Double?, coolantC: Double?) {
        val idle = rpm != null && rpm in 450.0..1300.0 && (speedKmh ?: 0.0) < 2 && (coolantC ?: 0.0) >= 80
        if (!idle) {
            last.clear()
            prevWasDip = false
            return
        }
        if (dtS in 0.0..5.0) idleS += dtS
        if (last.size >= 4) {
            val median = last.sorted().let { (it[1] + it[2]) / 2 }
            val dip = rpm!! < median - 70
            if (dip && !prevWasDip) dips++
            prevWasDip = dip
            if (dip) return // keep dips out of the reference values
        }
        last.addLast(rpm!!)
        if (last.size > 4) last.removeFirst()
    }

    /** Dips per minute, null with less than two minutes of warm idle. */
    fun rate(): Double? = if (idleS < 120) null else dips / (idleS / 60.0)

    companion object {
        /** [rates]: dips per minute of the last trips, oldest first. */
        fun finding(rates: List<Double>, mixture: Finding?): Finding? {
            val last = rates.lastOrNull() ?: return null
            val recent = rates.takeLast(3).average()
            val leak = mixture?.title?.contains("Falschluft") == true
            val cause = if (leak) {
                "Da die Gemisch-Diagnose auch Falschluft meldet, zuerst die Unterdruckschläuche prüfen."
            } else {
                "Typisch sind Zündkerzen, Zündkabel oder Zündspule; seltener ein Einspritzventil."
            }
            return when {
                last >= 2.0 || recent >= 1.5 -> Finding(
                    Severity.WARN, "Leerlauf setzt immer wieder kurz aus",
                    "Im warmen Leerlauf bricht die Drehzahl etwa ${f1(last)}-mal pro Minute kurz ein. $cause " +
                        "Zündaussetzer kosten Sprit und können den Kat beschädigen.",
                    "Zündkerzen ansehen (Wechsel etwa alle 60.000 km), Zündkabel auf Risse prüfen. Fehlerspeicher lesen.",
                )
                last >= 1.0 -> Finding(
                    Severity.HINT, "Leerlauf gelegentlich unruhig",
                    "Etwa ${f1(last)} kurze Drehzahleinbrüche pro Minute. $cause",
                    "Weiter beobachten.",
                )
                else -> Finding(
                    Severity.OK, "Leerlauf ruhig",
                    "Keine auffälligen Drehzahleinbrüche (${f1(last)} pro Minute).",
                )
            }
        }

        fun serialize(rates: List<Double>) = rates.joinToString(",") { String.format(Locale.US, "%.2f", it) }
        fun deserialize(s: String?): List<Double> = s?.split(',')?.mapNotNull { it.toDoubleOrNull() }.orEmpty()
    }
}

// ---------- Speedometer against GPS ----------

/**
 * Compares the speed the car reports with GPS on steady stretches. The result tells how far
 * the app's kilometres (and the car's speed signal) are off, e.g. because of other tyre sizes.
 */
class SpeedoCheck(var ratio: Double = 1.0, var seconds: Double = 0.0) {
    private var prevObd: Double? = null

    companion object {
        const val MIN_S = 180.0

        fun deserialize(s: String?): SpeedoCheck {
            val p = s?.split(',')?.mapNotNull { it.toDoubleOrNull() }
            return if (p != null && p.size == 2) SpeedoCheck(p[0], p[1]) else SpeedoCheck()
        }
    }

    fun serialize() = String.format(Locale.US, "%.5f,%.0f", ratio, seconds)

    /** [gpsKmh] only from a fresh, accurate fix (the caller checks age and accuracy). */
    fun add(dtS: Double, obdKmh: Double?, gpsKmh: Double?) {
        val prev = prevObd
        prevObd = obdKmh
        if (obdKmh == null || gpsKmh == null || dtS <= 0 || dtS > 5) return
        if (obdKmh < 40 || gpsKmh < 40) return
        if (prev == null || kotlin.math.abs(obdKmh - prev) > 2) return // only steady driving
        val r = obdKmh / gpsKmh
        if (r !in 0.8..1.25) return // GPS glitch
        val w = minOf(seconds, 3600.0)
        ratio = (ratio * w + r * dtS) / (w + dtS)
        seconds += dtS
    }

    /** Percent the car's speed signal reads above (+) or below (−) GPS; null without enough data. */
    fun deviationPct(): Double? = if (seconds < MIN_S) null else (ratio - 1) * 100

    fun finding(): Finding? {
        val d = deviationPct() ?: return null
        val txt = "Das Auto meldet ${if (d >= 0) "${f1(d)} % mehr" else "${f1(-d)} % weniger"} als GPS " +
            "(gemessen über ${f0(seconds / 60)} Minuten gleichmäßiger Fahrt). "
        return when {
            kotlin.math.abs(d) < 2 -> Finding(
                Severity.OK, "Geschwindigkeitssignal stimmt",
                txt + "Die Kilometer der App sind genau. Die Tachonadel zeigt bei VW meist noch 3–7 % mehr an, das ist erlaubt.",
            )
            else -> Finding(
                Severity.HINT, "Geschwindigkeitssignal weicht ab",
                txt + "Häufig wegen anderer Reifengröße oder abgefahrener Reifen. Die App kann ihre Kilometer, " +
                    "den Verbrauch pro 100 km und die Reichweite um diesen Wert korrigieren.",
            )
        }
    }
}

// ---------- Winter start forecast ----------

/** One measured start of a cold engine: rest voltage, lowest voltage while cranking, outside temperature. */
data class ColdStart(val ms: Long, val restV: Double, val crankV: Double, val tempC: Double) {
    fun serialize() = String.format(Locale.US, "%d,%.2f,%.2f,%.1f", ms, restV, crankV, tempC)

    companion object {
        fun deserialize(s: String?): ColdStart? {
            val p = s?.split(',') ?: return null
            if (p.size != 4) return null
            return try {
                ColdStart(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toDouble())
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

object WinterStart {
    /**
     * Cranking voltage expected at [targetC]: a battery delivers less and the cold oil
     * makes the starter work harder, roughly 0.045 V less per degree colder.
     */
    fun predictCrankV(m: ColdStart, targetC: Double): Double =
        if (targetC >= m.tempC) m.crankV else m.crankV - 0.045 * (m.tempC - targetC)

    fun rating(v: Double) = when {
        v >= 9.6 -> "sicher"
        v >= 9.0 -> "knapp"
        else -> "kritisch"
    }

    /** [forecastMinC]: coldest forecast temperature of the next days, if known. */
    fun finding(m: ColdStart?, forecastMinC: Double?): Finding? {
        m ?: return null
        val lines = StringBuilder()
        lines.append("Gemessen bei ${f0(m.tempC)} °C: Ruhespannung ${f1(m.restV)} V, beim Anlassen ${f1(m.crankV)} V.\n")
        val targets = listOfNotNull(forecastMinC?.takeIf { it < m.tempC }, 0.0, -10.0, -20.0)
            .filter { it < m.tempC }.distinct().sortedDescending()
        var worst: Double? = null
        targets.forEach { t ->
            val v = predictCrankV(m, t)
            if (t == forecastMinC) worst = v
            val tag = if (t == forecastMinC) " (Vorhersage der nächsten Tage)" else ""
            lines.append("Bei ${f0(t)} °C$tag: etwa ${f1(v)} V → ${rating(v)}\n")
        }
        val low = targets.minOrNull()?.let { predictCrankV(m, it) }
        val charge = when {
            m.restV < 12.2 -> "Die Batterie war vor dem Start nur etwa halb voll. Viele Kurzstrecken? Eine längere Fahrt oder ein Ladegerät hilft. "
            m.restV < 12.4 -> "Die Batterie war vor dem Start nicht ganz voll. "
            else -> ""
        }
        val forecastBad = worst?.let { it < 9.6 } == true
        return when {
            forecastBad -> Finding(
                Severity.WARN, "Kälte angesagt: Start könnte knapp werden",
                lines.toString().trim() + "\n" + charge + "Bei unter 9 V beim Anlassen springt der Motor oft nicht mehr an.",
                "Batterie über Nacht laden oder testen lassen. Starthilfekabel einpacken.",
            )
            low != null && low < 9.0 -> Finding(
                Severity.HINT, "Batterie für starken Frost eher schwach",
                lines.toString().trim() + "\n" + charge + "Bei starkem Frost wird es eng.",
                "Vor dem Winter testen lassen (Werkstatt, Baumarkt); Batterien halten meist 5–7 Jahre.",
            )
            else -> Finding(
                Severity.OK, "Batterie startet auch bei Kälte",
                lines.toString().trim() + (if (charge.isNotEmpty()) "\n$charge" else ""),
            )
        }
    }
}
