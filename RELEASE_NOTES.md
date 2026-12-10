# OBD2 Board 1.0.5

**Neuverbinden funktioniert jetzt auch mit dem Ricokey-Adapter**

Die Testfahrten mit 1.0.4 zeigen: Während der Fahrt gab es keinen einzigen Verbindungsabbruch
mehr. Nach dem Abstellen klappte das Neuverbinden aber nicht – der Adapter ignoriert den Befehl,
die Verbindung zum Steuergerät zu schließen, und meldete sofort wieder „NO DATA“.

- Baut der Adapter die Verbindung nicht von selbst neu auf, setzt die App ihn jetzt komplett
  zurück und verbindet neu (rund 4 Sekunden). So hat es bei jedem Neustart der App geklappt.
- Bei stehendem Motor oder Zündung aus versucht die App es nach 5 erfolglosen Versuchen nur noch
  alle 15 Sekunden statt alle 3 Sekunden.
