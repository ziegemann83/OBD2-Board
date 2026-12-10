# OBD2 Board 0.9.6

**Verbrauchs-Karte zeigt jetzt die Strecken**
- Statt grober Kästchen werden die gefahrenen Strecken als Linien gezeichnet, eingefärbt nach Verbrauch.
- Die Farbe geht fließend von grün (sparsam) über gelb nach rot (viel) und wird über einige Sekunden geglättet.
- Auch die Fahrtenkarte einer Aufzeichnung und die Verbrauchskurve auf dem Hauptbildschirm haben jetzt fließende Farben statt harter Stufen.

**Wenn die OttoScreen beim Schlüsselabziehen sofort ausgeht**
- Fahrt, Aufzeichnung und Diagnose-Protokoll werden alle 5 Sekunden gesichert (vorher nur etwa alle 40 Sekunden).
- Beim nächsten Start wird die Fahrt mit Eco-Note und Höchsttemperatur abgeschlossen, und die **Zusammenfassung erscheint sofort**.
- Antwortet das Steuergerät nicht mehr (Zündung aus), endet die Fahrt nach 45 Sekunden statt nach 2 Minuten.
- Meldet die OttoScreen, dass der Strom weg ist, endet sie schon nach 15 Sekunden.
- Das Diagnose-Protokoll zeigt jetzt, was die OttoScreen beim Abschalten meldet.
