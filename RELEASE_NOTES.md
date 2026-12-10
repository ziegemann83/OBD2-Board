# OBD2 Board 1.0.4

**Keine nervige Batterie-Warnung mehr im Stand**

Im Leerlauf mit Licht, Gebläse und Heckscheibenheizung schafft die Lichtmaschine des Bora nur
etwa 12,7–13,0 V. Das ist normal, die App hat dabei aber „Batterie lädt nicht“ gemeldet.

- Im Leerlauf warnt die App erst unter **12,5 V**, beim Fahren (ab 1200 U/min) unter **13,0 V**.
- In beiden Fällen erst, wenn die Spannung **30 Sekunden am Stück** so niedrig bleibt. Kurze
  Einbrüche, etwa wenn der Kühlerlüfter anläuft, lösen keine Warnung mehr aus.
