# OBD2 Board 1.1.4

## Thermostat-Prüfung mit Außentemperatur
- Die App holt die aktuelle Außentemperatur aus dem Internet (Open-Meteo, nur ungefährer Ort auf etwa 10 km). Ohne Internet nimmt sie die Ansauglufttemperatur beim Kaltstart – die entspricht bei kaltem Motor ungefähr der Außentemperatur.
- Die erwartete Warmlaufzeit richtet sich danach: etwa 6 min bei 15 °C, 11 min bei 0 °C, 15 min bei −10 °C.
- Neu: Bleibt der Motor nach 20 Minuten Fahrt unter 86 °C (bei starkem Frost unter 83 °C), meldet der Fahrzeug-Check „Thermostat öffnet vermutlich zu früh“. Ein intaktes Thermostat hält unabhängig vom Wetter etwa 90 °C.
- Die Außentemperatur steht im Fahrzeug-Check und im Diagnose-Protokoll.
