## OBD2 Board 0.4.1

**Korrigiert**
- 0–100-Messung: Solange die Messung lief, wurden Drehzahl und Saugrohrdruck nicht mehr abgefragt. Verbrauchsanzeige und Fahrtenbuch rechneten dann mit alten Werten weiter, auch wenn man mit offenem Messfenster normal weiterfuhr. Jetzt wird nur im Stand und während des Sprints schneller nur die Geschwindigkeit abgefragt, Drehzahl und Druck bleiben aktuell.
