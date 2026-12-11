# OBD2 Board 1.1.0

## Einstellungen in Gruppen
⚙ hat jetzt Reiter oben: **Fahrzeug · Allgemein · Sicherung · Sprit & Tank · Telegram**. Die App merkt sich den zuletzt offenen Reiter.

## Schneller verbunden nach „Zündung an“
- Die App sucht den Adapter in den ersten Versuchen alle 2 Sekunden statt alle 17 Sekunden.
- Findet der Adapter seine Bluetooth-Dienste beim ersten Mal nicht („Dienste nicht gefunden“), versucht die App es sofort ein zweites Mal.
- Ist das Auto länger aus, wird seltener gesucht (5 s, später 15 s).

## Kleinere Diagnose-Dateien
- Nach einer Fahrt enthält das Protokoll nur noch diese Fahrt statt der ganzen Vorgeschichte.
- Routine-Abfragen werden zusammengefasst (pro Wert ein Messpunkt alle 10 s und eine Zusammenfassung pro Minute). Fehler, „NO DATA“ und Meldungen bleiben vollständig.
- Die Dateien werden dadurch etwa zehnmal kleiner – schneller in Drive und Telegram.
