# OBD2 Board 1.1.2

## „Teil getauscht“
Mehr → Auto und Diagnose → **„Teil getauscht (Messwerte neu lernen)“**: Temperaturgeber, Thermostat, Batterie, Lambdasonde oder Zündkerzen/-spule wählen. Die App verwirft die alten Messwerte dazu, lernt neu und vermerkt den Tausch mit Datum und km-Stand. Bei Zündkerzen wird auch die Wartung zurückgesetzt.

## Update auch über den Hotspot
Ist api.github.com nicht erreichbar, fragt die App die Release-Seite auf github.com ab.

## Schneller verbunden nach einem App-Neustart
Antwortet das Steuergerät mit dem bekannten Protokoll nicht sofort (es hält oft noch die alte Sitzung), versucht die App es nach 3 Sekunden noch einmal, statt erst alle anderen Protokolle durchzuprobieren.
