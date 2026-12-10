# OBD2 Board 1.0.3

**Weniger Verbindungsabbrüche, schnelleres Neuverbinden**

- **Ursache der Abbrüche während der Fahrt vermieden:** Laut Diagnose-Protokoll brach das
  Steuergerät des Bora die Verbindung jedes Mal direkt nach der Abfrage der Motorkontrollleuchte ab
  (3 von 22 Abfragen). Die App fragt die Kontrollleuchte jetzt nur noch beim Verbinden und bei
  stehendem Motor ab. Ein neuer Fehler wird dadurch erst beim nächsten Halt mit Motor aus gemeldet;
  „Fehler“ lesen geht jederzeit.
- **Schneller neu verbinden:** Zwei „NO DATA“ hintereinander reichen jetzt, statt zwei ganzer
  Abfragerunden. Die App erkennt einen Abbruch nach etwa 0,6 Sekunden und ist nach rund
  3,5 Sekunden wieder verbunden. Schneller geht es bei diesem Steuergerät nicht: Der Verbindungsaufbau
  über die K-Leitung dauert vom Protokoll her rund 3 Sekunden.
