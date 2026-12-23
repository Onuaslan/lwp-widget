# WP Control – Panasonic-Wärmepumpe (Comfort Cloud) als Android-Widget

**WP Control** zeigt und steuert eine Panasonic-Aquarea-Luftwärmepumpe über die Comfort Cloud: als Widget auf dem Startbildschirm, als Handy-App und in Android Auto.

![Widget 4×3: Status „Heizt“, Tagesverbrauch mit Kosten](docs/widget/widget-4x3-heizt.png)

> Die Bilder in dieser Seite sind nachgezeichnete Vorschauen mit Beispielwerten, keine echten Bildschirmfotos. Auf dem Handy bzw. im Auto sieht es sinngemäß so aus.

## Widget

Standardgröße ist **4×3 im Querformat**. Auf **4×2** wechselt das Widget in ein kompaktes Layout, schmale Größen bekommen ein Hochformat.

- **Betriebsart direkt wählen:** Heizen + WW, Heizen, WW, Kühlen + WW, Kühlen (Kühlen nur, wenn die Anlage es kann). Die aktive Taste ist markiert. Gesendet wird 2 s nach dem letzten Tippen, so kann man durchtippen.
- **Notbetrieb WW** (Warmwasser erzwingen) rechts oben ein- und ausschalten.
- **Live-Werte:** Außentemperatur, Vorlauf und Warmwasser-Speicher.
- **Großes Statusfeld:** was die Pumpe gerade macht (*Heizt*, *Warmwasser*, *Taut ab*, *Bereit*, *Aus*), dazu WW-Soll und aktive Extras wie Leise, Powerful oder Urlaub. Bei einer **Störung** wird das Feld rot und zeigt den Fehlercode. Ein Tipp öffnet die Comfort-Cloud-App.
- **Verbrauch als Diagramm** mit den Reitern **Tag / Woche / Monat**:
  - Tag: stündliche Balken, gestapelt nach Heizen (orange), Warmwasser (rot) und Kühlen (blau), Außentemperatur als Linie.
  - Woche: Tage der Woche, gestrichelt der gleiche Tag der **Vorwoche**, mit Prozentvergleich.
  - Monat: Tage des Monats, gestrichelt der gleiche Tag im **Vorjahr**, mit Prozentvergleich.
  - Verglichen werden nur Tage, die es schon gibt (eine halbe Woche steht nicht gegen eine ganze).
  - Mit ‹ › blättern: bis 13 Tage, 52 Wochen oder 24 Monate zurück.
- **Kosten:** neben der kWh-Summe die geschätzten Kosten, unten links die Kosten des laufenden Monats. Der Strompreis ist in der App einstellbar (siehe unten).
- ⟳ aktualisiert sofort, sonst aktualisiert das Widget etwa alle 15 Minuten (das Minimum, das Android erlaubt).

| 4×3: Warmwasser, Abtauen, Störung | 4×2 kompakt |
|---|---|
| ![Statusfeld bei Warmwasser, Abtauen und Störung](docs/widget/widget-4x3-status.png) | ![Kompaktes Widget 4×2](docs/widget/widget-4x2-kompakt.png) |

| Woche mit Vorwoche | Monat mit Vorjahr |
|---|---|
| ![Wochenansicht](docs/widget/ansicht-woche.png) | ![Monatsansicht](docs/widget/ansicht-monat.png) |

Die Wochen- und Monatsbilder stammen aus einer früheren Vorschau, in der der Status noch in der oberen Zeile stand. Das Diagramm sieht im aktuellen Layout gleich aus, oben steht aber wie im ersten Bild das große Statusfeld.

## Handy-App

<img src="docs/app/app-start.png" alt="WP Control Startseite" width="320" align="right">

- Anmeldung mit der Panasonic-ID (gleiche Daten wie in der Comfort-Cloud-App), Auswahl der Wärmepumpe
- Status mit Außen-, Vorlauf- und WW-Temperatur, Ziehen nach unten aktualisiert
- Betriebsarten als Kacheln, Haus- und Warmwasser-Sollwert mit − / +
- Weitere Funktionen: Leise (Stufe 1–3), Powerful, Heizstab, Urlaub, Ein/Aus
- **Urlaubsmodus planen:** ersten Urlaubstag und Rückkehrtag wählen. Die Comfort Cloud kennt nur Urlaub ein/aus, deshalb schaltet die App den Modus zum geplanten Tag ein und am Rückkehrtag wieder aus.
- **Benachrichtigungen:** bei einer Störung der Wärmepumpe und wenn der Tagesverbrauch über einem Grenzwert liegt (Standard 35 kWh, einstellbar). Jede Meldung kommt nur einmal.
- **Außentemperatur gegen Verbrauch:** Auswertung der letzten 90 Tage. Zeigt den Verbrauch pro Temperaturbereich, wie viel mehr die Pumpe pro Grad kälter braucht, und die ungefähre Heizgrenze.
- **Strompreis (brutto):** zwei Preisstufen mit Grenze in kWh pro Jahr und eine Grundpauschale, die anteilig pro Tag eingerechnet werden kann. Voreingestellt sind 15,00 ct/kWh bis 3500 kWh im Jahr, darüber 11,40 ct/kWh, und 64,80 € Grundpauschale im Jahr. Die Preisstufe wird aus dem Jahresverbrauch der Wärmepumpe geschätzt, weil die Cloud den Zähler des ganzen Hauses nicht kennt.
- **Änderungsprotokoll:** jede Änderung aus App oder Auto wird gesendet, die Pumpe danach neu gelesen und das Ergebnis festgehalten.

<br clear="right">

## Android Auto

Die App bringt eigene Bildschirme für Android Auto mit (Car App Library, Kategorie „Internet der Dinge“). Gleiche Anmeldung wie die Handy-App, kein zweiter Login. Die Daten werden bei jedem Öffnen aktualisiert, die Uhrzeit des Stands ist sichtbar.

![Android Auto Startseite als Kacheln](docs/android-auto/auto-0-start-kacheln.png)

- **Start:** Kacheln für Status, Betriebsart, Haus, Warmwasser, Verbrauch und Weitere Funktionen
- **Betriebsart:** Heizen + WW, Heizen, WW, Kühlen + WW, Kühlen
- **Haus und Warmwasser:** Sollwert mit − / +, gesendet wird 2 s nach dem letzten Tippen
- **Haus:** zeigt den gemessenen Vorlauf („Vorlauf jetzt“) und getrennt davon den Zielwert der Heizkurve am kältesten Punkt, z. B. „39 °C bei -14 °C“. Diesen Punkt liefert die Cloud nicht, er wird in der Handy-App unter „Heizkurve“ eingestellt
- **Weitere Funktionen:** Notbetrieb WW, Leise-Modus (Stufe 1–3), Powerful, Heizstab, Urlaubsmodus, Ein/Aus
- **Verbrauch:** heute und gestern mit geschätzten Kosten, aufgeteilt nach Heizen, WW, Kühlen

Weitere Bildschirme: [Status](docs/android-auto/auto-6-status.png), [Haus](docs/android-auto/auto-7-haus.png), [Warmwasser](docs/android-auto/auto-8-warmwasser.png), [Betriebsart](docs/android-auto/auto-2-mode.png), [Verbrauch](docs/android-auto/auto-4-cons.png), [Weitere Funktionen](docs/android-auto/auto-5-extras.png)

Das Auto zeichnet die Oberfläche selbst aus festen Vorlagen (Liste, Raster, Detailseite) und bestimmt Farben und Schrift. Ein eigenes Layout oder ein Diagramm ist dort nicht möglich.

Weil die GitHub-APK nicht aus dem Play Store kommt, muss Android Auto einmalig Apps aus unbekannten Quellen zulassen:

1. Android-Auto-Einstellungen auf dem Handy öffnen (Einstellungen → Verbundene Geräte → Android Auto).
2. Ganz unten zehnmal auf „Version“ tippen, bis der Entwicklermodus aktiv ist.
3. Oben rechts ⋮ → Entwicklereinstellungen → „Unbekannte Quellen“ einschalten.
4. Handy neu mit dem Auto verbinden. „WP Control“ erscheint im App-Starter.

## Installieren

1. Auf dem Handy https://github.com/Onuaslan/lwp-widget/releases/latest öffnen und `LWP-Widget.apk` laden. GitHub baut die Datei bei jeder Änderung an `main` automatisch neu.
2. Die APK öffnen (einmalig „Apps aus dieser Quelle zulassen“ erlauben).
3. App öffnen, mit E-Mail und Passwort der Comfort-Cloud-App anmelden.
4. Widget hinzufügen: lange auf den Startbildschirm drücken → Widgets → „WP Control“.

Die Builds werden mit einem festen Schlüssel signiert (GitHub-Secrets `SIGNING_KEYSTORE_B64` und `SIGNING_PASSWORD`). Neue Versionen lassen sich deshalb einfach über die alte installieren. Testversionen aus offenen Branches erscheinen als Vorab-Release `vorschau`.

Lokal bauen geht mit Android Studio oder `./gradlew :app:assembleFullRelease` (Android SDK nötig).

## Play Store

Es gibt zwei Varianten derselben App:

- **full** (GitHub-APK, Paket `de.onur.aquarea.widget`)
- **play** (AAB für die Play Console, Paket `com.lwp.meineapp`)

Beide haben im Auto alle Funktionen. Googles IoT-Regeln erlauben während der Fahrt eigentlich keine Feineinstellungen wie Sollwerte; lehnt Google die Android-Auto-Freigabe deshalb ab, in `app/build.gradle.kts` bei `play` `CAR_FULL_CONTROL` auf `false` setzen.

Jeder Build legt das signierte AAB als Artefakt `LWP-Play-AAB` ab (versionCode = 1000 + Build-Nummer). Texte, Datenschutz und Grafiken für den Store-Eintrag: [docs/play/store-eintrag.md](docs/play/store-eintrag.md), [docs/datenschutz.md](docs/datenschutz.md).

## Wie es funktioniert

Panasonic bietet keine offizielle Schnittstelle. Die App nutzt dieselbe Cloud-Schnittstelle wie die Comfort-Cloud-App (Anmeldung über die Panasonic-ID, Daten von `accsmart.panasonic.com`), so wie das Open-Source-Projekt [aioaquarea](https://pypi.org/project/aioaquarea/) für Home Assistant.

- Die Zugangsdaten bleiben verschlüsselt (Android-Keystore) auf dem Handy und gehen nur an Panasonic.
- Panasonic verlangt im Header eine aktuelle App-Version. Ist die Comfort-Cloud-App installiert, wird ihre Version verwendet, sonst die aus dem App Store.
- **Vorlauftemperatur:** Panasonic liefert kein einheitliches Feld dafür. Das Widget nimmt ein Vorlauf-Feld, wenn die Anlage eines meldet, sonst die Ist-Temperatur der (wassergeführten) Zone. Bei Heizkurven-Betrieb ist das die Vorlauftemperatur. Rücklauf und Durchfluss liefert die Comfort Cloud nicht.
- **Verbrauch:** Tage, die tagsüber geladen wurden, lädt das Widget nach Tagesende noch einmal vollständig nach.
- Ändert Panasonic die Schnittstelle, kann die Anmeldung brechen. Dann hilft meist ein Blick, was `aioaquarea` angepasst hat.

## Aufbau

| Pfad | Inhalt |
|---|---|
| `api/` | Reiner Kotlin-Client für die Comfort Cloud (Login, Status, Verbrauch, Steuerung) mit Tests |
| `app/src/main/java/de/onur/aquarea/LwpWidget.kt` | Widget: Layoutwahl, Tasten, Hintergrund-Aktualisierung |
| `app/src/main/java/de/onur/aquarea/ChartRenderer.kt` | Zeichnet das Verbrauchsdiagramm |
| `app/src/main/java/de/onur/aquarea/Periods.kt` | Woche/Monat mit Vergleichszeitraum, Kosten |
| `app/src/main/java/de/onur/aquarea/Watcher.kt` | Benachrichtigungen und Urlaubsplan im Hintergrund |
| `app/src/main/java/de/onur/aquarea/AnalysisChart.kt` | Auswertung Außentemperatur gegen Verbrauch |
| `app/src/main/java/de/onur/aquarea/MainActivity.kt` | Handy-App |
| `app/src/main/java/de/onur/aquarea/car/` | Android Auto |
| `app/src/main/res/layout/widget_lwp*.xml` | Widget-Layouts (Hochformat, Querformat, kompakt) |
