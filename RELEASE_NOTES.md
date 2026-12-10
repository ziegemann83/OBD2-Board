# OBD2 Board 0.10.0

**Ursachen-Diagnose** (Mehr → Auto und Diagnose → Ursachen-Diagnose)

- **Gemisch nach Lastbereich:** Die App merkt sich bei warmem Motor, wie viel Kraftstoff das Steuergerät
  im Leerlauf, bei Teillast und bei Volllast zugibt oder wegnimmt, und schließt daraus auf die Ursache:
  - nur im Leerlauf zu mager → Falschluft (Unterdruckschlauch, Kurbelgehäuseentlüftung)
  - überall zu mager → Benzindruck, Kraftstofffilter, Einspritzdüsen
  - nur unter Volllast zu mager → Benzinpumpe oder Filter
  - überall zu fett → Lambdasonde, undichtes Einspritzventil, N80
  - nur im Leerlauf zu fett → Aktivkohlefilter-Ventil N80
- **Temperaturgeber G62 und Thermostat:** prüft nach jeder Fahrt, ob die Temperatur springt, ob der Motor
  nicht warm wird oder ob der Geber beim Start zu kalt meldet. Ein zu kalt meldender G62 erhöht den Verbrauch.
- **Fehlercodes mit Ursache:** Zu jedem Code stehen die wahrscheinliche Ursache beim Bora 1.4 / Octavia 1.6,
  was man zuerst prüft und grobe Teilekosten, dazu aus dem Freeze Frame, wann der Fehler auftrat
  (z. B. „bei kaltem Motor, unter Last“).
- „Gemisch zurücksetzen“ nach einer Reparatur.

Alles sind Hinweise, keine Werkstatt-Diagnose.
