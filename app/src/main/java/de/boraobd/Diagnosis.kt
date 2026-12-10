package de.boraobd

import java.util.Locale

/**
 * Cause-finding diagnosis: combines fuel trims per load range, the coolant sensor's
 * behaviour, fault codes and their freeze frames into plain-language advice.
 * Pure logic (no Android), so it is unit-tested.
 */

enum class Severity { OK, HINT, WARN }

data class Finding(val severity: Severity, val title: String, val detail: String, val check: String? = null) {
    fun text(): String = buildString {
        append(
            when (severity) {
                Severity.OK -> "✓ "
                Severity.HINT -> "• "
                Severity.WARN -> "⚠ "
            },
        )
        append(title).append("\n").append(detail)
        check?.let { append("\nPrüfen: ").append(it) }
    }
}

private fun pct(v: Double) = String.format(Locale.GERMANY, "%+.0f %%", v)

// ---------- Mixture by load range ----------

enum class LoadZone(val label: String) { IDLE("Leerlauf"), PART("Teillast"), HIGH("Volllast") }

/**
 * Long-term average of the total fuel correction (short + long term trim) per load range.
 * Only a warm engine in closed loop counts. Positive = the ECU adds fuel (runs lean),
 * negative = it takes fuel away (runs rich). Older data fades out after about half an hour.
 */
class MixtureMap {
    val avg = DoubleArray(3)
    val seconds = DoubleArray(3)

    companion object {
        const val LEAN = 8.0
        const val RICH = -8.0
        const val SEVERE = 15.0
        private const val WEIGHT_CAP_S = 1800.0
        private val MIN_S = doubleArrayOf(120.0, 180.0, 30.0)

        fun zone(rpm: Double?, speedKmh: Double?, mapKpa: Double?, throttlePct: Double?): LoadZone? {
            if (rpm == null || rpm < 400) return null
            if (rpm < 1100 && (speedKmh ?: 0.0) < 3) return LoadZone.IDLE
            if (mapKpa != null) return when {
                mapKpa >= 70 -> LoadZone.HIGH
                mapKpa >= 35 -> LoadZone.PART
                else -> null // overrun or nearly closed throttle
            }
            if (throttlePct != null) return when {
                throttlePct >= 50 -> LoadZone.HIGH
                throttlePct >= 8 -> LoadZone.PART
                else -> null
            }
            return null
        }

        fun deserialize(s: String?): MixtureMap {
            val m = MixtureMap()
            val p = s?.split(',')?.mapNotNull { it.toDoubleOrNull() }
            if (p != null && p.size == 6) for (i in 0..2) {
                m.avg[i] = p[i]
                m.seconds[i] = p[3 + i]
            }
            return m
        }
    }

    fun add(
        dtS: Double, rpm: Double?, speedKmh: Double?, mapKpa: Double?, throttlePct: Double?,
        stftPct: Double?, ltftPct: Double?, fuelStatus: Int?, coolantC: Double?,
    ) {
        if (dtS <= 0 || dtS > 10) return
        if (fuelStatus != null && fuelStatus != 2) return // closed loop only
        if (coolantC == null || coolantC < 75) return
        val lt = ltftPct ?: return
        val trim = lt + (stftPct ?: 0.0)
        val z = zone(rpm, speedKmh, mapKpa, throttlePct)?.ordinal ?: return
        val w = minOf(seconds[z], WEIGHT_CAP_S)
        avg[z] = (avg[z] * w + trim * dtS) / (w + dtS)
        seconds[z] += dtS
    }

    fun known(z: LoadZone) = seconds[z.ordinal] >= MIN_S[z.ordinal]
    fun value(z: LoadZone): Double? = if (known(z)) avg[z.ordinal] else null

    fun serialize(): String = (avg.toList() + seconds.toList()).joinToString(",") { String.format(Locale.US, "%.2f", it) }

    fun reset() {
        avg.fill(0.0)
        seconds.fill(0.0)
    }

    /** The most likely cause, or null while there is not enough data. */
    fun finding(): Finding? {
        val idle = value(LoadZone.IDLE)
        val part = value(LoadZone.PART)
        val high = value(LoadZone.HIGH)
        if (idle == null || part == null) return null
        val values = "Leerlauf ${pct(idle)}, Teillast ${pct(part)}" + (high?.let { ", Volllast ${pct(it)}" } ?: "")
        fun sev(vararg v: Double) = if (v.any { kotlin.math.abs(it) >= SEVERE }) Severity.WARN else Severity.HINT
        return when {
            idle >= LEAN && part < LEAN - 3 -> Finding(
                sev(idle), "Falschluft wahrscheinlich",
                "Im Leerlauf muss das Steuergerät deutlich Kraftstoff zugeben, unter Last kaum ($values). " +
                    "Das passt zu ungemessener Luft, die hinter dem Saugrohrdrucksensor in den Motor gelangt: " +
                    "Im Leerlauf fällt sie stark ins Gewicht, unter Last kaum.",
                "Unterdruckschläuche (auch zum Bremskraftverstärker), Kurbelgehäuseentlüftung, Dichtung am Saugrohr. " +
                    "Bei laufendem Motor vorsichtig Bremsenreiniger auf verdächtige Stellen sprühen: ändert sich die Drehzahl kurz, ist dort das Leck.",
            )
            idle >= LEAN && part >= LEAN && (high == null || high >= LEAN) -> Finding(
                sev(idle, part), "Überall zu mager: zu wenig Kraftstoff",
                "Das Steuergerät muss in allen Bereichen Kraftstoff zugeben ($values). " +
                    "Das spricht eher für zu wenig Benzindruck oder verschmutzte Einspritzdüsen als für Falschluft.",
                "Kraftstofffilter (wird oft vergessen), Benzinpumpe/Druckregler (Druck messen lassen), Einspritzdüsen. " +
                    "Seltener: Saugrohrdrucksensor misst zu wenig.",
            )
            high != null && high >= LEAN && idle < LEAN && part < LEAN -> Finding(
                sev(high), "Nur unter Volllast zu mager",
                "Bei viel Gas fehlt Kraftstoff, im Rest ist alles normal ($values). Typisch für eine schwache Benzinpumpe oder einen zugesetzten Filter.",
                "Kraftstofffilter tauschen, Fördermenge der Benzinpumpe prüfen lassen.",
            )
            idle <= RICH && part <= RICH -> Finding(
                sev(idle, part), "Überall zu fett: Motor bekommt zu viel Kraftstoff",
                "Das Steuergerät muss überall Kraftstoff wegnehmen ($values). Das kostet Sprit und schadet auf Dauer dem Kat.",
                "Lambdasonde vor dem Kat (gealtert, Lambda-Test in der App), undichtes Einspritzventil, " +
                    "Benzindruckregler, hängendes Aktivkohlefilter-Ventil (N80).",
            )
            idle <= RICH && part > RICH -> Finding(
                sev(idle), "Nur im Leerlauf zu fett",
                "Im Leerlauf nimmt das Steuergerät Kraftstoff weg, unter Last nicht ($values). " +
                    "Typisch für zusätzlichen Kraftstoff, der im Leerlauf stark ins Gewicht fällt.",
                "Aktivkohlefilter-Ventil N80 (hängt offen, Tankdämpfe strömen dauernd ein), tropfendes Einspritzventil.",
            )
            else -> Finding(
                Severity.OK, "Gemisch in Ordnung",
                "Die Korrektur des Steuergeräts liegt in allen Bereichen im normalen Rahmen ($values).",
            )
        }
    }
}

// ---------- Coolant temperature sensor (G62) and thermostat ----------

/**
 * Watches the coolant temperature over one trip. The ECU's reading comes from G62:
 * when it reads too cold, the engine runs rich all the time and uses more fuel.
 */
class CoolantSensorCheck {
    var jumps = 0
        private set
    var maxC: Double? = null
        private set
    var drivingS = 0.0
        private set
    private var prev: Double? = null
    private var startCoolant: Double? = null
    private var startIat: Double? = null

    fun reset() {
        jumps = 0; maxC = null; drivingS = 0.0; prev = null; startCoolant = null; startIat = null
    }

    fun update(dtS: Double, coolantC: Double?, iatC: Double?, speedKmh: Double?) {
        if (coolantC == null) return
        if (startCoolant == null) {
            startCoolant = coolantC
            startIat = iatC
        }
        prev?.let { p ->
            // A real engine cannot change its coolant temperature by 8 °C within 3 s
            if (dtS in 0.0..3.0 && kotlin.math.abs(coolantC - p) >= 8) jumps++
        }
        prev = coolantC
        maxC = maxOf(maxC ?: coolantC, coolantC)
        if ((speedKmh ?: 0.0) >= 20 && dtS in 0.0..10.0) drivingS += dtS
    }

    fun finding(): Finding? {
        val max = maxC ?: return null
        val sc = startCoolant
        val si = startIat
        return when {
            jumps >= 2 -> Finding(
                Severity.WARN, "Temperaturwert springt ($jumps×)",
                "Die Kühlmitteltemperatur hat sich mehrmals sprunghaft geändert. Das kann kein echter Motor. " +
                    "Meist ist der Kühlmittel-Temperaturgeber G62 oder sein Stecker defekt. Das Steuergerät rechnet dann zeitweise " +
                    "mit kaltem Motor: mehr Verbrauch, unruhiger Leerlauf.",
                "Stecker am G62 (am Kühlmittelflansch am Zylinderkopf) auf Korrosion prüfen. Der Geber kostet etwa 10–25 €.",
            )
            drivingS >= 15 * 60 && max < 75 -> Finding(
                Severity.WARN, "Motor wird nicht warm (höchstens ${max.toInt()} °C)",
                "Nach über 15 Minuten Fahrt meldet das Steuergerät höchstens ${max.toInt()} °C. " +
                    "Entweder hängt das Thermostat offen, oder der G62 meldet zu kalt. Beides erhöht den Verbrauch deutlich, " +
                    "weil der Motor im Warmlauf-Modus bleibt.",
                "Mit der Temperaturanzeige im Tacho vergleichen: Steht sie in der Mitte (90 °C), ist der G62 schuld (10–25 €). " +
                    "Bleibt auch sie tief, ist es das Thermostat (15–40 €).",
            )
            drivingS >= 15 * 60 && max < 85 -> Finding(
                Severity.HINT, "Motor bleibt eher kühl (höchstens ${max.toInt()} °C)",
                "Betriebstemperatur ist beim Bora etwa 90 °C. Bei Kälte und Autobahn kann ${max.toInt()} °C noch normal sein, " +
                    "bleibt es dauerhaft so, öffnet das Thermostat vermutlich zu früh.",
                "Bei der nächsten längeren Fahrt beobachten; Tachoanzeige vergleichen.",
            )
            sc != null && si != null && sc < si - 10 -> Finding(
                Severity.HINT, "Temperaturgeber meldet beim Start zu kalt",
                "Beim Start meldete das Kühlmittel ${sc.toInt()} °C, die Ansaugluft aber ${si.toInt()} °C. " +
                    "Ein stehender Motor ist nie deutlich kälter als die Luft. Der G62 meldet vermutlich zu kalt.",
                "Beobachten. Kommt das öfter vor, G62 tauschen (10–25 €).",
            )
            drivingS >= 10 * 60 -> Finding(
                Severity.OK, "Temperaturgeber und Thermostat unauffällig",
                "Höchsttemperatur dieser Fahrt: ${max.toInt()} °C, keine Sprünge.",
            )
            else -> null
        }
    }
}

// ---------- Fault codes: likely causes for VW Bora 1.4 16V (APE) and Octavia 1U 1.6 ----------

data class DtcAdvice(val cause: String, val check: String, val cost: String? = null)

object DtcKnowledge {
    private val G62 = DtcAdvice(
        "Kühlmittel-Temperaturgeber G62 oder sein Stecker (beim Bora ein häufiger Fehler)",
        "Stecker auf Korrosion prüfen, Geber tauschen. Ein falscher Wert erhöht den Verbrauch.",
        "Geber 10–25 € plus etwas Kühlmittel",
    )
    private val MAP_IAT = DtcAdvice(
        "Saugrohrdruck- und Ansauglufttemperatur-Geber (ein Bauteil am Saugrohr) oder Stecker",
        "Stecker und Kabel prüfen, Sensor reinigen oder tauschen",
        "Sensor 30–80 €",
    )
    private val THROTTLE = DtcAdvice(
        "Drosselklappensteuereinheit: verschmutzt oder Potentiometer verschlissen",
        "Drosselklappe reinigen, danach Grundeinstellung (Anlernen) mit VCDS oder in der Werkstatt",
        "Reinigen fast kostenlos, neu 100–250 €",
    )
    private val LAMBDA_FRONT = DtcAdvice(
        "Lambdasonde vor dem Kat gealtert, Kabel oder Stecker",
        "Lambda-Test in der App (Fahrzeug-Check), Stecker prüfen",
        "Sonde 40–120 €",
    )
    private val LAMBDA_HEATER = DtcAdvice(
        "Heizung der Lambdasonde defekt (Sonde) oder ihre Sicherung",
        "Sicherung prüfen, sonst Sonde tauschen",
        "Sonde 40–120 €",
    )
    private val LAMBDA_REAR = DtcAdvice(
        "Lambdasonde hinter dem Kat oder ihr Stecker",
        "Stecker prüfen; die hintere Sonde beeinflusst den Verbrauch kaum, aber die AU",
        "Sonde 40–100 €",
    )
    private val EVAP = DtcAdvice(
        "Aktivkohlefilter-Ventil N80, ein Schlauch dorthin oder der Tankdeckel",
        "Tankdeckel richtig zu? Schläuche am N80 prüfen, Ventil durchpusten (stromlos geschlossen)",
        "N80 15–40 €",
    )
    private val VOLTAGE = DtcAdvice(
        "Bordspannung: Batterie, Lichtmaschine/Regler oder Masseband",
        "Fahrzeug-Check → Batterie in der App, Massebänder prüfen",
    )

    private val TABLE: Map<String, DtcAdvice> = buildMap {
        put("P0300", DtcAdvice(
            "Zündkerzen verschlissen, Zündkabel oder Zündspule; seltener Falschluft oder eine Einspritzdüse",
            "Zündkerzen ansehen (Wechsel etwa alle 60.000 km), Zündkabel auf Risse und Feuchtigkeit prüfen",
            "Kerzen 20–40 €, Kabelsatz 30–60 €, Zündspule 40–90 €",
        ))
        for (cyl in 1..4) put("P030$cyl", DtcAdvice(
            "Zündkerze, Zündkabel oder Ausgang der Zündspule für Zylinder $cyl; seltener dessen Einspritzventil",
            "Kerze und Kabel von Zylinder $cyl mit einem Nachbarzylinder tauschen: wandert der Fehler mit, ist das getauschte Teil defekt",
            "Kerze 5–10 €, Kabel 10–20 €, Zündspule 40–90 €",
        ))
        put("P0171", DtcAdvice(
            "Motor läuft zu mager: Falschluft, zu wenig Benzindruck oder Saugrohrdrucksensor",
            "Gemisch-Diagnose in der App ansehen: Sie trennt nach Leerlauf und Last",
        ))
        put("P0172", DtcAdvice(
            "Motor läuft zu fett: Lambdasonde, undichtes Einspritzventil, Benzindruckregler oder Aktivkohlefilter-Ventil N80",
            "Gemisch-Diagnose und Lambda-Test in der App",
        ))
        for (c in listOf("P0130", "P0131", "P0132", "P0133", "P0134")) put(c, LAMBDA_FRONT)
        for (c in listOf("P0135", "P0141")) put(c, LAMBDA_HEATER)
        for (c in listOf("P0136", "P0137", "P0138", "P0139", "P0140")) put(c, LAMBDA_REAR)
        put("P0420", DtcAdvice(
            "Katalysator verschlissen, seltener nur die Lambdasonde hinter dem Kat",
            "Erst Zündaussetzer und zu fettes Gemisch ausschließen (die zerstören den Kat). Kat-Check in der App",
            "Kat 150–400 € (Nachbau)",
        ))
        for (c in listOf("P0115", "P0116", "P0117", "P0118", "P0125")) put(c, G62)
        put("P0128", DtcAdvice(
            "Thermostat öffnet zu früh (hängt offen), seltener G62",
            "Temperaturanzeige im Tacho beobachten: erreicht sie die Mitte nicht, ist es das Thermostat",
            "Thermostat 15–40 € plus Kühlmittel",
        ))
        for (c in listOf("P0105", "P0106", "P0107", "P0108", "P0110", "P0111", "P0112", "P0113")) put(c, MAP_IAT)
        for (c in listOf("P0120", "P0121", "P0122", "P0123", "P0220", "P0221", "P0222", "P0223", "P0638")) put(c, THROTTLE)
        for (c in listOf("P0505", "P0506", "P0507")) put(c, DtcAdvice(
            "Leerlaufregelung: verschmutzte Drosselklappe oder Falschluft",
            "Drosselklappe reinigen und anlernen; Gemisch-Diagnose auf Falschluft prüfen",
        ))
        for (c in listOf("P0335", "P0336")) put(c, DtcAdvice(
            "Geber für Motordrehzahl (G28) oder sein Kabel. Folge: Motor geht aus oder springt nicht an",
            "Stecker prüfen, Geber tauschen",
            "Geber 20–50 €",
        ))
        for (c in listOf("P0340", "P0341")) put(c, DtcAdvice(
            "Hallgeber an der Nockenwelle (G40); selten ist der Zahnriemen übergesprungen",
            "Stecker prüfen. Zahnriemen-Stand prüfen lassen, wenn der Motor schlecht läuft",
            "Geber 20–60 €",
        ))
        for (c in listOf("P0325", "P0326", "P0327", "P0328")) put(c, DtcAdvice(
            "Klopfsensor (G61), sein Stecker oder falsches Anzugsmoment",
            "Stecker prüfen, Sensor mit 20 Nm festziehen",
            "Sensor 20–50 €",
        ))
        for (c in listOf("P0440", "P0441", "P0442", "P0443", "P0455", "P0456")) put(c, EVAP)
        for (c in listOf("P0560", "P0562", "P0563")) put(c, VOLTAGE)
        put("P0700", DtcAdvice(
            "Das Automatik-Getriebesteuergerät hat einen eigenen Fehler gespeichert",
            "Getriebe-Steuergerät auslesen lassen (geht nur mit VCDS oder in der Werkstatt)",
        ))
        for (c in listOf("P0601", "P0602", "P0603", "P0604", "P0605", "P0606")) put(c, DtcAdvice(
            "Motorsteuergerät meldet einen internen Fehler; oft nach Spannungseinbrüchen",
            "Fehler löschen und beobachten. Kommt er wieder, Steuergerät prüfen lassen",
        ))
    }

    fun advice(code: String): DtcAdvice? = TABLE[code.uppercase()]

    private fun num(s: String): Double? =
        Regex("-?\\d+([.,]\\d+)?").find(s)?.value?.replace(',', '.')?.toDoubleOrNull()

    /** "aufgetreten bei kaltem Motor (35 °C), unter Last, 2400 U/min, 80 km/h". */
    fun context(freeze: FreezeFrame?): String? {
        val vals = freeze?.values ?: return null
        fun v(pid: Int) = vals.firstOrNull { it.pid == pid }?.let { num(it.value) }
        val coolant = v(0x05)
        val rpm = v(0x0C)
        val speed = v(0x0D)
        val load = v(0x04)
        val map = v(0x0B)
        val parts = ArrayList<String>()
        coolant?.let {
            parts += when {
                it < 60 -> "bei kaltem Motor (${it.toInt()} °C)"
                it < 80 -> "bei halb warmem Motor (${it.toInt()} °C)"
                else -> "bei warmem Motor (${it.toInt()} °C)"
            }
        }
        val idle = rpm != null && rpm < 1100 && (speed ?: 0.0) < 3
        when {
            idle -> parts += "im Leerlauf"
            (load ?: 0.0) >= 60 || (map ?: 0.0) >= 70 -> parts += "unter Last"
            load != null || map != null -> parts += "bei Teillast"
        }
        if (!idle) rpm?.let { parts += "${it.toInt()} U/min" }
        speed?.takeIf { it >= 3 }?.let { parts += "${it.toInt()} km/h" }
        return if (parts.isEmpty()) null else "aufgetreten " + parts.joinToString(", ")
    }

    /** Full explanation for one code, linking freeze frame and the other diagnoses. */
    fun explain(code: String, freeze: FreezeFrame?, mixture: Finding?, coolant: Finding?): String {
        val sb = StringBuilder()
        val a = advice(code)
        if (freeze != null && (freeze.dtc == null || freeze.dtc.equals(code, true))) {
            context(freeze)?.let { sb.append("  ").append(it).append("\n") }
            val c = freeze.values.firstOrNull { it.pid == 0x05 }?.let { num(it.value) }
            if (code.startsWith("P030") && c != null && c < 60) {
                sb.append("  Bei kaltem Motor sprechen Aussetzer oft für Zündkabel oder Kerzen (Feuchtigkeit, Kriechströme).\n")
            }
        }
        if (a != null) {
            sb.append("  Wahrscheinlich: ").append(a.cause).append("\n")
            sb.append("  Zuerst prüfen: ").append(a.check).append("\n")
            a.cost?.let { sb.append("  Kosten etwa: ").append(it).append(" (Teile)\n") }
        }
        if ((code == "P0171" || code == "P0172") && mixture != null && mixture.severity != Severity.OK) {
            sb.append("  Passend dazu die Gemisch-Diagnose: ").append(mixture.title).append("\n")
        }
        if (code in listOf("P0115", "P0116", "P0117", "P0118", "P0125", "P0128") && coolant != null && coolant.severity != Severity.OK) {
            sb.append("  Passend dazu: ").append(coolant.title).append("\n")
        }
        return sb.toString()
    }
}
