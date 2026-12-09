package de.boraobd

import java.util.Locale

enum class Level { INFO, WARN, ALARM }

data class Advice(val text: String, val level: Level)

/** Warnings and driving tips from the live values. */
object Advisor {
    private fun f(v: Double) = String.format(Locale.GERMANY, "%+.0f", v)

    /** Most important warning, or null. */
    fun warning(s: EngineSample): Advice? {
        val rpm = s.rpm ?: 0.0
        val coolant = s.coolantC
        if (s.milOn == true) {
            val n = s.dtcCount ?: 0
            return Advice("Motorkontrollleuchte: $n Fehler gespeichert – „Fehler“ tippen", Level.ALARM)
        }
        if (coolant != null && coolant >= 105) {
            return Advice("Kühlwasser zu heiß (${coolant.toInt()} °C) – anhalten!", Level.ALARM)
        }
        if (s.voltage != null && rpm > 500 && s.voltage < 13.0) {
            return Advice(
                "Batterie lädt nicht (${String.format(Locale.GERMANY, "%.1f", s.voltage)} V) – Lichtmaschine prüfen",
                Level.ALARM,
            )
        }
        if (coolant != null && coolant < 70 && rpm > 3000) {
            return Advice("Motor kalt – nicht über 3000 U/min drehen", Level.ALARM)
        }
        val closedLoop = s.fuelStatus == null || s.fuelStatus == 2
        if (coolant != null && coolant >= 80 && rpm > 500 && closedLoop && (s.stftPct != null || s.ltftPct != null)) {
            val total = (s.stftPct ?: 0.0) + (s.ltftPct ?: 0.0)
            if (total > 12) return Advice("Gemisch mager (${f(total)} %) – Falschluft oder Lambdasonde prüfen", Level.WARN)
            if (total < -12) return Advice("Gemisch fett (${f(total)} %) – Lambdasonde oder Einspritzdüsen prüfen", Level.WARN)
        }
        if (coolant != null && coolant < 70 && rpm > 300) {
            return Advice("Motor noch kalt (${coolant.toInt()} °C) – schonend fahren", Level.INFO)
        }
        return null
    }

    /** Green tip line. */
    fun tip(s: EngineSample, fuelCut: Boolean): String? {
        if (fuelCut) return "Schubabschaltung – 0 Verbrauch"
        val rpm = s.rpm ?: return null
        val map = s.mapKpa ?: return null
        val speed = s.speedKmh ?: return null
        if (rpm > 2800 && map < 55 && speed > 25 && (s.coolantC ?: 90.0) >= 70) {
            return "Tipp: früher hochschalten spart Sprit"
        }
        return null
    }
}
