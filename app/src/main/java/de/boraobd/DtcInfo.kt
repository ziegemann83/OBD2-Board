package de.boraobd

/** German descriptions of common OBD2 fault codes (focus: VW/Skoda petrol engines). */
object DtcInfo {
    private val TEXT = mapOf(
        "P0100" to "Luftmassenmesser – Fehlfunktion",
        "P0101" to "Luftmassenmesser – unplausibles Signal",
        "P0102" to "Luftmassenmesser – Signal zu klein",
        "P0103" to "Luftmassenmesser – Signal zu groß",
        "P0105" to "Saugrohrdrucksensor – Fehlfunktion",
        "P0106" to "Saugrohrdrucksensor – unplausibles Signal",
        "P0107" to "Saugrohrdrucksensor – Signal zu klein",
        "P0108" to "Saugrohrdrucksensor – Signal zu groß",
        "P0110" to "Ansauglufttemperaturgeber – Fehlfunktion",
        "P0112" to "Ansauglufttemperaturgeber – Signal zu klein",
        "P0113" to "Ansauglufttemperaturgeber – Signal zu groß",
        "P0115" to "Kühlmitteltemperaturgeber – Fehlfunktion",
        "P0116" to "Kühlmitteltemperaturgeber – unplausibles Signal",
        "P0117" to "Kühlmitteltemperaturgeber – Signal zu klein",
        "P0118" to "Kühlmitteltemperaturgeber – Signal zu groß",
        "P0120" to "Drosselklappenpotentiometer – Fehlfunktion",
        "P0121" to "Drosselklappenpotentiometer – unplausibles Signal",
        "P0122" to "Drosselklappenpotentiometer – Signal zu klein",
        "P0123" to "Drosselklappenpotentiometer – Signal zu groß",
        "P0125" to "Kühlmitteltemperatur zu niedrig für Regelung (Thermostat?)",
        "P0128" to "Thermostat – Kühlmitteltemperatur unter Regeltemperatur",
        "P0130" to "Lambdasonde vor Kat (Bank 1) – Fehlfunktion",
        "P0131" to "Lambdasonde vor Kat – Spannung zu klein",
        "P0132" to "Lambdasonde vor Kat – Spannung zu groß",
        "P0133" to "Lambdasonde vor Kat – reagiert zu langsam",
        "P0134" to "Lambdasonde vor Kat – keine Aktivität",
        "P0135" to "Lambdasonde vor Kat – Heizung defekt",
        "P0136" to "Lambdasonde nach Kat – Fehlfunktion",
        "P0137" to "Lambdasonde nach Kat – Spannung zu klein",
        "P0138" to "Lambdasonde nach Kat – Spannung zu groß",
        "P0140" to "Lambdasonde nach Kat – keine Aktivität",
        "P0141" to "Lambdasonde nach Kat – Heizung defekt",
        "P0170" to "Gemischadaption – Fehlfunktion",
        "P0171" to "Gemisch zu mager (Falschluft, Lambdasonde, Benzindruck)",
        "P0172" to "Gemisch zu fett (Lambdasonde, Einspritzdüse, Luftfilter)",
        "P0201" to "Einspritzventil Zylinder 1 – Stromkreis",
        "P0202" to "Einspritzventil Zylinder 2 – Stromkreis",
        "P0203" to "Einspritzventil Zylinder 3 – Stromkreis",
        "P0204" to "Einspritzventil Zylinder 4 – Stromkreis",
        "P0230" to "Kraftstoffpumpe – Stromkreis",
        "P0300" to "Zündaussetzer – mehrere Zylinder",
        "P0301" to "Zündaussetzer Zylinder 1",
        "P0302" to "Zündaussetzer Zylinder 2",
        "P0303" to "Zündaussetzer Zylinder 3",
        "P0304" to "Zündaussetzer Zylinder 4",
        "P0325" to "Klopfsensor 1 – Stromkreis",
        "P0327" to "Klopfsensor 1 – Signal zu klein",
        "P0328" to "Klopfsensor 1 – Signal zu groß",
        "P0335" to "Kurbelwellensensor (Motordrehzahlgeber) – Fehlfunktion",
        "P0336" to "Kurbelwellensensor – unplausibles Signal",
        "P0340" to "Nockenwellensensor (Hallgeber) – Fehlfunktion",
        "P0341" to "Nockenwellensensor – unplausibles Signal",
        "P0351" to "Zündspule Zylinder 1 – Stromkreis",
        "P0352" to "Zündspule Zylinder 2 – Stromkreis",
        "P0353" to "Zündspule Zylinder 3 – Stromkreis",
        "P0354" to "Zündspule Zylinder 4 – Stromkreis",
        "P0400" to "Abgasrückführung – Fehlfunktion",
        "P0401" to "Abgasrückführung – Durchfluss zu gering",
        "P0402" to "Abgasrückführung – Durchfluss zu groß",
        "P0410" to "Sekundärluftsystem – Fehlfunktion",
        "P0411" to "Sekundärluftsystem – Durchfluss falsch",
        "P0420" to "Katalysator – Wirkung unter Schwellwert",
        "P0440" to "Tankentlüftung (Aktivkohlefilter) – Fehlfunktion",
        "P0441" to "Tankentlüftung – Durchfluss falsch",
        "P0442" to "Tankentlüftung – kleines Leck",
        "P0443" to "Tankentlüftungsventil – Stromkreis",
        "P0455" to "Tankentlüftung – großes Leck (Tankdeckel?)",
        "P0500" to "Geschwindigkeitssignal – Fehlfunktion",
        "P0501" to "Geschwindigkeitssignal – unplausibel",
        "P0505" to "Leerlaufregelung – Fehlfunktion",
        "P0506" to "Leerlaufdrehzahl zu niedrig",
        "P0507" to "Leerlaufdrehzahl zu hoch (Falschluft?)",
        "P0560" to "Bordspannung – Fehlfunktion",
        "P0562" to "Bordspannung zu niedrig",
        "P0563" to "Bordspannung zu hoch",
        "P0600" to "Datenbus (CAN) – Fehlfunktion",
        "P0601" to "Motorsteuergerät – Prüfsummenfehler",
        "P0603" to "Motorsteuergerät – interner Speicherfehler",
        "P0604" to "Motorsteuergerät – RAM-Fehler",
        "P0605" to "Motorsteuergerät – ROM-Fehler",
        "P0638" to "Drosselklappensteller – Regelbereich",
        "P0700" to "Getriebesteuerung meldet Fehler",
        "P1545" to "Drosselklappensteuerung – Fehlfunktion (VW)",
        "P1550" to "Drosselklappensteuerung – Strom zu hoch (VW)",
        "P1555" to "Ladedruck – Regelgrenze überschritten (VW)",
        "P1570" to "Steuergerät gesperrt – Wegfahrsperre (VW)",
        "P1602" to "Versorgungsspannung Klemme 30 zu klein (VW)",
        "P1626" to "Datenbus Antrieb – fehlende Botschaft vom Getriebe (VW)",
        "P1690" to "Fehlerlampe (MIL) – Fehlfunktion (VW)",
    )

    fun describe(code: String): String {
        TEXT[code]?.let { return it }
        if (code.length != 5) return "Unbekannter Code"
        if (code[0] != 'P') return when (code[0]) {
            'B' -> "Karosserie-Code (nicht Motor)"
            'C' -> "Fahrwerk-Code (ABS/ESP)"
            else -> "Netzwerk-Code (Datenbus)"
        }
        if (code[1] == '1' || code[1] == '3') return "Herstellerspezifischer Code – in VW-Liste nachschlagen"
        return when (code[2]) {
            '0', '1' -> "Luft-/Kraftstoffmessung"
            '2' -> "Einspritzung"
            '3' -> "Zündung / Zündaussetzer"
            '4' -> "Abgasreinigung"
            '5' -> "Geschwindigkeit / Leerlauf"
            '6' -> "Steuergerät / Ausgänge"
            else -> "Getriebe"
        }
    }
}
