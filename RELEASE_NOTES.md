## OBD2 Board 0.4.0

**Neu**
- **Läuft im Hintergrund:** Verbindung und Fahrtenbuch laufen weiter, auch wenn CarPlay im Vollbild ist. Eine Benachrichtigung zeigt den Verbrauch; dort lässt sich die App auch beenden.
- **Autostart:** Beim Einschalten der OttoScreen verbindet sich die App von selbst mit dem Adapter (abschaltbar, optional öffnet sie sich auch).
- **Schwebende Anzeige über CarPlay:** kleine, verschiebbare Verbrauchsanzeige (in den Einstellungen einschalten).
- **Mehr-Menü** mit:
  - **Live-Werte:** alles, was das Steuergerät liefert (Lambdasonden, Zündzeitpunkt, Saugrohrdruck …)
  - **AU-/TÜV-Check:** Prüfbereitschaft (Readiness) von Kat, Lambdasonden usw.
  - **Wartung:** Ölwechsel, Zündkerzen, Luftfilter, Zahnriemen nach Kilometern, mit Hinweis wenn fällig
  - **0–100 km/h** messen, mit Bestwert
  - **Statistik:** Verbrauch pro Monat als Diagramm, günstigste Tankzeit
  - **Diagnose-Protokoll:** zeigt die Kommunikation mit dem Adapter, mit „Teilen“ zum Verschicken
- **Auto wird erkannt:** Beim ersten Verbinden fragt die App einmal, welches Auto das ist, danach wählt sie das Profil selbst.
- Fahrtenbuch merkt sich das Fahrzeug je Fahrt.

**Korrigiert**
- Demo-Fahrt mit realistischer Drehzahl (Gänge statt fester Formel): bei 90 km/h jetzt ca. 2650 U/min und ca. 5 l/100 km statt zu hoher 7 l/100 km. Die Rechnung im Auto selbst war davon nicht betroffen.

**Hinweis:** Bei der ersten Nutzung fragt Android nach Benachrichtigungen. Bitte erlauben, sonst kann der Hintergrunddienst nicht laufen.
