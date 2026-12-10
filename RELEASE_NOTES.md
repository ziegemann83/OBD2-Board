# OBD2 Board 1.0.2

**Behoben: Werte blieben minutenlang stehen**

Das Diagnose-Protokoll der Testfahrt hat die Ursache gezeigt: Das Motorsteuergerät des Bora
(K-Leitung, ISO 9141-2) bricht die Verbindung während der Fahrt ab und zu ab. Danach antwortete
es nur noch mit „NO DATA“, und der Adapter baute die Verbindung nicht von selbst neu auf. Die App
zeigte so lange die letzten Werte weiter an – bis zu 7 Minuten lang – und zählte mit diesen
alten Werten Kilometer weiter.

- Antwortet das Steuergerät zwei Runden lang nicht, baut die App die Verbindung zum Steuergerät
  sofort neu auf (dauert etwa 3 Sekunden).
- Alte Werte werden dabei verworfen, statt eingefroren angezeigt und mitgezählt zu werden.
- Im Diagnose-Protokoll steht jeder Neuaufbau als „Bus wird neu initialisiert“.
