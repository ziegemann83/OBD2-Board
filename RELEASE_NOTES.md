# OBD2 Board 1.0.8

## Neu: Nachrichten per Telegram
Die App schickt auf Wunsch Nachrichten an deinen Telegram-Bot:
- Zusammenfassung nach jeder Fahrt
- Warnungen (z. B. Überhitzung), neue Fehlercodes, Preisalarm, Winterstart
- optional das Diagnose-Protokoll nach jeder Fahrt als Datei

Hat die OttoScreen gerade kein Internet, warten die Nachrichten und gehen raus, sobald sie online ist.

## Einrichten
1. In Telegram mit @BotFather einen Bot anlegen (oder einen vorhandenen nehmen) und den Token kopieren.
2. Den Token in eine Datei `telegram.txt` im Sicherungsordner der App legen (z. B. Google Drive → Obd).
3. Dem Bot in Telegram einmal `/start` schreiben.
4. In der App: ⚙ → Telegram → „Bot-Token aus Ordner laden“. Danach kommt eine Testnachricht.
