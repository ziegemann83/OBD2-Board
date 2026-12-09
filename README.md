# Bora OBD – Momentanverbrauch

Android-App für die Ottocast OttoScreen AI (läuft auf jedem Android ab 7.0) mit
einem ELM327-Bluetooth-Adapter (z. B. Ricokey).

## Was sie zeigt
- Momentanverbrauch groß in **l/100 km** (im Stand in **l/h**), Farbbalken grün/gelb/rot
- Schubabschaltung wird erkannt (0 l)
- Durchschnitt, Strecke und Liter seit Reset
- Geschwindigkeit, Drehzahl, Kühlwassertemperatur, Batteriespannung (rot unter 13 V bei laufendem Motor)

## Berechnung
- Mit Luftmassenmesser (PID 0x10): Luftmasse direkt vom Auto.
- Ohne (z. B. Bora 1.4 16V APE): aus Saugrohrdruck, Drehzahl, Ansauglufttemperatur und Hubraum.
- Kraftstoff = Luft / 14,7 × Gemischkorrektur (Kurz- + Langzeit-Trim) × Korrekturfaktor.

## Korrekturfaktor einstellen
1. Volltanken, „Trip ↺“ drücken.
2. Normal fahren, wieder volltanken.
3. Faktor neu = Faktor alt × (getankte Liter / Liter in der App).
4. Mit „−“ / „+“ einstellen.

## Erste Schritte
1. Adapter einstecken, Zündung an.
2. In den Bluetooth-Einstellungen koppeln (PIN meist 1234 oder 0000).
3. App öffnen, „Adapter“ tippen, Adapter wählen. Danach verbindet sie sich automatisch.
4. Ohne Auto ausprobieren: „Demo“.

## APK
Jeder Push auf `main` baut die APK per GitHub Actions und legt sie unter
Releases → „latest“ als `bora-obd.apk` ab.
