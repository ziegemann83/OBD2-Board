# OBD2 Board – Momentanverbrauch

Android-App für die Ottocast OttoScreen AI (läuft auf jedem Android ab 7.0) mit
einem ELM327-Bluetooth-Adapter (z. B. Ricokey).

## Was sie kann
- **Momentanverbrauch** groß in l/100 km (im Stand l/h), Farbbalken und Verlauf der letzten 5 Minuten
- Schubabschaltung wird erkannt (0 l)
- **Diese Fahrt:** km, Liter, Ø und **Kosten** in €
- **Fahrtenbuch:** jede Fahrt wird automatisch gespeichert (Ende = Motor 2 Minuten aus),
  Auswertung Woche / Monat / gesamt, Export als CSV
- **Spritpreis automatisch:** E5-Durchschnitt der letzten 7 Tage aus den Tankstellen im Umkreis
  von 10 km (Daten der Markttransparenzstelle über Tankerkönig, kostenloser API-Schlüssel nötig)
- **Reichweite** nach dem Volltanken; aus dem Tankbeleg schlägt die App einen Korrekturfaktor vor
- **Fehlerspeicher** lesen und löschen, mit deutscher Erklärung; Motorkontrollleuchte wird überwacht
- **Warnungen** (mit Ton): Kühlwasser zu heiß, Batterie lädt nicht, Motor kalt und hohe Drehzahl,
  Gemisch zu mager/fett (Falschluft, Lambdasonde)
- **Spartipp:** „früher hochschalten“
- Geschwindigkeit, Drehzahl, Kühlwassertemperatur, Batteriespannung

## Spritpreis einrichten
1. Auf https://creativecommons.tankerkoenig.de kostenlos einen API-Schlüssel beantragen.
2. In der App ⚙ tippen, Schlüssel eintragen, „Spritpreis automatisch“ anhaken.
3. Die App braucht Internet (WLAN/Hotspot) und den ungefähren Standort. Sie fragt alle 3 Stunden ab
   und bildet den Durchschnitt der letzten 7 Tage. Ohne Daten nimmt sie den manuellen Preis.

## Berechnung
- Mit Luftmassenmesser (PID 0x10): Luftmasse direkt vom Auto.
- Ohne (z. B. Bora 1.4 16V APE): aus Saugrohrdruck, Drehzahl, Ansauglufttemperatur und Hubraum.
- Kraftstoff = Luft / 14,7 × Gemischkorrektur (Kurz- + Langzeit-Trim) × Korrekturfaktor.

## Korrekturfaktor
1. Volltanken, „Tanken“ tippen, Liter eingeben (setzt den Startpunkt).
2. Normal fahren, wieder volltanken, „Tanken“ tippen, Liter eingeben.
3. Die App schlägt den neuen Faktor vor. Von Hand geht es unter ⚙.

## Erste Schritte
1. Adapter einstecken, Zündung an.
2. In den Bluetooth-Einstellungen koppeln (PIN meist 1234 oder 0000).
3. App öffnen, „Adapter“ tippen, Adapter wählen. Danach verbindet sie sich automatisch.
4. Ohne Auto ausprobieren: „Demo“.

## APK
Jeder Push auf `main` baut die APK per GitHub Actions und legt sie unter
Releases → neueste Version (v…) als `obd2-board.apk` ab.

## Neu in 0.4.0

- Hintergrunddienst mit Benachrichtigung, Autostart beim Einschalten der OttoScreen
- Schwebende Verbrauchsanzeige über CarPlay (Einstellungen → „Schwebende Verbrauchsanzeige“, Android fragt nach „Über anderen Apps einblenden“)
- Mehr-Menü: Live-Werte, AU-/TÜV-Check, Wartung, 0–100 km/h, Statistik, Diagnose-Protokoll
- Automatische Fahrzeugerkennung (über die Fahrgestellnummer oder die vom Steuergerät unterstützten Werte)

**Wenn etwas nicht klappt:** Mehr → Diagnose-Protokoll → Teilen und das Protokoll schicken.

## Neu in 0.5.0

- Fahrzeug-Check: Thermostat, Batterie/Lichtmaschine, Lambda-Test, Kurzstrecken
- Tankstellen in der Nähe mit Navigation, Preisalarm
- Eco-Note pro Fahrt, Sprachansagen, Datensicherung

## Updates (ab 0.6.0)

Die App sucht einmal am Tag selbst nach einer neuen Version auf GitHub (Mehr → „Nach Updates suchen“ geht auch von Hand). Beim ersten Update fragt Android einmal, ob die App Updates installieren darf.

Direkter Download der aktuellen Version: https://github.com/ziegemann83/OBD2-Board/releases/latest/download/obd2-board.apk

## Neu in 0.7.0

- Aufzeichnung jeder Fahrt mit Diagrammen und GPS-Karte (OpenStreetMap), Export als CSV und GPX
- Ganganzeige und Schalttipp, frei wählbare Kacheln (lange drücken)
- Freeze Frame beim Fehlerlesen, Adapter-Check

Kartendaten © OpenStreetMap-Mitwirkende.

## Neu in 0.8.0
- Leerlauf-Check, Motorgesundheit über Zeit, Fehler-Historie, Ölwechsel nach Belastung, HU-Erinnerung
- Spar-Trainer, Gegner (beste Fahrt auf der Strecke), Meine Strecken, Verbrauchs-Karte
- Tank-Assistent, Monatsbudget, Begrüßung, Zusammenfassung beim Abstellen (als Bild teilen, Kosten teilen)
- Nachtmodus, Schaltblitz, Fahrtenbuch fürs Finanzamt, automatische Sicherung
- Leistungsmessung (0–100, 80–120, Viertelmeile), Erfolge
- WLAN- und Bluetooth-LE-Adapter
