# OBD2 Board 1.0.0

Die erste „fertige“ Version: Verbrauch, Fahrtenbuch, Tanken, Diagnose und Fahrzeug-Checks für den
VW Bora 1.4 16V und den Skoda Octavia 1U 1.6 auf der OttoScreen.

**Neu im Fahrzeug-Check** (Mehr → Auto und Diagnose → Fahrzeug-Check)

- **Kühlerlüfter:** Im Stand muss die Temperatur wieder fallen, sobald der Lüfter anspringt. Steigt sie
  über 110 °C, warnt die App laut. Ein defekter Lüfter kann im Stau die Zylinderkopfdichtung kosten.
- **Zündaussetzer im Leerlauf:** zählt kurze Drehzahleinbrüche bei warmem Motor und erkennt schwächelnde
  Kerzen, Kabel oder Zündspule, oft bevor ein Fehlercode kommt. Über die K-Leitung grob, aber für häufige Aussetzer gut.
- **Tacho und GPS:** vergleicht die Geschwindigkeit des Autos mit GPS. Weicht sie ab (z. B. andere Reifen),
  lässt sich die Korrektur übernehmen: Kilometer, l/100 km und Reichweite stimmen dann genauer.
- **Winterstart:** misst bei kaltem Motor Ruhespannung und Einbruch beim Anlassen und schätzt, ob die Batterie
  bei 0, −10 und −20 °C noch sicher startet. Mit Internet holt die App die Tiefsttemperatur der nächsten Tage
  (Open-Meteo, nur ungefährer Ort auf etwa 10 km) und warnt vor Frost.

Alles sind Hinweise, keine Werkstatt-Diagnose.
