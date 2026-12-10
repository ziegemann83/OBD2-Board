## OBD2 Board 0.9.2

**Bessere Verbindung zum Motorsteuergerät (ältere VW, K-Leitung)**
- Antwortet das Steuergerät bei der automatischen Protokollsuche nicht, probiert die App jetzt nacheinander ISO 9141-2, KWP2000 (5 Baud) und KWP2000 (schnell), danach dieselben ohne Keyword-Prüfung (ATKW0, hilft bei vielen älteren VW mit ELM327-Klonen) und zuletzt CAN.
- Das Protokoll, das funktioniert, merkt sich die App und nimmt es beim nächsten Mal zuerst. Die Verbindung steht dann schneller.
- Die Statuszeile zeigt, welches Protokoll gerade versucht wird. Im Diagnose-Protokoll steht die Antwort des Adapters zu jedem Versuch.
