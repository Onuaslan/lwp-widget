package de.onur.aquarea.car

import android.os.Handler
import android.text.SpannableString
import android.text.Spanned
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ForegroundCarColorSpan
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import de.onur.aquarea.BuildConfig
import de.onur.aquarea.ChangeLog
import de.onur.aquarea.LwpWidgetProvider
import de.onur.aquarea.Periods
import de.onur.aquarea.R
import de.onur.aquarea.Repository
import de.onur.aquarea.api.Activity
import de.onur.aquarea.api.ComfortCloudClient
import de.onur.aquarea.api.DayConsumption
import de.onur.aquarea.api.HeatPump
import de.onur.aquarea.api.HeatPumpStatus
import de.onur.aquarea.api.Operation
import de.onur.aquarea.api.PowerfulTime
import de.onur.aquarea.api.activity
import de.onur.aquarea.api.coolingSupported
import de.onur.aquarea.api.operation
import java.time.LocalDate
import java.util.concurrent.Executors

/** Gemeinsame Hilfen: Netzwerk im Hintergrund, Ergebnis im Main-Thread, danach neu zeichnen. */
abstract class LwpScreen(carContext: CarContext) : Screen(carContext) {
    protected val repo: Repository get() = Repository.get(carContext)
    protected val main = Handler(Looper.getMainLooper())

    protected val status: HeatPumpStatus? get() = repo.storage.status

    protected fun today(): DayConsumption? = repo.storage.consumption(LocalDate.now().toString())

    /** Geschätzte Kosten des Tages mit dem Strompreis aus den App-Einstellungen. */
    protected fun cost(d: DayConsumption, date: LocalDate) = Periods.euro(Periods.cost(repo.storage, d.total, date, 1))

    protected fun <T> background(work: () -> T, done: (Result<T>) -> Unit) {
        io.execute {
            val r = runCatching(work)
            main.post { if (lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) done(r) }
        }
    }

    /**
     * Änderung vormerken und nachvollziehbar senden: Sie geht erst an die Pumpe, wenn 2 s lang keine
     * weitere Eingabe für dieselbe Einstellung ([key]) kam ([de.onur.aquarea.Repository.queue]). Bis dahin
     * zeigt die Anzeige den neuen Wert. Rückmeldung bei jedem Schritt und Eintrag im Änderungsprotokoll.
     */
    protected fun send(
        key: String,
        what: String,
        target: String,
        read: (HeatPumpStatus) -> String?,
        action: (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit,
    ) {
        val app = carContext.applicationContext
        repo.queue(key, "Auto", what, target, read, action,
            onStep = { e ->
                main.post {
                    toast(when (e.result) {
                        ChangeLog.Result.SENDING -> "$what → $target: wird gesendet …"
                        ChangeLog.Result.SENT -> "$what → $target: gesendet, prüfe …"
                        else -> "$what → $target: ${e.summary}"
                    })
                    if (e.result != ChangeLog.Result.SENDING && e.result != ChangeLog.Result.SENT) {
                        LwpWidgetProvider.renderAll(app)
                    }
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) invalidate()
                }
            },
            onDone = { main.post { if (lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) invalidate() } },
        )
        invalidate()
    }

    protected fun pending(key: String): String? = repo.pendingTarget(key)

    protected fun pendingBool(key: String, current: Boolean) = pending(key)?.let { it == "ein" } ?: current

    protected fun toast(text: String) = CarToast.makeText(carContext, text, CarToast.LENGTH_SHORT).show()

    protected fun row(title: String, vararg text: String) = Row.Builder().setTitle(title).apply {
        text.filter { it.isNotBlank() }.take(2).forEach { addText(it) }
    }

    /** Farbiges Symbol in den Logo-Farben (das Auto darf die Farbe an die Lesbarkeit anpassen). */
    protected fun tinted(res: Int, color: Int): CarIcon = CarIcon.Builder(IconCompat.createWithResource(carContext, res))
        .setTint(CarColor.createCustom(color, color)).build()

    /**
     * Text in einer der Standardfarben des Autos (andere Farben darf das Auto nicht überall darstellen).
     * Nur für Row.addText, nie für Titel: Titel erlauben keine Farbe, die Car App Library wirft dann
     * eine IllegalArgumentException und das Auto meldet „Unerwarteter Fehler“.
     */
    protected fun colored(text: String, color: CarColor): CharSequence = SpannableString(text).apply {
        setSpan(ForegroundCarColorSpan.create(color), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /**
     * Kachel für die Startseite; ohne [open] ist sie nur eine Anzeige. Das Auto zeigt nur eine
     * Textzeile und schneidet nach etwa 15 Zeichen ab, [text] also kurz halten.
     */
    protected fun tile(title: String, text: String, icon: CarIcon, open: (() -> Screen)?) =
        GridItem.Builder().setTitle(title).setText(text).setImage(icon, GridItem.IMAGE_TYPE_ICON)
            .apply { open?.let { o -> setOnClickListener { screenManager.push(o()) } } }.build()

    protected fun browse(title: String, text: String, icon: CarIcon? = null, open: () -> Screen) =
        row(title, text).apply { icon?.let { setImage(it) } }
            .setBrowsable(true).setOnClickListener { screenManager.push(open()) }.build()

    /**
     * Feineinstellung (Sollwert, Betriebsart, Stufen). Die Play-Variante zeigt im Auto nur den Wert,
     * weil Googles IoT-Regeln (IT-1) solche Einstellungen während der Fahrt nicht erlauben.
     */
    protected fun setting(title: String, text: String, icon: CarIcon? = null, open: () -> Screen) =
        if (BuildConfig.CAR_FULL_CONTROL) browse(title, text, icon, open)
        else row(title, text).apply { icon?.let { setImage(it) } }.build()

    protected fun toggle(title: String, text: String, checked: Boolean, icon: CarIcon? = null, onChange: (Boolean) -> Unit) =
        row(title, text).apply { icon?.let { setImage(it) } }
            .setToggle(Toggle.Builder { onChange(it) }.setChecked(checked).build()).build()

    companion object {
        private val io = Executors.newSingleThreadExecutor()
        fun t(v: Int?) = v?.let { "$it °C" } ?: "–"
        fun onOff(v: Boolean) = if (v) "ein" else "aus"
        /** Uhrzeit der letzten Aktualisierung; ältere Daten mit Datum, damit man es sofort sieht. */
        fun stand(time: Long): String {
            val d = java.util.Date(time)
            val sameDay = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.GERMANY).let { it.format(d) == it.format(java.util.Date()) }
            return java.text.SimpleDateFormat(if (sameDay) "HH:mm" else "dd.MM. HH:mm", java.util.Locale.GERMANY).format(d)
        }
        /** Vorzeichenbehaftete Verschiebung der Heizkurve, z.B. „+2“. */
        fun sign(v: Int) = if (v > 0) "+$v" else "$v"
        fun kwh(v: Double) = "%.1f kWh".format(v).replace('.', ',')
    }
}

/** Startseite: das Wichtigste aus der Comfort-Cloud-Übersicht auf einen Blick. */
class HomeScreen(carContext: CarContext) : LwpScreen(carContext) {
    private var loading = false
    private var loadedOnce = false

    init {
        // Bei jedem Öffnen der Startseite (auch Rückkehr aus einer Unterseite) frisch laden,
        // außer die Daten sind jünger als 30 s
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START && repo.storage.isLoggedIn) {
                val age = System.currentTimeMillis() - (status?.fetchedAt ?: 0L)
                if (age > 30_000) reload()
            }
        })
    }

    private fun reload(fromTemplate: Boolean = false) {
        if (loading) return
        loading = true
        if (!fromTemplate) invalidate()
        background({ repo.refresh() }) {
            loading = false
            loadedOnce = true
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        if (!repo.storage.isLoggedIn) {
            return MessageTemplate.Builder("Bitte zuerst auf dem Handy in der LWP-App mit der Panasonic-ID anmelden.")
                .setTitle("WP Control")
                .setHeaderAction(Action.APP_ICON)
                .addAction(Action.Builder().setTitle("Erneut prüfen").setOnClickListener { invalidate() }.build())
                .build()
        }
        if (!loadedOnce && !loading) reload(fromTemplate = true)

        val s = status
        val refresh = ActionStrip.Builder()
            .addAction(Action.Builder().setTitle(if (loading) "Lädt …" else "Aktualisieren").setOnClickListener { reload() }.build())
            .build()
        val builder = GridTemplate.Builder()
            .setTitle(s?.let { "Außen ${t(it.outdoorTemperature)} · ${if (loading) "lädt …" else stand(it.fetchedAt)}" } ?: "Wärmepumpe")
            .setHeaderAction(Action.APP_ICON)
            .setActionStrip(refresh)

        if (s == null) {
            val err = repo.storage.lastError
            return if (loading || err == null) startScreen()
            else MessageTemplate.Builder("Keine Daten: $err").setTitle("WP Control").setHeaderAction(Action.APP_ICON)
                .addAction(Action.Builder().setTitle("Nochmal").setOnClickListener { reload() }.build()).build()
        }

        val zone = s.zones.firstOrNull()
        val day = today()
        val fullControl = BuildConfig.CAR_FULL_CONTROL
        val list = ItemList.Builder()
        // Oben links: was die Pumpe gerade macht, oder ob die letzte Änderung angekommen ist
        val change = recentChange()
        list.addItem(tile(
            if (change != null) "Änderung" else "Status",
            when {
                change != null -> changeText(change.result)
                repo.storage.lastError != null -> "⚠ Fehler"
                s.activity == Activity.HOT_WATER -> "Lädt WW"
                else -> s.activity.label
            },
            tinted(when (s.activity) {
                Activity.COOLING, Activity.DEFROST -> R.drawable.ic_ui_snow
                Activity.HOT_WATER -> R.drawable.ic_ui_drop
                else -> R.drawable.ic_ui_flame
            }, if (s.mode.isCooling) 0xFF5AB8FF.toInt() else 0xFFFF6B3D.toInt()),
        ) { StatusScreen(carContext) })
        list.addItem(tile("Betriebsart", (pending("mode") ?: s.operation.label).replace("+ Warmwasser", "+ WW"), tinted(R.drawable.ic_ui_sun, 0xFFFFC14D.toInt()),
            if (fullControl) ({ ModeScreen(carContext) }) else null))
        if (zone != null) {
            val set = pending("zone-${zone.id}")?.toIntOrNull() ?: if (s.mode.isCooling) zone.coolSet else zone.heatSet
            val value = if (zone.isOffset) "Heizkurve ${set?.let(::sign) ?: "–"}" else "Soll ${t(set)}"
            list.addItem(tile(zone.name, value, tinted(R.drawable.ic_ui_home, 0xFF3FD6C6.toInt()),
                if (fullControl) ({ TemperatureScreen(carContext, Target.ZONE) }) else null))
        }
        s.tank?.let { tank ->
            list.addItem(tile(
                "Warmwasser",
                // Ist/Soll
                if (tank.on) "${tank.temperatureNow ?: "–"}/${t(pending("tank-set")?.toIntOrNull() ?: tank.heatSet)}"
                else "Aus · ${t(tank.temperatureNow)}",
                tinted(R.drawable.ic_ui_drop, 0xFFFF7A6B.toInt()),
                if (fullControl) ({ TemperatureScreen(carContext, Target.TANK) }) else null,
            ))
        }
        list.addItem(tile(day?.let { "Heute ${kwh(it.total)}" } ?: "Verbrauch", day?.let { "≈ ${cost(it, LocalDate.now())}" } ?: "keine Daten",
            tinted(R.drawable.ic_ui_flow, 0xFF5AB8FF.toInt())) { ConsumptionScreen(carContext) })
        list.addItem(tile("Weitere", extrasSummary(s), tinted(R.drawable.ic_ui_power, 0xFFB69CFF.toInt())) { ExtrasScreen(carContext) })
        return builder.setSingleList(list.build()).build()
    }

    /**
     * Letzte Änderung, damit man auf der Startseite sieht, ob sie angekommen ist: 15 Minuten lang,
     * nach der Bestätigung nur 2 Minuten, damit die Kachel bald wieder den Status zeigt.
     */
    private fun recentChange() = repo.changeLog.latest()?.takeIf {
        val minutes = if (it.result == ChangeLog.Result.CONFIRMED) 2 else 15
        System.currentTimeMillis() - it.time < minutes * 60_000
    }

    private fun changeText(r: ChangeLog.Result) = when (r) {
        ChangeLog.Result.SENDING -> "wird gesendet"
        ChangeLog.Result.SENT -> "wird geprüft"
        ChangeLog.Result.CONFIRMED -> "✓ bestätigt"
        ChangeLog.Result.NOT_CONFIRMED -> "⚠ unbestätigt"
        ChangeLog.Result.ERROR -> "✗ Fehler"
    }

    /**
     * Startbild beim ersten Laden: Logo, Name und Hinweis. Im Auto sind keine eigenen Animationen
     * erlaubt, daher bleibt das Bild statisch und verschwindet, sobald die Daten da sind.
     */
    private fun startScreen(): Template = MessageTemplate.Builder("WP Control by Onuaslan\nLade Daten von der Wärmepumpe …")
        .setTitle("WP Control")
        .setHeaderAction(Action.APP_ICON)
        .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_launcher_foreground)).build())
        .build()

    /** Eine aktive Sonderfunktion mit Namen, mehrere nur als Anzahl. */
    private fun extrasSummary(s: HeatPumpStatus) = listOfNotNull(
        "Notbetrieb WW".takeIf { s.forceHotWater },
        "Leise ${s.quietMode}".takeIf { s.quietMode > 0 },
        "Powerful".takeIf { s.powerful > 0 },
        "Heizstab".takeIf { s.forceHeater },
        "Urlaub".takeIf { s.holidayTimer },
    ).let { if (it.size > 1) "${it.size} aktiv" else it.firstOrNull() ?: "nichts aktiv" }
}

/** Ausführlicher Status wie in der App-Übersicht. */
class StatusScreen(carContext: CarContext) : LwpScreen(carContext) {
    override fun onGetTemplate(): Template {
        val s = status ?: return PaneTemplate.Builder(Pane.Builder().setLoading(true).build()).setTitle("Status").build()
        val stand = stand(s.fetchedAt)
        val pane = Pane.Builder()
            .addRow(row("Gerade: ${s.activity.label}", if (s.on) "Anlage ein" else "Anlage aus")
                .setImage(tinted(R.drawable.ic_ui_flame, 0xFFFF6B3D.toInt())).build())
            .addRow(row("Außen ${t(s.outdoorTemperature)} · Vorlauf ${t(s.flowTemperature)}",
                "Warmwasser ${t(s.tank?.temperatureNow)}")
                .setImage(tinted(R.drawable.ic_ui_sun, 0xFF8FD9D0.toInt())).build())
            .addRow(row("Betriebsart: ${s.operation.label}", "Modus ${s.mode.label}")
                .setImage(tinted(R.drawable.ic_ui_sun, 0xFFFFC14D.toInt())).build())
            .addRow(row(if (s.faults.isEmpty()) "Keine Störung" else "Störung", s.faults.joinToString(", "),
                repo.storage.lastError?.let { "⚠ $it · Stand $stand" } ?: "Stand $stand").build())
            .addAction(Action.Builder().setTitle("Änderungsprotokoll").setOnClickListener { screenManager.push(ChangeLogScreen(carContext)) }.build())
            .build()
        return PaneTemplate.Builder(pane).setTitle("Status").setHeaderAction(Action.BACK).build()
    }
}

/** Auswahlliste mit einem markierten Eintrag (Betriebsart, Leise, Powerful). */
abstract class ChoiceScreen<T>(carContext: CarContext, private val title: String, private val key: String) : LwpScreen(carContext) {
    abstract fun options(s: HeatPumpStatus): List<T>
    abstract fun label(o: T): String
    abstract fun selected(s: HeatPumpStatus): T
    abstract fun apply(o: T): (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit

    override fun onGetTemplate(): Template {
        val s = status ?: return ListTemplate.Builder().setTitle(title).setLoading(true).build()
        val opts = options(s)
        val shown = pending(key)?.let { p -> opts.firstOrNull { label(it) == p } } ?: selected(s)
        val list = ItemList.Builder()
        opts.forEach { list.addItem(Row.Builder().setTitle(label(it)).build()) }
        list.setOnSelectedListener { i ->
            val o = opts[i]
            if (o != shown) send(key, title, label(o), { label(selected(it)) }, apply(o))
        }
        list.setSelectedIndex(opts.indexOf(shown).coerceAtLeast(0))
        return ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

class ModeScreen(carContext: CarContext) : ChoiceScreen<Operation>(carContext, "Betriebsart", "mode") {
    override fun options(s: HeatPumpStatus) =
        listOf(Operation.HEAT_AND_WATER, Operation.HEAT, Operation.WATER, Operation.COOL_AND_WATER, Operation.COOL)
            .filter { s.coolingSupported || !it.cooling }
    override fun label(o: Operation) = o.label
    override fun selected(s: HeatPumpStatus) = s.operation
    override fun apply(o: Operation): (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit =
        { c, p, cur -> c.setOperation(p, cur, o) }
}

class QuietScreen(carContext: CarContext) : ChoiceScreen<Int>(carContext, "Leise-Modus", "quiet") {
    override fun options(s: HeatPumpStatus) = listOf(0, 1, 2, 3)
    override fun label(o: Int) = if (o == 0) "Aus" else "Stufe $o"
    override fun selected(s: HeatPumpStatus) = s.quietMode
    override fun apply(o: Int): (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit = { c, p, _ -> c.setQuietMode(p, o) }
}

class PowerfulScreen(carContext: CarContext) : ChoiceScreen<PowerfulTime>(carContext, "Powerful", "powerful") {
    override fun options(s: HeatPumpStatus) = PowerfulTime.entries.toList()
    override fun label(o: PowerfulTime) = o.label
    override fun selected(s: HeatPumpStatus) = PowerfulTime.fromApi(s.powerful)
    override fun apply(o: PowerfulTime): (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit = { c, p, _ -> c.setPowerful(p, o) }
}

enum class Target { ZONE, TANK }

/** Solltemperatur mit − / +; gesendet wird, wenn 2 s lang nicht mehr getippt wurde. */
class TemperatureScreen(carContext: CarContext, private val target: Target) : LwpScreen(carContext) {
    private data class Range(val name: String, val set: Int?, val min: Int, val max: Int, val now: Int?, val offset: Boolean)

    private fun range(s: HeatPumpStatus): Range? = when (target) {
        Target.ZONE -> s.zones.firstOrNull()?.let { z ->
            if (s.mode.isCooling) Range(z.name, z.coolSet, z.coolMin ?: 5, z.coolMax ?: 30, z.temperatureNow, z.isOffset)
            else Range(z.name, z.heatSet, z.heatMin ?: 5, z.heatMax ?: 60, z.temperatureNow, z.isOffset)
        }
        Target.TANK -> s.tank?.let { Range("Warmwasser", it.heatSet, it.heatMin ?: 40, it.heatMax ?: 65, it.temperatureNow, false) }
    }

    /** Gleicher Schlüssel wie in der Handy-App, damit beide dieselbe Eingabe entprellen. */
    private fun key(s: HeatPumpStatus) = if (target == Target.TANK) "tank-set" else "zone-${s.zones.firstOrNull()?.id ?: 1}"

    private fun step(delta: Int) {
        val s = status ?: return
        val r = range(s) ?: return
        val base = pending(key(s))?.toIntOrNull() ?: r.set ?: return
        val value = (base + delta).coerceIn(r.min, r.max)
        val cooling = s.mode.isCooling
        val zoneId = s.zones.firstOrNull()?.id
        val what = if (target == Target.TANK) "Warmwasser-Soll" else "${s.zones.firstOrNull()?.name ?: "Zone"}-Soll"
        send(key(s), what, value.toString(), { st -> range(st)?.set?.toString() }, action = { c, p, _ ->
            when (target) {
                Target.ZONE -> c.setZoneTemperature(p, zoneId ?: 1, value, cooling)
                Target.TANK -> c.setTankTemperature(p, value)
            }
        })
    }

    override fun onGetTemplate(): Template {
        val s = status
            ?: return PaneTemplate.Builder(Pane.Builder().setLoading(true).build()).setTitle("Solltemperatur").build()
        val r = range(s)
            ?: return PaneTemplate.Builder(Pane.Builder().setLoading(true).build()).setTitle("Solltemperatur").build()
        val k = key(s)
        val waiting = pending(k) != null
        val shown = pending(k)?.toIntOrNull() ?: r.set
        val isTank = target == Target.TANK
        // Rot = wärmer, Blau = kälter; Warmwasser-Wert gelb, Heizen rot, Kühlen blau
        val accent = if (isTank) CarColor.YELLOW else if (s.mode.isCooling) CarColor.BLUE else CarColor.RED
        val thermo = tinted(R.drawable.ic_ui_thermo, 0xFFFFB36B.toInt())
        val icon = if (isTank) tinted(R.drawable.ic_ui_drop, 0xFFFF7A6B.toInt()) else tinted(R.drawable.ic_ui_home, 0xFF3FD6C6.toInt())
        val pane = Pane.Builder()
        if (r.offset) {
            // Bei der Heizkurve ist der Wert keine Temperatur, sondern eine Verschiebung der Kurve
            pane.addRow(Row.Builder()
                .setTitle("Verschiebung")
                .addText(colored(shown?.let(::sign) ?: "–", accent))
                .addText(if (waiting) "wird gesendet …" else "${sign(r.min)} bis ${sign(r.max)}")
                .setImage(icon).build())
            // Gemessener Wert. Beim Warmwasserladen liegt er weit über der Heizkurve.
            pane.addRow(row("Vorlauf jetzt ${t(r.now)}", if (s.activity == Activity.HOT_WATER) "lädt gerade Warmwasser" else "")
                .setImage(thermo).build())
            if (!s.mode.isCooling) {
                // Zielwert am kältesten Punkt der Kurve. Die Cloud liefert ihn nicht, er kommt aus den App-Einstellungen.
                val curve = repo.storage
                pane.addRow(row("Heizkurve: ${t(curve.curveFlow + (shown ?: 0))} bei ${t(curve.curveOutdoor)}")
                    .setImage(tinted(R.drawable.ic_ui_flow, 0xFFFFB36B.toInt())).build())
            }
        } else {
            pane.addRow(Row.Builder()
                .setTitle("Soll")
                .addText(colored(t(shown), accent))
                .addText(if (waiting) "wird gesendet …" else "${r.min} bis ${r.max} °C")
                .setImage(icon).build())
            pane.addRow(row("Ist ${t(r.now)}").setImage(thermo).build())
        }
        pane.addAction(Action.Builder().setTitle(if (r.offset) "−  Kälter" else "−  1 °C").setBackgroundColor(CarColor.BLUE).setOnClickListener { step(-1) }.build())
        pane.addAction(Action.Builder().setTitle(if (r.offset) "+  Wärmer" else "+  1 °C").setBackgroundColor(CarColor.RED).setOnClickListener { step(+1) }.build())
        return PaneTemplate.Builder(pane.build()).setTitle(r.name).setHeaderAction(Action.BACK).build()
    }
}

/** Verbrauch heute und gestern, aufgeteilt wie im Comfort-Cloud-Monitor. */
class ConsumptionScreen(carContext: CarContext) : LwpScreen(carContext) {
    override fun onGetTemplate(): Template {
        val today = today()
        val yesterday = repo.storage.consumption(LocalDate.now().minusDays(1).toString())
        fun parts(d: DayConsumption) = listOfNotNull(
            "Heizen ${kwh(d.hours.sumOf { it.heat })}",
            "WW ${kwh(d.hours.sumOf { it.hotWater })}",
            d.hours.sumOf { it.cool }.takeIf { it > 0 }?.let { "Kühlen ${kwh(it)}" },
        ).joinToString(" · ")
        val pane = Pane.Builder()
        if (today == null && yesterday == null) {
            pane.addRow(row("Noch keine Verbrauchsdaten", "Auf der Startseite aktualisieren").build())
        }
        today?.let { pane.addRow(row("Heute ${kwh(it.total)} · ≈ ${cost(it, LocalDate.now())}", parts(it)).build()) }
        yesterday?.let { pane.addRow(row("Gestern ${kwh(it.total)} · ≈ ${cost(it, LocalDate.now().minusDays(1))}", parts(it)).build()) }
        today?.hours?.filter { it.total > 0 }?.maxByOrNull { it.total }?.let {
            pane.addRow(row("Höchste Stunde heute", "${it.hour}–${it.hour + 1} Uhr: ${kwh(it.total)}").build())
        }
        return PaneTemplate.Builder(pane.build()).setTitle("Verbrauch").setHeaderAction(Action.BACK).build()
    }
}

/** Sonderfunktionen aus der App: Notbetrieb WW, Leise, Powerful, Heizstab, Urlaub, Ein/Aus. */
class ExtrasScreen(carContext: CarContext) : LwpScreen(carContext) {
    override fun onGetTemplate(): Template {
        val s = status ?: return ListTemplate.Builder().setTitle("Weitere Funktionen").setLoading(true).build()
        val list = ItemList.Builder()
            .addItem(toggle("Warmwasser erzwingen", "Notbetrieb WW", pendingBool("force", s.forceHotWater), tinted(R.drawable.ic_ui_drop, 0xFFFF7A6B.toInt())) { on ->
                send("force", "Warmwasser erzwingen", onOff(on), { onOff(it.forceHotWater) }, { c, p, _ -> c.setForceHotWater(p, on) })
            })
            .addItem(setting("Leise-Modus", pending("quiet") ?: if (s.quietMode == 0) "Aus" else "Stufe ${s.quietMode}", tinted(R.drawable.ic_ui_quiet, 0xFFB69CFF.toInt())) { QuietScreen(carContext) })
            .addItem(setting("Powerful", pending("powerful") ?: PowerfulTime.fromApi(s.powerful).label, tinted(R.drawable.ic_ui_bolt, 0xFFFFC14D.toInt())) { PowerfulScreen(carContext) })
            .addItem(toggle("Zusatzheizung erzwingen", "Heizstab", pendingBool("heater", s.forceHeater), tinted(R.drawable.ic_ui_heater, 0xFFFF7A6B.toInt())) { on ->
                send("heater", "Zusatzheizung", onOff(on), { onOff(it.forceHeater) }, { c, p, _ -> c.setForceHeater(p, on) })
            })
            .addItem(toggle("Urlaubsmodus", "", pendingBool("holiday", s.holidayTimer), tinted(R.drawable.ic_ui_holiday, 0xFF5AB8FF.toInt())) { on ->
                send("holiday", "Urlaubsmodus", onOff(on), { onOff(it.holidayTimer) }, { c, p, _ -> c.setHolidayTimer(p, on) })
            })
            .addItem(toggle("Wärmepumpe", if (pendingBool("power", s.on)) "Ein" else "Aus", pendingBool("power", s.on), tinted(R.drawable.ic_ui_power, 0xFF3FD6C6.toInt())) { on ->
                send("power", "Wärmepumpe", onOff(on), { onOff(it.on) }, { c, p, _ -> c.setPower(p, on) })
            })
            .build()
        return ListTemplate.Builder().setTitle("Weitere Funktionen").setHeaderAction(Action.BACK).setSingleList(list).build()
    }
}

/** Die letzten Änderungen: was, wann, von wo, und ob die Pumpe sie bestätigt hat. */
class ChangeLogScreen(carContext: CarContext) : LwpScreen(carContext) {
    override fun onGetTemplate(): Template {
        val entries = repo.changeLog.all()
        if (entries.isEmpty()) {
            return MessageTemplate.Builder("Noch keine Änderungen gesendet.")
                .setTitle("Änderungsprotokoll").setHeaderAction(Action.BACK).build()
        }
        val list = ItemList.Builder()
        entries.take(20).forEach { e ->
            list.addItem(row("${e.clock.substringAfter(' ').take(5)} ${e.title}", e.summary, e.origin).build())
        }
        return ListTemplate.Builder().setTitle("Änderungsprotokoll").setHeaderAction(Action.BACK)
            .setSingleList(list.build()).build()
    }
}
