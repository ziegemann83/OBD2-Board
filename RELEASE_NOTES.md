# OBD2 Board 0.9.5

**Nach jeder Fahrt automatisch in Google Drive (oder einen anderen Ordner)**

- Ist unter ⚙ → „Automatische Sicherung“ ein Ordner gewählt, legt die App nach jeder Fahrt
  die **Aufzeichnung** (`fahrt_…csv`) und das **Diagnose-Protokoll** (`diagnose_…txt`) dort ab.
- Abschaltbar unter ⚙: „Nach jeder Fahrt Aufzeichnung und Diagnose-Protokoll in diesen Ordner legen“.
- Diagnose-Protokoll → **„In Ordner“** speichert es sofort, auch mitten in der Fahrt.
- Das Diagnose-Protokoll wird jetzt laufend in eine Datei geschrieben. Es geht also nicht mehr verloren,
  wenn die OttoScreen beim Abziehen des Schlüssels sofort ausgeht. Endet eine Fahrt so,
  speichert die App ihre Dateien beim nächsten Start.

Für Google Drive: Drive-App aus dem Play Store installieren und anmelden,
dann ⚙ → „Ordner wählen“ → links im Menü „Drive“ → Ordner anlegen und auswählen.
