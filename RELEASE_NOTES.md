# OBD2 Board 1.0.1

**Gegen Hänger**
- **Wächter für die Adapter-Verbindung:** Antwortet der Adapter über eine Minute lang gar nicht mehr
  (z. B. weil die Bluetooth-Verbindung halb tot ist), baut die App die Verbindung von selbst neu auf,
  statt mit eingefrorenen Werten stehen zu bleiben.
- **Sicherung in Google Drive läuft im Hintergrund.** Vorher konnte das Schreiben nach einer Fahrt die
  Bedienung einige Sekunden blockieren. Außerdem wurde beim Einrichten doppelt gesichert.
- **Hänger-Melder:** Reagiert die Oberfläche länger als 4 Sekunden nicht, schreibt die App ins
  Diagnose-Protokoll, wo sie gerade hängt, und später, wie lange es gedauert hat. Abstürze landen dort ebenfalls.
  Wenn es wieder hängt: Diagnose-Protokoll → „In Ordner“ oder Teilen, dann lässt sich die Stelle gezielt beheben.
