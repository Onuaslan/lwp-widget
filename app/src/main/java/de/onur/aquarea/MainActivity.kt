package de.onur.aquarea

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Typeface
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import de.onur.aquarea.api.HeatPump
import de.onur.aquarea.api.HeatPumpStatus
import de.onur.aquarea.api.ModeCommand
import de.onur.aquarea.api.Operation
import de.onur.aquarea.api.PowerfulTime
import de.onur.aquarea.api.activity
import de.onur.aquarea.api.coolingSupported
import de.onur.aquarea.api.operation
import java.util.concurrent.Executors

/**
 * Einfache App: Anmeldung, Geräteauswahl und Steuerung.
 * Die eigentliche Anzeige ist das Widget auf dem Startbildschirm.
 */
class MainActivity : Activity() {
    private val repo by lazy { Repository.get(this) }
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var pull: PullToRefreshLayout
    private var pumps: List<HeatPump> = emptyList()
    private var analysisCard: LinearLayout? = null
    private var backfillButton: Button? = null
    private var backfillInfo: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
        }
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        pull = PullToRefreshLayout(this, ScrollView(this).apply { addView(content) }) { reload() }
        root.addView(pull, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val frame = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF1C3F47.toInt(), 0xFF0E2328.toInt(), 0xFF0A191D.toInt()),
            )
        }
        frame.addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(frame)
        if (savedInstanceState == null) playIntro(frame)
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        repo.backfillListener = onBackfill
        render()
        // Hintergrund-Abruf auch ohne Widget: für Meldungen und den Urlaubsplan
        if (repo.storage.isLoggedIn) {
            RefreshJob.schedulePeriodic(this)
            Watcher.ensureChannel(this)
            if (repo.storage.notifyFaults || repo.storage.notifyLimit) askNotificationPermission()
        }
    }

    /** Bei jedem Öffnen (auch Rückkehr aus dem Hintergrund) aktualisieren, außer die Daten sind jünger als 30 s. */
    override fun onResume() {
        super.onResume()
        if (!repo.storage.isLoggedIn || loading) return
        val age = System.currentTimeMillis() - (repo.storage.status?.fetchedAt ?: 0L)
        if (age > 30_000) reload()
    }

    /** Kurze Start-Animation: das Logo zeichnet sich (kalt → warm) und blendet dann aus. Auf Android 12+ folgt sie dem System-Startbild. */
    private fun playIntro(frame: FrameLayout) {
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_logo_air_animated)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val name = TextView(this).apply {
            text = "WP Control"
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        val by = TextView(this).apply {
            text = "by Onuaslan"
            textSize = 15f
            setTextColor(0xFF9FC3C9.toInt())
            gravity = Gravity.CENTER
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(logo, LinearLayout.LayoutParams(dp(200), dp(200)))
            addView(name, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(by, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.splash_bg))
            isClickable = true
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        frame.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        (logo.drawable as? AnimatedVectorDrawable)?.start()
        overlay.postDelayed({
            overlay.animate().alpha(0f).setDuration(260).withEndAction { frame.removeView(overlay) }.start()
        }, 1300)
    }

    override fun onDestroy() {
        if (repo.backfillListener === onBackfill) repo.backfillListener = null
        executor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Ansichten

    private fun render() {
        content.removeAllViews()
        if (!repo.storage.isLoggedIn) renderLogin() else renderDevice()
    }

    private fun renderLogin() {
        content.addView(header("Panasonic-ID", null))
        content.addView(text("Melde dich mit denselben Zugangsdaten an wie in der Comfort-Cloud-App.", secondary = true))
        val card = card()
        val email = EditText(this).apply {
            hint = "E-Mail"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(repo.storage.email.orEmpty())
            styleInput()
        }
        val password = EditText(this).apply {
            hint = "Passwort"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            styleInput()
        }
        card.addView(email)
        card.addView(password)
        card.addView(gradientButton("Anmelden") {
            val e = email.text.toString().trim()
            val p = password.text.toString()
            if (e.isEmpty() || p.isEmpty()) return@gradientButton toast("Bitte E-Mail und Passwort eingeben")
            background({ repo.login(e, p) }) { list ->
                pumps = list
                if (list.isEmpty()) toast("Angemeldet, aber keine Wärmepumpe im Konto gefunden")
                render()
                reload()
            }
        })
        content.addView(card)
        content.addView(text(
            "Die App nutzt dieselbe Schnittstelle wie die Comfort-Cloud-App. Zugangsdaten bleiben " +
                "verschlüsselt auf diesem Gerät und gehen nur an Panasonic.",
            secondary = true, small = true,
        ))
    }

    private fun renderDevice() {
        val storage = repo.storage
        val status = storage.status
        val stand = when {
            loading -> "wird aktualisiert …"
            status != null -> "Aktualisiert ${de.onur.aquarea.car.LwpScreen.stand(status.fetchedAt)} Uhr"
            else -> null
        }
        content.addView(header(status?.name ?: storage.selectedPump?.name ?: "Wärmepumpe", stand))

        if (pumps.size > 1) {
            val spinner = Spinner(this)
            spinner.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, pumps.map { it.name }) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    super.getView(position, convertView, parent).also { (it as? TextView)?.setTextColor(COL_TEXT) }
            }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            spinner.setSelection(pumps.indexOfFirst { it.guid == storage.selectedPump?.guid }.coerceAtLeast(0))
            spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pumps[pos].guid != storage.selectedPump?.guid) {
                        storage.selectedPump = pumps[pos]
                        storage.status = null
                        reload()
                    }
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
            }
            content.addView(spinner)
        }

        storage.lastError?.let { content.addView(text("⚠ $it", color = 0xFFFF9A8A.toInt())) }
        if (status == null) {
            content.addView(text("Lade Daten …", secondary = true))
            return
        }

        val powerOn = pendBool("power", status.on)
        // Hero: Was macht die Pumpe gerade, dazu Außen / Vorlauf / Warmwasser
        val act = status.activity
        val actIcon = when (act) {
            de.onur.aquarea.api.Activity.HEATING -> R.drawable.ic_ui_flame
            de.onur.aquarea.api.Activity.COOLING, de.onur.aquarea.api.Activity.DEFROST -> R.drawable.ic_ui_snow
            de.onur.aquarea.api.Activity.HOT_WATER -> R.drawable.ic_ui_drop
            else -> R.drawable.ic_ui_power
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x2E3FD6C6, 0x38FF6B3D)).apply {
                cornerRadius = dp(26).toFloat(); setStroke(dp(1), 0x1FFFFFFF)
            }
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(14) }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val topText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        topText.addView(text("Gerade", secondary = true, small = true))
        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actRow.addView(icon(actIcon, 0xFFFF9A4D.toInt(), 30))
        actRow.addView(TextView(this).apply {
            text = act.label; textSize = 32f; setTypeface(typeface, Typeface.BOLD); setTextColor(COL_TEXT)
            setPadding(dp(8), 0, 0, 0)
        })
        topText.addView(actRow)
        top.addView(topText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(circleButton(R.drawable.ic_ui_power, if (powerOn) 0x2EFFFFFF else 0x55FF6B3D, COL_TEXT) {
            control("power", "Wärmepumpe", onOff(!powerOn), { onOff(it.on) }) { c, p, _ -> c.setPower(p, !powerOn) }
        })
        hero.addView(top)
        val tiles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
        }
        fun tile(ic: Int, color: Int, label: String, value: String, last: Boolean = false) {
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply { setColor(0x38000000); cornerRadius = dp(16).toFloat() }
                setPadding(dp(12), dp(10), dp(12), dp(12))
            }
            val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            l.addView(icon(ic, color, 16))
            l.addView(TextView(this).apply { text = label; textSize = 12f; setTextColor(color); setPadding(dp(5), 0, 0, 0) })
            t.addView(l)
            t.addView(TextView(this).apply { text = value; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(COL_TEXT); setPadding(0, dp(4), 0, 0) })
            tiles.addView(t, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (!last) marginEnd = dp(8) })
        }
        fun deg(v: Int?) = v?.let { "$it °C" } ?: "–"
        tile(R.drawable.ic_ui_sun, 0xFF8FD9D0.toInt(), "Außen", deg(status.outdoorTemperature))
        tile(R.drawable.ic_ui_flow, 0xFFFFB36B.toInt(), "Vorlauf", deg(status.flowTemperature))
        tile(R.drawable.ic_ui_drop, 0xFFFF8F7A.toInt(), "WW", deg(status.tank?.temperatureNow), last = true)
        hero.addView(tiles)
        if (status.faults.isNotEmpty()) hero.addView(text("⚠ ${status.faults.joinToString()}", color = 0xFFFFC2B8.toInt()))
        content.addView(hero)

        // Betriebsart: alle Stufen wie am Panel und im Widget, aktive Art mit Farbverlauf
        val activeOp = pend("mode")?.let { l -> Operation.entries.firstOrNull { it.label == l } } ?: status.operation
        val opTiles = listOf(
            Triple(Operation.HEAT_AND_WATER, R.drawable.ic_ui_mode_heat_water, "Heizen + WW"),
            Triple(Operation.HEAT, R.drawable.ic_ui_mode_heat, "Heizen"),
            Triple(Operation.WATER, R.drawable.ic_ui_mode_water, "Warmwasser"),
            Triple(Operation.COOL_AND_WATER, R.drawable.ic_ui_mode_cool_water, "Kühlen + WW"),
            Triple(Operation.COOL, R.drawable.ic_ui_mode_cool, "Kühlen"),
        ).filter { status.coolingSupported || !it.first.cooling }
        val forceOn = pendBool("force", status.forceHotWater)
        val modeTiles = mutableListOf<View>()
        for ((op, res, label) in opTiles) {
            modeTiles += modeTile(res, label, op == activeOp) {
                control("mode", "Betriebsart", op.label, { it.operation.label }) { c, p, s -> c.setOperation(p, s, op) }
            }
        }
        status.tank?.let {
            modeTiles += modeTile(R.drawable.ic_ui_mode_force, "Notbetrieb WW", forceOn) {
                control("force", "Notbetrieb WW", onOff(!forceOn), { onOff(it.forceHotWater) }) { c, p, _ -> c.setForceHotWater(p, !forceOn) }
            }
        }
        modeTiles.chunked(3).forEachIndexed { r, rowTiles ->
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = if (r == (modeTiles.size - 1) / 3) dp(14) else dp(8) }
            }
            for (k in 0 until 3) {
                val v = rowTiles.getOrNull(k) ?: View(this)
                line.addView(v, LinearLayout.LayoutParams(0, dp(84), 1f).apply { if (k < 2) marginEnd = dp(8) })
            }
            content.addView(line)
        }

        // Zonen
        for (zone in status.zones) {
            val cooling = status.mode.isCooling
            val set = pend("zone-${zone.id}")?.toIntOrNull() ?: if (cooling) zone.coolSet else zone.heatSet
            val min = (if (cooling) zone.coolMin else zone.heatMin) ?: -5
            val max = (if (cooling) zone.coolMax else zone.heatMax) ?: 5
            val setLabel = when {
                set == null -> "–"
                zone.isOffset -> if (set > 0) "+$set" else "$set"
                else -> "$set °"
            }
            content.addView(settingCard(
                R.drawable.ic_ui_home, 0xFF8FD9D0.toInt(), "${zone.name} · Soll",
                "Ist ${deg(zone.temperatureNow)}" + if (zone.isOffset) " · Heizkurve" else "",
                setLabel, set != null, intArrayOf(0xFF3FD6C6.toInt(), 0xFFFFC14D.toInt()),
                onMinus = { if (set != null && set > min) control("zone-${zone.id}", "${zone.name}-Soll", "${set - 1}", zoneSet(zone.id, cooling)) { c, p, _ -> c.setZoneTemperature(p, zone.id, set - 1, cooling) } },
                onPlus = { if (set != null && set < max) control("zone-${zone.id}", "${zone.name}-Soll", "${set + 1}", zoneSet(zone.id, cooling)) { c, p, _ -> c.setZoneTemperature(p, zone.id, set + 1, cooling) } },
            ))
        }

        // Warmwasser
        status.tank?.let { tank ->
            val set = pend("tank-set")?.toIntOrNull() ?: tank.heatSet
            val tankOn = pendBool("tank-power", tank.on)
            val card = settingCard(
                R.drawable.ic_ui_drop, 0xFFFF8F7A.toInt(), "WW · Soll",
                "Ist ${deg(tank.temperatureNow)}" + if (tankOn) "" else " · aus",
                set?.let { "$it °" } ?: "–", set != null, intArrayOf(0xFFFFC14D.toInt(), 0xFFFF6B3D.toInt()),
                onMinus = { if (set != null && set > (tank.heatMin ?: 40)) control("tank-set", "Warmwasser-Soll", "${set - 1}", { it.tank?.heatSet?.toString() }) { c, p, _ -> c.setTankTemperature(p, set - 1) } },
                onPlus = { if (set != null && set < (tank.heatMax ?: 65)) control("tank-set", "Warmwasser-Soll", "${set + 1}", { it.tank?.heatSet?.toString() }) { c, p, _ -> c.setTankTemperature(p, set + 1) } },
            )
            card.addView(pill(if (tankOn) "Warmwasser ausschalten" else "Warmwasser einschalten") {
                control("tank-power", "Warmwasser", onOff(!tankOn), { onOff(it.tank?.on == true) }) { c, p, s -> c.setTankPower(p, s, !tankOn) }
            }.also { (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
            content.addView(card)
        }

        // Weitere Funktionen: Leise, Powerful, Heizstab, Urlaub
        content.addView(text("Weitere Funktionen", bold = true).also { (it.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(8) })
        fun quietText(v: Int) = if (v == 0) "Aus" else "Stufe $v"
        val quietNow = pend("quiet")?.let { t -> (0..3).first { quietText(it) == t } } ?: status.quietMode
        val quietNext = (quietNow + 1) % 4
        val powerNow = pend("powerful")?.let { l -> PowerfulTime.entries.first { it.label == l } } ?: PowerfulTime.fromApi(status.powerful)
        val powerNext = PowerfulTime.entries[(powerNow.ordinal + 1) % PowerfulTime.entries.size]
        val heaterOn = pendBool("heater", status.forceHeater)
        val holidayOn = pendBool("holiday", status.holidayTimer)
        val extraTiles = listOf(
            modeTile(R.drawable.ic_ui_quiet, "Leise", quietNow > 0, 30, quietText(quietNow)) {
                control("quiet", "Leise-Modus", quietText(quietNext), { quietText(it.quietMode) }) { c, p, _ -> c.setQuietMode(p, quietNext) }
            },
            modeTile(R.drawable.ic_ui_bolt, "Powerful", powerNow != PowerfulTime.OFF, 30, powerNow.label) {
                control("powerful", "Powerful", powerNext.label, { PowerfulTime.fromApi(it.powerful).label }) { c, p, _ -> c.setPowerful(p, powerNext) }
            },
            modeTile(R.drawable.ic_ui_heater, "Heizstab", heaterOn, 30, onOff(heaterOn)) {
                control("heater", "Zusatzheizung", onOff(!heaterOn), { onOff(it.forceHeater) }) { c, p, _ -> c.setForceHeater(p, !heaterOn) }
            },
            modeTile(R.drawable.ic_ui_holiday, "Urlaub", holidayOn, 30, onOff(holidayOn)) {
                control("holiday", "Urlaubsmodus", onOff(!holidayOn), { onOff(it.holidayTimer) }) { c, p, _ -> c.setHolidayTimer(p, !holidayOn) }
            },
        )
        extraTiles.chunked(2).forEachIndexed { r, rowTiles ->
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = if (r == 1) dp(14) else dp(8) }
            }
            rowTiles.forEachIndexed { k, v -> line.addView(v, LinearLayout.LayoutParams(0, dp(96), 1f).apply { if (k == 0) marginEnd = dp(8) }) }
            content.addView(line)
        }

        renderCosts()
        renderHoliday(status)
        renderAnalysis()
        renderTariffSettings()
        renderNotifySettings()
        renderPvSettings()

        renderChangeLog()
        content.addView(pill("Aktualisieren") { reload() })
        if (!hasWidget()) {
            content.addView(text(
                "Widget hinzufügen: lange auf den Startbildschirm drücken → Widgets → „WP Control“.",
                secondary = true, small = true,
            ))
            if (Build.VERSION.SDK_INT >= 26) {
                content.addView(pill("Widget jetzt hinzufügen") {
                    val mgr = AppWidgetManager.getInstance(this)
                    if (mgr.isRequestPinAppWidgetSupported) {
                        mgr.requestPinAppWidget(ComponentName(this, LwpWidgetProvider::class.java), null, null)
                    } else toast("Dein Startbildschirm unterstützt das nicht – bitte manuell hinzufügen")
                })
            }
        }
        content.addView(pill("Abmelden") {
            executor.execute { repo.logout() }
            pumps = emptyList()
            LwpWidgetProvider.renderAll(this)
            render()
        })
    }

    // ------------------------------------------------------------------ Kosten, Urlaub, Auswertung, Einstellungen

    /** Geschätzte Kosten heute, diese Woche und diesen Monat, mit Vergleich. */
    private fun renderCosts() {
        val storage = repo.storage
        val today = java.time.LocalDate.now()
        val tariff = storage.tariff
        val card = card()
        card.addView(text("Kosten (Schätzung)", bold = true))
        val todayKwh = storage.consumption(today.toString())?.total ?: 0.0
        val week = Periods.week(storage, 0, today)
        val month = Periods.month(storage, 0, today)
        fun row(label: String, kwh: Double, from: java.time.LocalDate, days: Int, cmp: String?) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            line.addView(text(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            line.addView(text(Periods.kwh(kwh), secondary = true, small = true).apply { setPadding(0, dp(4), dp(10), dp(6)) })
            line.addView(text("≈ " + Periods.euro(Periods.cost(storage, kwh, from, days)), bold = true, color = 0xFFD7F0C8.toInt()))
            card.addView(line)
            cmp?.let { card.addView(text(it, secondary = true, small = true).apply { setPadding(0, 0, 0, dp(4)) }) }
        }
        fun pct(p: PeriodView) = p.changePct?.let { (if (it > 0) "+$it" else "−${-it}") + " % zu ${p.compareLabel}" }
        row("Heute", todayKwh, today, 1, null)
        row("Diese Woche", week.total, week.firstDay, week.days, pct(week))
        row(Periods.monthLong(java.time.YearMonth.from(today)).substringBefore(" ") + " bisher", month.total, month.firstDay, month.days, pct(month))
        val yearKwh = Periods.yearKwhBefore(storage, today) + todayKwh
        val ct = tariff.currentCt(yearKwh)
        val note = buildString {
            append(String.format(java.util.Locale.GERMANY, "Arbeitspreis jetzt %.2f ct/kWh", ct))
            if (tariff.mode == de.onur.aquarea.api.TariffMode.AUTO) {
                append(String.format(java.util.Locale.GERMANY, " (Wärmepumpe %s seit 1.1.)", Periods.kwh(yearKwh, 0)))
            }
            if (tariff.includeBaseFee) append(String.format(java.util.Locale.GERMANY, ", Pauschale %.2f € pro Tag", tariff.baseFeePerDay))
            append(". Schätzung: Die Preisstufe hängt am Jahresverbrauch des ganzen Zählers, die Cloud kennt nur die Wärmepumpe.")
        }
        card.addView(text(note, secondary = true, small = true))
        content.addView(card)
    }

    /** Urlaubsmodus mit Datum: ab dem ersten Tag an, am Rückkehrtag (00:00) wieder aus. */
    private fun renderHoliday(status: HeatPumpStatus) {
        val storage = repo.storage
        val card = card()
        card.addView(text("Urlaubsmodus planen", bold = true))
        val fmt = java.time.format.DateTimeFormatter.ofPattern("EE, d. MMM yyyy", java.util.Locale.GERMANY)
        val from = storage.holidayFrom?.let { java.time.LocalDate.parse(it) }
        val back = storage.holidayBack?.let { java.time.LocalDate.parse(it) }
        card.addView(text(
            when {
                from != null && back != null && storage.holidayStarted -> "Läuft · zurück am ${back.format(fmt)}. Dann schaltet die App den Urlaubsmodus aus."
                from != null && back != null -> "Geplant: ab ${from.format(fmt)}, zurück am ${back.format(fmt)}."
                status.holidayTimer -> "Urlaubsmodus ist gerade an (ohne Plan)."
                else -> "Kein Urlaub geplant. Die Pumpe senkt im Urlaubsmodus Heizung und Warmwasser ab."
            },
            secondary = from == null,
        ))
        var pickFrom = from ?: java.time.LocalDate.now()
        var pickBack = back ?: pickFrom.plusDays(7)
        val fromBtn = pill("Ab: ${pickFrom.format(fmt)}") {}
        val backBtn = pill("Zurück am: ${pickBack.format(fmt)}") {}
        fun pick(start: java.time.LocalDate, done: (java.time.LocalDate) -> Unit) {
            android.app.DatePickerDialog(this, { _, y, m, d -> done(java.time.LocalDate.of(y, m + 1, d)) }, start.year, start.monthValue - 1, start.dayOfMonth)
                .apply { datePicker.minDate = System.currentTimeMillis() - 1000 }
                .show()
        }
        fromBtn.setOnClickListener {
            pick(pickFrom) { d ->
                pickFrom = d
                if (!pickBack.isAfter(d)) pickBack = d.plusDays(1)
                fromBtn.text = "Ab: ${d.format(fmt)}"
                backBtn.text = "Zurück am: ${pickBack.format(fmt)}"
            }
        }
        backBtn.setOnClickListener {
            pick(pickBack) { d ->
                if (!d.isAfter(pickFrom)) return@pick toast("Der Rückkehrtag muss nach dem ersten Urlaubstag liegen")
                pickBack = d
                backBtn.text = "Zurück am: ${d.format(fmt)}"
            }
        }
        card.addView(fromBtn)
        card.addView(backBtn)
        card.addView(gradientButton(if (from != null) "Plan ändern" else "Urlaub planen") {
            storage.holidayFrom = pickFrom.toString()
            storage.holidayBack = pickBack.toString()
            storage.holidayStarted = false
            RefreshJob.schedulePeriodic(this)
            toast("Geplant. Die App schaltet den Urlaubsmodus am ${pickFrom.dayOfMonth}.${pickFrom.monthValue}. ein und am ${pickBack.dayOfMonth}.${pickBack.monthValue}. aus.")
            // Beginnt der Urlaub heute, gleich ausführen
            if (!pickFrom.isAfter(java.time.LocalDate.now())) background({ Watcher.check(this); repo.refresh() }) { render() } else render()
        }.also { (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
        if (from != null) {
            card.addView(pill("Plan löschen") {
                val wasStarted = storage.holidayStarted
                storage.holidayFrom = null
                storage.holidayBack = null
                storage.holidayStarted = false
                if (wasStarted && status.holidayTimer) {
                    control("holiday", "Urlaubsmodus", "aus", { onOff(it.holidayTimer) }) { c, p, _ -> c.setHolidayTimer(p, false) }
                }
                render()
            })
        }
        card.addView(text("Die Comfort Cloud kennt nur Urlaub ein/aus. Den Plan führt diese App aus (Prüfung alle 15 Minuten, Android kann das etwas verzögern).", secondary = true, small = true))
        content.addView(card)
    }

    /** Außentemperatur gegen Verbrauch: ab wann lohnt sich Heizen, wie viel kostet 1 °C kälter. */
    private fun renderAnalysis() {
        val card = card()
        analysisCard = card
        content.addView(card)
        fillAnalysis(card)
    }

    /** Inhalt der Auswertungs-Karte. Wird beim Wechsel des Zeitraums und nach dem Nachladen allein neu gezeichnet. */
    private fun fillAnalysis(card: LinearLayout) {
        card.removeAllViews()
        val storage = repo.storage
        val days = storage.analysisDays
        val today = java.time.LocalDate.now()
        val stats = storage.dailyStats().filter { it.date >= today.minusDays(days.toLong()).toString() && it.date < today.toString() }
        val analysis = de.onur.aquarea.api.HeatingAnalysis.of(stats)
        card.addView(text("Außentemperatur gegen Verbrauch", bold = true))
        card.addView(text("Zeitraum: letzte $days Tage", secondary = true, small = true))
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ANALYSIS_DAYS.forEachIndexed { i, d ->
            chips.addView(TextView(this).apply {
                val on = d == days
                text = "$d"
                contentDescription = "Letzte $d Tage"
                isSelected = on
                textSize = 14f
                gravity = Gravity.CENTER
                if (on) setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (on) 0xFF0E2328.toInt() else COL_TEXT)
                background = if (on) gradient(dp(14)) else GradientDrawable().apply { setColor(0x1AFFFFFF); cornerRadius = dp(14).toFloat() }
                setOnClickListener {
                    storage.analysisDays = d
                    repo.clearBackfillResult()
                    fillAnalysis(card)
                }
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (i > 0) marginStart = dp(6) })
        }
        card.addView(chips, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        val img = ImageView(this).apply { adjustViewBounds = true }
        val widthPx = resources.displayMetrics.widthPixels - dp(64)
        val heightPx = (widthPx * 0.62f).toInt()
        img.setImageBitmap(AnalysisChart.render(stats, analysis, widthPx, heightPx, resources.displayMetrics.density))
        card.addView(img, LinearLayout.LayoutParams(MATCH_PARENT, heightPx))
        val withTemp = stats.count { it.outdoorTemp != null }
        if (analysis != null) {
            val ct = storage.tariff.currentCt(Periods.yearKwhBefore(storage, java.time.LocalDate.now()))
            val perDegreeEur = analysis.kwhPerDegree * ct / 100
            card.addView(text(String.format(java.util.Locale.GERMANY,
                "Pro 1 °C kälter braucht die Pumpe etwa %.1f kWh mehr am Tag (≈ %.2f €).", analysis.kwhPerDegree, perDegreeEur)))
            analysis.heatingLimit?.let {
                card.addView(text(String.format(java.util.Locale.GERMANY,
                    "Heizgrenze ≈ %.0f °C: Darüber wird kaum noch geheizt. Darunter steigt der Verbrauch mit jedem Grad.", it)))
            }
            // Tabelle nach Temperaturbereich
            val bins = stats.filter { it.outdoorTemp != null }.groupBy { floor5(it.outdoorTemp!!) }.toSortedMap()
            for ((lo, days) in bins) {
                val avg = days.map { it.total }.average()
                val eur = Periods.cost(storage, avg, java.time.LocalDate.now(), 1)
                card.addView(text(String.format(java.util.Locale.GERMANY, "%d bis %d °C: Ø %.1f kWh/Tag ≈ %.2f € (%d Tage)", lo, lo + 5, avg, eur, days.size), small = true))
            }
        } else {
            card.addView(text("Für die Auswertung braucht es mindestens 3 Tage mit unterschiedlicher Außentemperatur. Bisher: $withTemp.", secondary = true))
        }
        card.addView(text("Basis: $withTemp von $days Tagen, Heizen ohne Warmwasser.", secondary = true, small = true))
        val button = pill("") {
            if (repo.backfillState.running) repo.cancelBackfill() else repo.startBackfill(storage.analysisDays)
        }
        val info = text("", secondary = true, small = true)
        backfillButton = button
        backfillInfo = info
        card.addView(button)
        card.addView(info)
        showBackfill()
    }

    /** Knopf und Statuszeile an den Stand des Nachladens anpassen. */
    private fun showBackfill() {
        val state = repo.backfillState
        backfillButton?.text = if (state.running) "Anhalten" else "Letzte ${repo.storage.analysisDays} Tage nachladen"
        backfillInfo?.text = state.text.orEmpty()
        backfillInfo?.visibility = if (state.text == null) View.GONE else View.VISIBLE
    }

    private val onBackfill: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && repo.storage.isLoggedIn) {
                // während des Ladens nur den Text ändern, am Ende das Diagramm neu zeichnen
                if (repo.backfillState.running) showBackfill() else analysisCard?.let(::fillAnalysis)
            }
        }
    }

    private fun floor5(t: Double) = (kotlin.math.floor(t / 5) * 5).toInt()

    /** Strompreis mit zwei Stufen, Pauschale und Art der Berechnung. */
    private fun renderTariffSettings() {
        val storage = repo.storage
        val t = storage.tariff
        val card = card()
        card.addView(text("Strompreis (brutto)", bold = true))
        fun field(hint: String, value: Double): EditText = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.GERMANY, "%.2f", value).removeSuffix(",00"))
            styleInput()
        }
        fun labeled(label: String, e: EditText) {
            card.addView(text(label, secondary = true, small = true))
            card.addView(e)
        }
        val p1 = field("ct/kWh", t.tier1Ct)
        val p2 = field("ct/kWh", t.tier2Ct)
        val th = field("kWh", t.thresholdKwh)
        val fee = field("€", t.baseFeeYearEur)
        labeled("Stufe 1, ct/kWh", p1)
        labeled("Stufe 2, ct/kWh", p2)
        labeled("Grenze zwischen den Stufen, kWh pro Jahr", th)
        labeled("Grundpauschale, € pro Jahr", fee)
        val modes = de.onur.aquarea.api.TariffMode.entries
        val spinner = Spinner(this)
        spinner.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, modes.map { it.label }) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                super.getView(position, convertView, parent).also { (it as? TextView)?.setTextColor(COL_TEXT) }
        }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(modes.indexOf(t.mode))
        card.addView(text("Berechnung", secondary = true, small = true))
        card.addView(spinner)
        val feeBox = android.widget.CheckBox(this).apply {
            text = "Pauschale anteilig pro Tag mitrechnen"
            setTextColor(COL_TEXT)
            isChecked = t.includeBaseFee
        }
        card.addView(feeBox)
        card.addView(gradientButton("Speichern") {
            fun num(e: EditText, fallback: Double) = e.text.toString().trim().replace(',', '.').toDoubleOrNull()?.takeIf { it >= 0 } ?: fallback
            storage.tariff = t.copy(
                tier1Ct = num(p1, t.tier1Ct), tier2Ct = num(p2, t.tier2Ct), thresholdKwh = num(th, t.thresholdKwh),
                baseFeeYearEur = num(fee, t.baseFeeYearEur), mode = modes[spinner.selectedItemPosition], includeBaseFee = feeBox.isChecked,
            )
            toast("Strompreis gespeichert")
            LwpWidgetProvider.renderAll(this)
            if (storage.tariff.mode == de.onur.aquarea.api.TariffMode.AUTO) reload() else render()
        })
        content.addView(card)
    }

    /** Meldungen bei Störung und wenn der Tagesverbrauch über dem Grenzwert liegt. */
    private fun renderNotifySettings() {
        val storage = repo.storage
        val card = card()
        card.addView(text("Benachrichtigungen", bold = true))
        val faults = android.widget.CheckBox(this).apply {
            text = "Bei Störung der Wärmepumpe"; setTextColor(COL_TEXT); isChecked = storage.notifyFaults
        }
        val limit = android.widget.CheckBox(this).apply {
            text = "Wenn der Tagesverbrauch über dem Grenzwert liegt"; setTextColor(COL_TEXT); isChecked = storage.notifyLimit
        }
        val kwh = EditText(this).apply {
            hint = "Grenzwert kWh pro Tag"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.GERMANY, "%.0f", storage.limitKwh))
            styleInput()
        }
        card.addView(faults)
        card.addView(limit)
        card.addView(text("Grenzwert, kWh pro Tag", secondary = true, small = true))
        card.addView(kwh)
        card.addView(gradientButton("Speichern") {
            storage.notifyFaults = faults.isChecked
            storage.notifyLimit = limit.isChecked
            kwh.text.toString().trim().replace(',', '.').toFloatOrNull()?.takeIf { it > 0 }?.let { storage.limitKwh = it }
            if (faults.isChecked || limit.isChecked) {
                Watcher.ensureChannel(this)
                RefreshJob.schedulePeriodic(this)
                askNotificationPermission()
            }
            toast("Gespeichert")
        })
        card.addView(text("Geprüft wird bei jedem Abruf im Hintergrund (etwa alle 15 Minuten). Jede Meldung kommt nur einmal: eine Störung, bis sie weg ist, der Grenzwert einmal pro Tag.", secondary = true, small = true))
        content.addView(card)
    }

    /** PV-Überschuss → Warmwasser: Werte kommen aus der PV-App, Schwellen hier einstellbar. */
    private fun renderPvSettings() {
        val s = PvSurplus.settings(this)
        val card = card()
        card.addView(text("PV-Überschuss → Warmwasser", bold = true))
        val pv = PvSurplus.reading(this)
        val run = PvSurplus.run(this)
        val info = when {
            pv == null -> "Noch keine Werte von der PV-App empfangen. Die PV-App schickt sie nach jedem Abruf."
            else -> {
                val ageMin = (System.currentTimeMillis() - pv.time) / 60_000
                val surplus = de.onur.aquarea.api.PvSurplusRule.available(s, pv).toInt()
                val draw = de.onur.aquarea.api.PvSurplusRule.draw(pv).toInt()
                (if (surplus > 0) "Überschuss $surplus W" else "Bezug $draw W") + " · vor $ageMin min"
            }
        }
        card.addView(text(info, secondary = true, small = true))
        if (run != null) {
            val since = java.time.Instant.ofEpochMilli(run.startedAt).atZone(java.time.ZoneId.systemDefault()).toLocalTime().toString().take(5)
            card.addView(text("Läuft seit $since · danach wieder ${run.previous.label}", color = 0xFFFF9A4D.toInt(), small = true))
        }
        PvSurplus.lastNote(this)?.let { card.addView(text("Zuletzt: $it", secondary = true, small = true)) }

        val enabled = android.widget.CheckBox(this).apply {
            text = "Automatik einschalten"; setTextColor(COL_TEXT); isChecked = s.enabled
        }
        val force = android.widget.CheckBox(this).apply {
            text = "Sofort starten („Warmwasser erzwingen“ dazuschalten)"; setTextColor(COL_TEXT); isChecked = s.forceHotWater
        }
        card.addView(enabled)
        fun num(label: String, value: Int): EditText {
            card.addView(text(label, secondary = true, small = true))
            return EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(value.toString())
                styleInput()
            }.also { card.addView(it) }
        }
        val start = num("Einschalten ab Überschuss (W)", s.startSurplusW)
        val target = num("Warmwasser-Ziel (°C), dann wieder zurück", s.targetTemp)
        val hyst = num("Nur starten, wenn Speicher so viel kälter als das Ziel ist (K)", s.hysteresisK)
        val stop = num("Abschalten ab Netzbezug + Batterie-Entladung (W)", s.stopDrawW)
        val minRun = num("Mindestlaufzeit (min)", s.minRunMinutes)
        val maxRun = num("Höchstlaufzeit (min)", s.maxRunMinutes)
        val battery = num("Batterieladung zählt als Überschuss ab Ladestand (%, 101 = nie)", s.batteryFullPct)
        card.addView(force)
        card.addView(gradientButton("Speichern") {
            fun v(e: EditText, fallback: Int, range: IntRange) = e.text.toString().trim().toIntOrNull()?.coerceIn(range) ?: fallback
            val new = s.copy(
                enabled = enabled.isChecked,
                startSurplusW = v(start, s.startSurplusW, 100..20000),
                targetTemp = v(target, s.targetTemp, 35..65),
                hysteresisK = v(hyst, s.hysteresisK, 1..20),
                stopDrawW = v(stop, s.stopDrawW, 0..20000),
                minRunMinutes = v(minRun, s.minRunMinutes, 0..240),
                maxRunMinutes = v(maxRun, s.maxRunMinutes, 15..600),
                batteryFullPct = v(battery, s.batteryFullPct, 0..101),
                forceHotWater = force.isChecked,
            )
            PvSurplus.saveSettings(this, new)
            if (new.enabled) {
                RefreshJob.schedulePeriodic(this)
                Watcher.ensureChannel(this)
                askNotificationPermission()
            }
            toast("Gespeichert")
            // Ausschalten während eines Laufs stellt sofort zurück
            background({ PvSurplus.evaluate(this) }) { render() }
        })
        card.addView(text(
            "Bei genug Überschuss und kaltem Speicher merkt sich die App die Betriebsart (z. B. Heizen), schaltet " +
                "Warmwasser dazu und stellt das Speicher-Soll auf das Ziel. Ist das Ziel erreicht oder der Überschuss weg " +
                "(frühestens nach der Mindestlaufzeit), stellt sie alles wieder zurück. Änderst du die Betriebsart in der " +
                "Zwischenzeit von Hand, bleibt sie so. Die PV-App muss installiert und angemeldet sein.",
            secondary = true, small = true,
        ))
        content.addView(card)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    // ------------------------------------------------------------------ Aktionen

    private var loading = false

    private fun reload() {
        loading = true
        render()
        background({
            if (pumps.isEmpty()) pumps = runCatching { repo.pumps() }.getOrDefault(emptyList())
            // Monatsdaten für Kosten, Woche und Vorjahresvergleich
            val months = Periods.neededMonths(ViewMode.WEEK, 0) + Periods.neededMonths(ViewMode.MONTH, 0)
            repo.refresh(listOf(0, 1), months).also { runCatching { Watcher.check(this) } }
        }, always = { loading = false; render() }) {
            LwpWidgetProvider.renderAll(this)
        }
    }

    private fun pend(key: String) = repo.pendingTarget(key)

    private fun pendBool(key: String, current: Boolean) = pend(key)?.let { it == "ein" } ?: current

    /**
     * Änderung vormerken: Sie geht erst an die Pumpe, wenn 2 s lang nichts mehr getippt wurde
     * (siehe [Repository.queue]). Die Anzeige zeigt den neuen Wert sofort, das Änderungsprotokoll
     * nur den zuletzt gesendeten und sein Ergebnis.
     */
    private fun control(
        key: String,
        what: String,
        target: String,
        read: (HeatPumpStatus) -> String?,
        action: (de.onur.aquarea.api.ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit,
    ) {
        repo.queue(key, "Handy", what, target, read, action,
            onStep = { e ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (e.result) {
                        ChangeLog.Result.SENDING -> toast("$what → $target: wird gesendet …")
                        ChangeLog.Result.SENT -> toast("$what → $target: gesendet, prüfe …")
                        else -> Unit
                    }
                    render()
                }
            },
            onDone = { e ->
                runOnUiThread {
                    if (e != null) toast("$what → $target: ${e.summary}")
                    LwpWidgetProvider.renderAll(this)
                    if (!isFinishing && !isDestroyed) render()
                }
            },
        )
        render()
    }

    private fun onOff(v: Boolean) = if (v) "ein" else "aus"

    private fun zoneSet(id: Int, cooling: Boolean): (HeatPumpStatus) -> String? = { s ->
        s.zones.firstOrNull { it.id == id }?.let { if (cooling) it.coolSet else it.heatSet }?.toString()
    }

    private fun modeLabel(s: HeatPumpStatus) = when (s.mode) {
        de.onur.aquarea.api.Mode.HEAT -> ModeCommand.HEAT.label
        de.onur.aquarea.api.Mode.COOL -> ModeCommand.COOL.label
        de.onur.aquarea.api.Mode.AUTO_HEAT, de.onur.aquarea.api.Mode.AUTO_COOL -> ModeCommand.AUTO.label
        else -> "Aus"
    }

    /** Die letzten Änderungen mit Ergebnis, damit man sieht, ob sie bei der Pumpe angekommen sind. */
    private fun renderChangeLog() {
        val entries = repo.changeLog.all()
        val card = card()
        card.addView(text("Änderungsprotokoll", bold = true))
        if (entries.isEmpty()) card.addView(text("Noch keine Änderungen gesendet.", secondary = true))
        entries.take(15).forEach { e ->
            val color = when (e.result) {
                ChangeLog.Result.CONFIRMED -> 0xFF6FE3B0.toInt()
                ChangeLog.Result.ERROR, ChangeLog.Result.NOT_CONFIRMED -> 0xFFFF9A8A.toInt()
                else -> 0xFFBFD8DA.toInt()
            }
            card.addView(text("${e.clock}  ${e.title}", small = true))
            card.addView(text("${e.summary} · ${e.origin}", small = true, color = color))
        }
        if (entries.isNotEmpty()) card.addView(pill("Protokoll leeren") { repo.changeLog.clear(); render() })
        content.addView(card)
    }

    private fun <T> background(work: () -> T, always: () -> Unit = {}, done: (T) -> Unit) {
        progress.visibility = View.VISIBLE
        executor.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.visibility = View.INVISIBLE
                pull.setRefreshing(false)
                always()
                result.onSuccess(done).onFailure { toast(it.message ?: "Fehler: ${it.javaClass.simpleName}") }
            }
        }
    }

    private fun hasWidget() = LwpWidgetProvider.widgetIds(this).isNotEmpty()

    // ------------------------------------------------------------------ kleine UI-Helfer (Design „Dunkel mit Glas“)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun gradient(radius: Int) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF3FD6C6.toInt(), 0xFFFFC14D.toInt(), 0xFFFF6B3D.toInt()),
    ).apply { cornerRadius = radius.toFloat() }

    /** Kachel für eine Betriebsart mit dem Original-Symbol; aktiv = Farbverlauf. */
    private fun modeTile(res: Int, label: String, on: Boolean, iconDp: Int = 40, sub: String? = null, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        val fg = if (on) 0xFF0E2328.toInt() else 0xFFBFD8DA.toInt()
        background = if (on) gradient(dp(18)) else GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(18).toFloat() }
        isClickable = true
        setOnClickListener { onClick() }
        addView(ImageView(context).apply {
            setImageResource(res)
            setColorFilter(fg)
            alpha = if (on) 1f else 0.8f
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(if (iconDp == 40) 56 else iconDp), dp(iconDp))
        })
        addView(TextView(context).apply {
            text = label; gravity = Gravity.CENTER_HORIZONTAL; textSize = 12f
            setTypeface(typeface, Typeface.BOLD); setTextColor(fg); setPadding(0, dp(6), 0, 0)
        })
        sub?.let {
            addView(TextView(context).apply { text = it; gravity = Gravity.CENTER_HORIZONTAL; textSize = 11f; setTextColor(fg); alpha = 0.8f })
        }
    }

    private fun icon(res: Int, color: Int, sizeDp: Int) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(color)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** Kopf mit Logo, Titel und Untertitel. */
    private fun header(titleText: String, sub: String?) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) }
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_logo_air_static)
            background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(12).toFloat() }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        col.addView(TextView(context).apply { text = "WP Control"; textSize = 21f; setTypeface(typeface, Typeface.BOLD); setTextColor(COL_TEXT) })
        col.addView(TextView(context).apply { text = listOfNotNull(titleText, sub).joinToString(" · "); textSize = 12f; setTextColor(COL_SECONDARY) })
        addView(col)
    }

    private fun text(t: String, secondary: Boolean = false, bold: Boolean = false, small: Boolean = false, color: Int? = null) = TextView(this).apply {
        text = t
        textSize = if (small) 12f else if (bold) 16f else 15f
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setTextColor(color ?: if (secondary) COL_SECONDARY else COL_TEXT)
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glass()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    private fun glass() = GradientDrawable().apply {
        setColor(0x12FFFFFF); cornerRadius = dp(22).toFloat(); setStroke(dp(1), 0x1AFFFFFF)
    }

    private fun EditText.styleInput() {
        setTextColor(COL_TEXT); setHintTextColor(COL_SECONDARY)
        background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(14).toFloat() }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) }
    }

    private fun circleButton(res: Int, bg: Int, fg: Int, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(res); setColorFilter(fg)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }
        setPadding(dp(11), dp(11), dp(11), dp(11))
        layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Karte mit Titel, Untertitel und − / + wie im Entwurf. */
    private fun settingCard(
        ic: Int, color: Int, titleText: String, sub: String, value: String, enabled: Boolean, accent: IntArray,
        onMinus: () -> Unit, onPlus: () -> Unit,
    ): LinearLayout {
        val card = card()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val t = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        t.addView(icon(ic, color, 18))
        t.addView(TextView(this).apply { text = titleText; textSize = 14f; setTextColor(color); setPadding(dp(6), 0, 0, 0) })
        left.addView(t)
        left.addView(TextView(this).apply { text = sub; textSize = 12f; setTextColor(COL_SECONDARY); setPadding(0, dp(2), 0, 0) })
        row.addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = "−"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(COL_TEXT)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x1AFFFFFF) }
            isEnabled = enabled; alpha = if (enabled) 1f else 0.4f
            setOnClickListener { onMinus() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        row.addView(TextView(this).apply {
            text = value; textSize = 24f; setTypeface(typeface, Typeface.BOLD); setTextColor(COL_TEXT); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(68), WRAP_CONTENT))
        row.addView(TextView(this).apply {
            text = "+"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(0xFF0E2328.toInt())
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, accent).apply { shape = GradientDrawable.OVAL }
            isEnabled = enabled; alpha = if (enabled) 1f else 0.4f
            setOnClickListener { onPlus() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        card.addView(row)
        return card
    }

    /** Heller Glas-Knopf in voller Breite. */
    private fun pill(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(COL_TEXT)
        stateListAnimator = null
        background = GradientDrawable().apply { setColor(0x1AFFFFFF); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0x1FFFFFFF) }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun gradientButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(0xFF0E2328.toInt())
        setTypeface(typeface, Typeface.BOLD)
        stateListAnimator = null
        background = gradient(dp(18))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(50)).apply { topMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private companion object {
        /** Wählbare Zeiträume der Auswertung in Tagen. */
        val ANALYSIS_DAYS = listOf(7, 30, 60, 90, 180, 365)
        const val COL_TEXT = 0xFFEAF6F6.toInt()
        const val COL_SECONDARY = 0xFF8FB3B8.toInt()
    }
}
