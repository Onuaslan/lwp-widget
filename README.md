# LWP Widget – Panasonic-Wärmepumpe (Comfort Cloud) als Android-Widget

Ein Startbildschirm-Widget im Look des Comfort-Cloud-Monitors (Ansicht „Tag“) für Panasonic-Aquarea-Luftwärmepumpen:

- **Stündlicher Stromverbrauch** als Balken, gestapelt nach Warmwasser (rot), Heizen (orange) und Kühlen (blau), mit Tagessumme in kWh
- **Live-Werte:** Außentemperatur, Vorlauftemperatur und was die Pumpe gerade macht: *Heizt*, *Warmwasser*, *Taut ab*, *Bereit* oder *Aus*
- Tippen aufs Widget öffnet die Comfort-Cloud-App, Tippen auf den Namen öffnet die Steuer-App
- Mit ‹ › zu den Vortagen blättern (bis 13 Tage zurück), ⟳ zum sofortigen Aktualisieren
- Automatische Aktualisierung alle 15 Minuten (das ist das Minimum, das Android erlaubt)

Dazu gibt es eine kleine App: Anmeldung mit der Panasonic-ID, Auswahl der Wärmepumpe, Ein/Aus, Modus, Zonen- und Warmwasser-Solltemperatur.

![Vorschau](docs/widget-vorschau.png)

## Installieren

1. Auf dem Handy https://github.com/Onuaslan/lwp-widget/releases/latest öffnen und `LWP-Widget.apk` laden. Die Datei baut GitHub bei jeder Änderung automatisch neu.
2. Die APK öffnen (einmalig „Apps aus dieser Quelle zulassen“ erlauben).
3. App öffnen, mit E-Mail und Passwort der Comfort-Cloud-App anmelden.
4. Widget hinzufügen: lange auf den Startbildschirm drücken → Widgets → „LWP Widget“.

Hinweis: Die APK ist mit einem Debug-Schlüssel signiert, den GitHub bei jedem Lauf neu erzeugt. Für ein Update die alte App vorher deinstallieren (oder einen eigenen Schlüssel als Secret hinterlegen).

Lokal bauen geht mit Android Studio oder `./gradlew :app:assembleRelease` (Android SDK nötig).

## Android Auto

Die App bringt eigene Bildschirme für Android Auto mit (Car App Library, Kategorie „Internet der Dinge“). Gleiche Anmeldung wie die Handy-App, kein zweiter Login.

- **Start:** Status (was die Pumpe gerade macht, Außen-, Vorlauf- und WW-Temperatur), Betriebsart, Zonen- und Warmwasser-Sollwert, Verbrauch heute, Weitere Funktionen
- **Betriebsart:** Heizen + WW, Heizen, WW, Kühlen + WW, Kühlen (Kühlen nur, wenn die Anlage es kann)
- **Sollwerte:** − / +, gesendet wird 1,5 s nach dem letzten Tippen
- **Weitere Funktionen:** Warmwasser erzwingen, Leise-Modus (Stufe 1–3), Powerful (30/60/90 min), Zusatzheizung erzwingen, Urlaubsmodus, Ein/Aus
- **Verbrauch:** heute und gestern, aufgeteilt nach Heizen, WW, Kühlen

So etwa sieht es aus (nachgezeichnete Vorschau, kein echter Screenshot; das Auto bestimmt Farben und Schrift selbst):

![Android Auto Startseite](docs/android-auto/auto-1-home.png)

Weitere Bildschirme: [Betriebsart](docs/android-auto/auto-2-mode.png), [Sollwert](docs/android-auto/auto-3-temp.png), [Verbrauch](docs/android-auto/auto-4-cons.png), [Weitere Funktionen](docs/android-auto/auto-5-extras.png)

Weil die App nicht aus dem Play Store kommt, muss Android Auto einmalig Apps aus unbekannten Quellen zulassen:

1. Android-Auto-Einstellungen auf dem Handy öffnen (Einstellungen → Verbundene Geräte → Android Auto).
2. Ganz unten zehnmal auf „Version“ tippen, bis der Entwicklermodus aktiv ist.
3. Oben rechts ⋮ → Entwicklereinstellungen → „Unbekannte Quellen“ einschalten.
4. Handy neu mit dem Auto verbinden. „LWP Widget“ erscheint im App-Starter.

Die Oberfläche zeichnet das Auto selbst aus festen Vorlagen (Liste, Detailseite, Auswahl). Ein eigenes Layout wie in der Comfort-Cloud-App oder ein Diagramm ist dort nicht möglich.

## Play Store

Es gibt zwei Varianten derselben App:

- **full** (GitHub-APK, Paket `de.onur.aquarea.widget`): im Auto alle Funktionen inkl. Sollwerte und Betriebsart.
- **play** (AAB für die Play Console, Paket `com.lwp.meineapp`): im Auto ebenfalls alle Funktionen. Googles IoT-Regeln erlauben während der Fahrt eigentlich keine Feineinstellungen wie Sollwerte; lehnt Google die Android-Auto-Freigabe deshalb ab, in `app/build.gradle.kts` bei `play` `CAR_FULL_CONTROL` auf `false` setzen.

Jeder Build legt das AAB als Artefakt `LWP-Play-AAB` ab. Hochladbar ist es nur mit eigenem Schlüssel (Secrets `SIGNING_KEYSTORE_B64` und `SIGNING_PASSWORD`). Texte, Datenschutz und Grafiken für den Store-Eintrag: [docs/play/store-eintrag.md](docs/play/store-eintrag.md), [docs/datenschutz.md](docs/datenschutz.md).

## Wie es funktioniert

Panasonic bietet keine offizielle Schnittstelle. Die App nutzt dieselbe Cloud-Schnittstelle wie die Comfort-Cloud-App (Anmeldung über die Panasonic-ID, Daten von `accsmart.panasonic.com`), so wie das Open-Source-Projekt [aioaquarea](https://pypi.org/project/aioaquarea/) für Home Assistant.

- Die Zugangsdaten bleiben verschlüsselt (Android-Keystore) auf dem Handy und gehen nur an Panasonic.
- Panasonic verlangt im Header eine aktuelle App-Version. Ist die Comfort-Cloud-App installiert, wird ihre Version verwendet, sonst die aus dem App Store.
- **Vorlauftemperatur:** Panasonic liefert kein einheitliches Feld dafür. Das Widget nimmt ein Vorlauf-Feld, wenn die Anlage eines meldet, sonst die Ist-Temperatur der (wassergeführten) Zone. Bei Heizkurven-Betrieb ist das die Vorlauftemperatur.
- Ändert Panasonic die Schnittstelle, kann die Anmeldung brechen. Dann hilft meist ein Blick, was `aioaquarea` angepasst hat.

## Aufbau

| Pfad | Inhalt |
|---|---|
| `api/` | Reiner Kotlin-Client für die Comfort Cloud (Login, Status, Verbrauch, Steuerung) mit Tests |
| `app/src/main/java/de/onur/aquarea/LwpWidget.kt` | Widget, Hintergrund-Aktualisierung |
| `app/src/main/java/de/onur/aquarea/ChartRenderer.kt` | Zeichnet das Balkendiagramm |
| `app/src/main/res/layout/widget_lwp.xml` | Layout des Widgets |
| `app/src/main/java/de/onur/aquarea/MainActivity.kt` | App: Anmeldung und Steuerung |
