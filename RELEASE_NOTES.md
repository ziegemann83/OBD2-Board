# OBD2 Board 1.0.6

**Schnellere und ruhigere Verbrauchsanzeige**

- **Schneller:** Laut Diagnose-Protokoll braucht jede Abfrage beim Bora etwa 0,21 Sekunden. Die App
  fragt jetzt pro Runde nur noch drei Werte ab: Saugrohrdruck und Drehzahl, die den Verbrauch
  bestimmen, kommen in jeder Runde. Geschwindigkeit und die langsamen Werte (Temperaturen,
  Gemischkorrektur) wechseln sich ab. Der Verbrauch wird so etwa alle 0,65 statt alle 0,85
  Sekunden neu berechnet.
- **Ruhiger:** Einzelne Ausreißer, etwa beim kurzen Gasgeben, werden herausgefiltert. Die Glättung
  richtet sich nach der Zeit (rund 1,5 Sekunden) statt nach der Zahl der Messwerte.
- Kilometer, Liter und Kosten der Fahrt werden weiter aus den ungeglätteten Werten gezählt.
