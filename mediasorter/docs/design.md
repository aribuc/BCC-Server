# Design-Vorgaben: Foto-App wie BCC-App und BCC-Websites

Grundidee: Material 3 Expressive, so wie Googles eigene Apps (Google Fotos, Einstellungen, Files).
Rund, freundlich, federnde Bewegungen. Keine eigenen Fantasie-Stile.

## 1. Theme (Android, Jetpack Compose)
- `MaterialExpressiveTheme(colorScheme, motionScheme = MotionScheme.expressive(), shapes)`
- Farben: ab Android 12 dynamicLight/DarkColorScheme (Material You). Ältere Handys: Google-Blau als Ersatzpalette:
  - hell: primary #0B57D0, primaryContainer #D3E3FD, onPrimaryContainer #041E49, secondaryContainer #C2E7FF,
    tertiary #146C2E, background/surface #F8FAFD, onSurface #1F1F1F, onSurfaceVariant #444746,
    surfaceContainer #F0F4F9, surfaceContainerHigh #E9EEF6, outlineVariant #C4C7C5, error #B3261E
  - dunkel: primary #A8C7FA, primaryContainer #0842A0, onPrimaryContainer #D3E3FD, background/surface #131314,
    onSurface #E3E3E3, surfaceContainer #1E1F20, surfaceContainerHigh #282A2C, outlineVariant #444746, error #F2B8B5
- Hell/Dunkel folgt dem System (isSystemInDarkTheme), kein eigener Schalter.
- Formen: extraSmall 8dp, small 12dp, medium 16dp, large 24dp, extraLarge 32dp (Dialoge 32dp, Karten 24dp).
- Nur Farben aus MaterialTheme.colorScheme, nie feste Hex-Werte im UI-Code.

## 2. Bausteine
- Oben LargeTopAppBar (großer Titel, schrumpft beim Scrollen).
- Listen gruppiert: Gruppentitel (titleSmall, Farbe primary, Abstand oben 20dp), Zeilen in abgerundeter Fläche (surfaceContainer).
- Einstellungszeile: links Icon im 40dp-Kreis (primaryContainer/onPrimaryContainer), Titel (titleMedium) + Untertitel
  (bodyMedium, onSurfaceVariant), rechts Switch mit Haken-Icon im Daumen. Ganze Zeile klickbar.
- 2–3 Möglichkeiten: Segmented Buttons statt Dropdown.
- Knöpfe pillenförmig. Hauptaktion = Button (gefüllt), Nebenaktion = FilledTonalButton, unwichtig = TextButton.
  Pro Bildschirm nur eine gefüllte Hauptaktion.
- Leere Zustände: großes Icon im primaryContainer-Kreis, Titel (titleLarge), kurzer Satz, alles mittig.
- Profilbild ohne Foto: Kreis in primary mit erstem Buchstaben des Namens.
- Fortschritt: LinearWavyProgressIndicator / CircularWavyProgressIndicator, beim Laden LoadingIndicator.
- Dialoge: AlertDialog mit Icon oben. Löschen-Bestätigung mit roter Bestätigen-Taste (error).
- Foto-Raster wie Google Fotos: 2dp Abstände, Ecken leicht rund, nach Monat/Tag gruppiert mit klebender Datumsüberschrift.

## 3. Bewegung
- Federn statt fester Dauer: MaterialTheme.motionScheme (defaultSpatialSpec / fastSpatialSpec …). Leichtes Überschießen.
- Bildschirm-/Zustandswechsel mit AnimatedContent / AnimatedVisibility.
- Listeneinträge: kurzes Einblenden + leichtes Hochrutschen.
- Knöpfe ändern beim Drücken leicht ihre Form.
- WICHTIG (Absturz in der BCC-App): Federn schießen über. Animierte Eckenradien, Größen, Alpha immer begrenzen
  (radius.coerceAtLeast(0f), alpha.coerceIn(0f, 1f)). Negativer Eckenradius lässt Compose abstürzen.

## 4. Texte
- Deutsch, kurz, für Laien („Fotos sichern“ statt „Backup-Synchronisation initialisieren“).
- Untertitel sagen, was passiert, wenn man etwas einschaltet.
- Serverfehler: Feld `detail` direkt anzeigen. Kein Netz: „Server nicht erreichbar – zuhause im WLAN oder mit
  eingeschaltetem VPN in der BCC-App versuchen.“
- Keine Fachbegriffe (Token, API, SHA-256) in der Oberfläche.

## 5. Desktop/Web
- **MediaSorter seit 1.0.5 (23.12.2026):** feste Farben „Schmetterling“ statt Google-Blau, Werte nur in `ui/theme.slint`, dieselben wie in der
  Gallerie (`ui/Theme.kt`). Symbol: der Farbring in Pink, Violett und Türkis auf dunklem Violett (`icons/icon.svg`, neu erzeugen mit `icons/render.sh`).
- Gleiche Optik: Schrift „Google Sans Flex“ / „Google Sans Text“, ersatzweise Inter/system-ui.
- Radius 8/12/24/28px. Kurven: Standard cubic-bezier(.2,0,0,1), Feder cubic-bezier(.34,1.45,.64,1).
- Pillen-Knöpfe mit Ripple, Dialoge/Bottom-Sheets federn rein.
- Dieselben Farb-Tokens, hell/dunkel über das System.

## 6. Prüfen vor jeder Version
- Hell UND dunkel, kleines Handy und Schriftgröße 130 % – nichts abgeschnitten.
- Alle Klickflächen mindestens 48dp.
