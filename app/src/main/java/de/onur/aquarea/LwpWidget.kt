package de.onur.aquarea

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import de.onur.aquarea.api.Activity
import de.onur.aquarea.api.ComfortCloudClient
import de.onur.aquarea.api.Operation
import de.onur.aquarea.api.activity
import de.onur.aquarea.api.coolingSupported
import de.onur.aquarea.api.operation
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Das Widget im Look des Comfort-Cloud-Monitors (Ansicht „Tag“) plus Live-Werten. */
class LwpWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) = RefreshJob.schedulePeriodic(context)

    override fun onDisabled(context: Context) {
        // Der Hintergrund-Abruf läuft weiter, wenn Meldungen oder ein Urlaubsplan ihn brauchen
        val s = Storage(context)
        // Die PV-Automatik braucht die Abrufe auch ohne Widget, sonst wird am Ziel nicht zurückgestellt
        val pvActive = PvSurplus.settings(context).enabled || PvSurplus.run(context) != null
        if (!s.notifyFaults && !s.notifyLimit && s.holidayFrom == null && !pvActive) RefreshJob.cancelPeriodic(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { WidgetRenderer.render(context, manager, it) }
        RefreshJob.schedulePeriodic(context)
        RefreshJob.runNow(context)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        WidgetRenderer.render(context, manager, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        val storage = Storage(context)
        ids.forEach { storage.setDayOffset(it, 0) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val manager = AppWidgetManager.getInstance(context)
        val storage = Storage(context)
        when (intent.action) {
            ACTION_REFRESH -> refreshDirect(context)
            ACTION_SELECT_OP -> {
                val status = storage.status ?: return
                val target = intent.getStringExtra(EXTRA_OP)?.let { runCatching { Operation.valueOf(it) }.getOrNull() } ?: return
                // Auswahl sofort anzeigen; gesendet wird erst nach 2 Sekunden ohne weiteres Tippen
                storage.pendingOperation = target.name
                storage.dhwPendingUntil = System.currentTimeMillis() + 60_000
                val seq = storage.opSeq + 1
                storage.opSeq = seq
                LwpWidgetProvider.renderAll(context)
                debounced(context, isLatest = { storage.opSeq == seq }) {
                    val current = storage.status ?: status
                    if (target == current.operation) {
                        // ist schon so eingestellt – nichts zu senden
                        storage.dhwPendingUntil = 0
                        storage.pendingOperation = null
                        return@debounced
                    }
                    storage.opSentSeq = seq
                    LwpWidgetProvider.renderAll(context)
                    try {
                        val repo = Repository.get(context)
                        repo.client.setOperation(pump(context, storage), current, target)
                        storage.lastError = null
                        RefreshJob.refreshAfterCommand(context)
                    } catch (e: Exception) {
                        storage.lastError = "Umschalten fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName)
                        if (storage.opSeq == seq) {
                            storage.dhwPendingUntil = 0
                            storage.pendingOperation = null
                        }
                    }
                }
            }
            ACTION_TOGGLE_FORCE -> {
                val status = storage.status ?: return
                val base = if (storage.forcePendingUntil > System.currentTimeMillis()) storage.forcePendingTarget else status.forceHotWater
                val target = !base
                storage.forcePendingTarget = target
                storage.forcePendingUntil = System.currentTimeMillis() + 60_000
                val seq = storage.forceSeq + 1
                storage.forceSeq = seq
                LwpWidgetProvider.renderAll(context)
                debounced(context, isLatest = { storage.forceSeq == seq }) {
                    val current = storage.status ?: status
                    if (target == current.forceHotWater) {
                        storage.forcePendingUntil = 0
                        return@debounced
                    }
                    storage.forceSentSeq = seq
                    LwpWidgetProvider.renderAll(context)
                    try {
                        Repository.get(context).client.setForceHotWater(pump(context, storage), target)
                        storage.lastError = null
                        RefreshJob.refreshAfterCommand(context)
                    } catch (e: Exception) {
                        storage.lastError = "Warmwasser erzwingen fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName)
                        if (storage.forceSeq == seq) storage.forcePendingUntil = 0
                    }
                }
            }
            ACTION_TANK_MINUS, ACTION_TANK_PLUS -> {
                val status = storage.status ?: return
                val tank = status.tank ?: return
                val pendingNow = storage.tankPendingUntil > System.currentTimeMillis()
                val base = if (pendingNow) storage.tankPendingTarget else tank.heatSet ?: return
                val target = (base + if (intent.action == ACTION_TANK_PLUS) 1 else -1)
                    .coerceIn(tank.heatMin ?: 40, tank.heatMax ?: 65)
                // Wert sofort anzeigen; gesendet wird erst 2 s nach dem letzten Tippen
                storage.tankPendingTarget = target
                storage.tankPendingUntil = System.currentTimeMillis() + 60_000
                val seq = storage.tankSeq + 1
                storage.tankSeq = seq
                LwpWidgetProvider.renderAll(context)
                debounced(context, isLatest = { storage.tankSeq == seq }) {
                    val current = storage.status ?: status
                    if (target == current.tank?.heatSet) {
                        storage.tankPendingUntil = 0
                        return@debounced
                    }
                    storage.tankSentSeq = seq
                    LwpWidgetProvider.renderAll(context)
                    val repo = Repository.get(context)
                    val now = System.currentTimeMillis()
                    try {
                        repo.client.setTankTemperature(pump(context, storage), target)
                        storage.lastError = null
                        repo.changeLog.put(ChangeLog.Entry(now, now, "Widget", "Warmwasser-Soll", current.tank?.heatSet?.toString(), "$target", ChangeLog.Result.SENT))
                        RefreshJob.refreshAfterCommand(context)
                    } catch (e: Exception) {
                        storage.lastError = "Warmwasser-Soll fehlgeschlagen: " + (e.message ?: e.javaClass.simpleName)
                        repo.changeLog.put(ChangeLog.Entry(now, now, "Widget", "Warmwasser-Soll", current.tank?.heatSet?.toString(), "$target", ChangeLog.Result.ERROR, detail = e.message))
                        if (storage.tankSeq == seq) storage.tankPendingUntil = 0
                    }
                }
            }
            ACTION_VIEW -> {
                val mode = intent.getStringExtra(EXTRA_VIEW)?.let { runCatching { ViewMode.valueOf(it) }.getOrNull() } ?: return
                storage.setViewMode(id, mode)
                WidgetRenderer.render(context, manager, id)
                if (needsData(storage, mode, 0)) refreshDirect(context)
            }
            ACTION_PREV, ACTION_NEXT -> {
                val delta = if (intent.action == ACTION_PREV) 1 else -1
                val mode = storage.viewMode(id)
                val maxBack = when (mode) {
                    ViewMode.DAY -> MAX_DAYS_BACK
                    ViewMode.WEEK -> MAX_WEEKS_BACK
                    ViewMode.MONTH -> MAX_MONTHS_BACK
                }
                val offset = (storage.dayOffset(id) + delta).coerceIn(0, maxBack)
                storage.setDayOffset(id, offset)
                WidgetRenderer.render(context, manager, id)
                // fehlende oder unvollständige Daten nachladen
                if (needsData(storage, mode, offset)) refreshDirect(context)
            }
        }
    }

    /** Fehlen für diese Ansicht noch Daten (oder sind sie unvollständig)? */
    private fun needsData(storage: Storage, mode: ViewMode, offset: Int): Boolean = when (mode) {
        ViewMode.DAY -> storage.consumption(LocalDate.now().minusDays(offset.toLong()).toString())?.isFinal() != true
        else -> Periods.neededMonths(mode, offset).any { m ->
            !m.isAfter(java.time.YearMonth.now()) && storage.period(m.toString())?.isFinal() != true
        }
    }

    /**
     * Wartet 2 Sekunden und führt [send] nur aus, wenn seitdem nicht erneut getippt wurde.
     * goAsync() hält den Empfänger so lange am Leben.
     */
    private fun debounced(context: Context, isLatest: () -> Boolean, send: () -> Unit) {
        val result = goAsync()
        Thread {
            try {
                Thread.sleep(DEBOUNCE_MS)
                if (isLatest()) {
                    send()
                    LwpWidgetProvider.renderAll(context)
                }
            } catch (_: InterruptedException) {
            } finally {
                result.finish()
            }
        }.start()
    }

    /**
     * Aktualisieren sofort hier ausführen statt über den JobScheduler: Den verschiebt Android bei
     * selten benutzten Apps teils um Stunden, dann stand nur „Aktualisiere …“ da.
     */
    private fun refreshDirect(context: Context) {
        val storage = Storage(context)
        if (!Refresher.running.compareAndSet(false, true)) {
            LwpWidgetProvider.renderAll(context)
            return
        }
        storage.refreshingSince = System.currentTimeMillis()
        LwpWidgetProvider.renderAll(context)
        val result = goAsync()
        val worker = Thread {
            try {
                Refresher.run(context)
            } finally {
                storage.refreshingSince = 0
                Refresher.running.set(false)
                LwpWidgetProvider.renderAll(context)
            }
        }
        Thread {
            try {
                worker.start()
                worker.join(Refresher.MAX_WAIT_MS)
                if (worker.isAlive) {
                    // läuft im Hintergrund weiter; bis dahin eine klare Meldung statt endlos „Aktualisiere …“
                    storage.lastError = "Panasonic antwortet nicht – bitte später nochmal tippen"
                    storage.refreshingSince = 0
                    LwpWidgetProvider.renderAll(context)
                }
            } finally {
                result.finish()
            }
        }.start()
    }

    private fun pump(context: Context, storage: Storage) =
        storage.selectedPump ?: Repository.get(context).pumps().first().also { storage.selectedPump = it }

    companion object {
        private const val DEBOUNCE_MS = 2000L
        const val ACTION_REFRESH = "de.onur.aquarea.REFRESH"
        const val ACTION_PREV = "de.onur.aquarea.PREV_DAY"
        const val ACTION_NEXT = "de.onur.aquarea.NEXT_DAY"
        const val ACTION_SELECT_OP = "de.onur.aquarea.SELECT_OPERATION"
        const val EXTRA_OP = "operation"
        const val ACTION_TOGGLE_FORCE = "de.onur.aquarea.TOGGLE_FORCE_DHW"
        const val ACTION_TANK_MINUS = "de.onur.aquarea.TANK_MINUS"
        const val ACTION_TANK_PLUS = "de.onur.aquarea.TANK_PLUS"
        const val ACTION_VIEW = "de.onur.aquarea.VIEW_MODE"
        const val EXTRA_VIEW = "view"
        const val MAX_DAYS_BACK = 13
        const val MAX_WEEKS_BACK = 52
        const val MAX_MONTHS_BACK = 24

        fun widgetIds(context: Context): IntArray =
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, LwpWidgetProvider::class.java))

        /** Alle Widgets mit den gespeicherten Werten neu zeichnen. */
        fun renderAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            widgetIds(context).forEach { WidgetRenderer.render(context, manager, it) }
        }
    }
}

object WidgetRenderer {
    private val dateFormat = DateTimeFormatter.ofPattern("dd MM yyyy")
    private val shortDate = DateTimeFormatter.ofPattern("d.M.")

    fun render(context: Context, manager: AppWidgetManager, id: Int, refreshing: Boolean = false) {
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val options = manager.getAppWidgetOptions(id)

        // Ab Android 12 meldet der Launcher die genauen Größen (Hoch- und Querformat).
        // Dann bekommt jede Größe ihr eigenes, exakt passendes Diagramm.
        if (Build.VERSION.SDK_INT >= 31) {
            val sizes: List<SizeF>? = if (Build.VERSION.SDK_INT >= 33) {
                options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
            } else {
                @Suppress("DEPRECATION")
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            }
            if (!sizes.isNullOrEmpty()) {
                val distinct = sizes.distinctBy { it.width.roundToInt() to it.height.roundToInt() }.take(16)
                val map = distinct.associateWith { buildViews(context, id, it.width.roundToInt(), it.height.roundToInt(), refreshing) }
                manager.updateAppWidget(id, RemoteViews(map))
                return
            }
        }

        // Ältere Launcher: Hochformat = minWidth × maxHeight, Querformat = maxWidth × minHeight
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        fun opt(key: String, fallback: Int) = options.getInt(key, fallback).takeIf { it > 0 } ?: fallback
        val widthDp = if (landscape) opt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 400) else opt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 300)
        val heightDp = if (landscape) opt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 200) else opt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 300)
        manager.updateAppWidget(id, buildViews(context, id, widthDp, heightDp, refreshing))
    }

    private enum class Layout { PORTRAIT, SPLIT, COMPACT }

    private fun buildViews(context: Context, id: Int, widthDp: Int, heightDp: Int, refreshing: Boolean): RemoteViews {
        val storage = Storage(context)
        // 4×3 und breiter: Querformat (Hauptlayout). Flach wie 4×2: kompakt. Deutlich höher als breit: Hochformat.
        val layout = when {
            heightDp < 215 && widthDp >= 240 -> Layout.COMPACT
            widthDp >= heightDp * 1.05f -> Layout.SPLIT
            else -> Layout.PORTRAIT
        }
        val views = RemoteViews(
            context.packageName,
            when (layout) {
                Layout.PORTRAIT -> R.layout.widget_lwp
                Layout.SPLIT -> R.layout.widget_lwp_wide
                Layout.COMPACT -> R.layout.widget_lwp_compact
            },
        )
        val status = storage.status
        val mode = storage.viewMode(id)
        val offset = storage.dayOffset(id)
        val today = LocalDate.now()
        val faults = status?.faults.orEmpty()

        // --- Oben Außen, Vorlauf, WW. Darunter das Statusfeld: groß, was die Pumpe tut, plus Zusatzzeilen
        // (Kompakt „3°“, Querformat „3°C“, Hochformat „3 °C“, damit alles in die Zeile passt)
        val unit = when (layout) {
            Layout.COMPACT -> "°"
            Layout.SPLIT -> "°C"
            Layout.PORTRAIT -> " °C"
        }
        views.setTextViewText(R.id.outdoor, status?.outdoorTemperature?.let { "$it$unit" } ?: "–")
        views.setTextViewText(R.id.flow, status?.flowTemperature?.let { "$it$unit" } ?: "–")
        views.setTextViewText(R.id.tank_temp, status?.tank?.temperatureNow?.let { "$it$unit" } ?: "–")
        val activity = status?.activity
        val tankNow = status?.tank
        val activityText = when {
            faults.isNotEmpty() -> "Störung"
            activity == Activity.HOT_WATER && layout == Layout.COMPACT -> "WW"
            else -> activity?.label ?: "–"
        }
        // Lange Wörter („Warmwasser“) etwas kleiner, damit sie ganz hineinpassen
        val bigSp = when (layout) {
            Layout.PORTRAIT -> 20f
            Layout.SPLIT -> 20f
            Layout.COMPACT -> 13f
        }
        views.setTextViewTextSize(R.id.activity, android.util.TypedValue.COMPLEX_UNIT_SP, if (activityText.length > 7 && layout != Layout.COMPACT) bigSp * 0.78f else bigSp)
        views.setTextViewText(R.id.activity, activityText)
        views.setTextColor(R.id.activity, context.getColor(if (faults.isNotEmpty()) R.color.fault_text else R.color.text_primary))
        views.setImageViewResource(
            R.id.activity_dot,
            when {
                faults.isNotEmpty() -> R.drawable.dot_fault
                activity == Activity.HEATING -> R.drawable.dot_heat
                activity == Activity.HOT_WATER -> R.drawable.dot_hot_water
                activity == Activity.DEFROST -> R.drawable.dot_defrost
                activity == Activity.COOLING -> R.drawable.dot_cool
                else -> R.drawable.dot_idle
            }
        )
        views.setInt(R.id.status_box, "setBackgroundResource", if (faults.isNotEmpty()) R.drawable.fault_bg else R.drawable.card_bg)
        // Zeile 1: was gerade passiert. Zeile 2: Warmwasser. Zeile 3: aktive Extras.
        val detail = when {
            faults.isNotEmpty() -> "Fehler " + faults.joinToString(", ")
            status == null -> ""
            activity == Activity.DEFROST -> "Enteisung läuft"
            activity == Activity.HOT_WATER -> "WW wird geheizt"
            activity == Activity.HEATING -> "Heizung läuft"
            activity == Activity.COOLING -> "Kühlung läuft"
            activity == Activity.OFF -> "Anlage ist aus"
            else -> "Bereit, wartet"
        }
        val second = when {
            faults.isNotEmpty() -> "Tippen → App"
            activity == Activity.DEFROST -> "Heizen pausiert"
            activity == Activity.HOT_WATER -> tankNow?.let { t -> "WW ${t.temperatureNow ?: "–"} → ${t.heatSet ?: "–"} °C" } ?: ""
            else -> tankNow?.let { t -> t.heatSet?.let { "WW Soll $it °C" + if (t.on) "" else " (aus)" } } ?: ""
        }
        val extras = status?.let { st ->
            listOfNotNull(
                st.quietMode.takeIf { it > 0 }?.let { "Leise $it" },
                st.powerful.takeIf { it > 0 }?.let { "Powerful" },
                "Notbetr. WW".takeIf { st.forceHotWater },
                "Heizstab".takeIf { st.forceHeater },
                "Urlaub".takeIf { st.holidayTimer },
            ).joinToString(" · ")
        }.orEmpty()
        views.setTextViewText(R.id.status_detail, detail)
        if (layout == Layout.COMPACT) {
            views.setViewVisibility(R.id.status_extra, View.GONE)
        } else {
            views.setTextViewText(R.id.status_extra, listOf(second, extras).filter { it.isNotEmpty() }.joinToString("\n"))
            views.setViewVisibility(R.id.status_extra, if (second.isEmpty() && extras.isEmpty()) View.GONE else View.VISIBLE)
        }

        // --- Betriebsart-Knöpfe: der aktive (bzw. gerade gewählte) ist umrandet, die anderen blass.
        // Kühl-Knöpfe nur, wenn die Anlage kühlen kann.
        val pending = storage.dhwPendingUntil > System.currentTimeMillis()
        val sending = pending && storage.opSentSeq == storage.opSeq
        val selected = (if (pending) storage.pendingOperation?.let { runCatching { Operation.valueOf(it) }.getOrNull() } else null)
            ?: status?.operation
        val cooling = status?.coolingSupported == true
        for ((op, viewId) in OP_BUTTONS) {
            val visible = status != null && (cooling || !op.cooling)
            views.setViewVisibility(viewId, if (visible) View.VISIBLE else View.GONE)
            if (!visible) continue
            val active = op == selected
            views.setInt(viewId, "setBackgroundResource", if (active) R.drawable.pill_active else R.drawable.pill_off)
            views.setInt(viewId, "setImageAlpha", if (active) 255 else 105)
            views.setOnClickPendingIntent(viewId, selectOp(context, id, op))
        }
        views.setViewVisibility(R.id.mode_pending, if (sending) View.VISIBLE else View.GONE)

        // Warmwasser erzwingen: umrandet = aktiv, blass = aus
        if (status?.tank == null) {
            views.setViewVisibility(R.id.force_toggle, View.GONE)
        } else {
            val forcePending = storage.forcePendingUntil > System.currentTimeMillis()
            val active = if (forcePending) storage.forcePendingTarget else status.forceHotWater
            views.setViewVisibility(R.id.force_toggle, View.VISIBLE)
            views.setInt(R.id.force_toggle, "setBackgroundResource", if (active) R.drawable.pill_active else R.drawable.pill_off)
            views.setInt(R.id.force_toggle, "setImageAlpha", if (active) 255 else 105)
            views.setOnClickPendingIntent(R.id.force_toggle, broadcast(context, id, LwpWidgetProvider.ACTION_TOGGLE_FORCE))
        }

        // --- Tag / Woche / Monat
        for ((m, tabId) in TABS) {
            val on = m == mode
            views.setInt(tabId, "setBackgroundResource", if (on) R.drawable.tab_on else R.drawable.tab_off)
            views.setTextColor(tabId, context.getColor(if (on) R.color.text_primary else R.color.text_secondary))
            views.setOnClickPendingIntent(tabId, viewIntent(context, id, m))
        }

        // --- Platz aufteilen (dp). Werte am Gerät gemessen (Screenshots 10.12.); Textteile wachsen mit der
        // Schriftgröße des Systems. Lieber etwas zu wenig Höhe schätzen: Dann füllt das Diagramm die volle
        // Breite und unten bleibt höchstens etwas Luft. Bei zu viel Höhe würde es schmal und mittig.
        val f = max(1f, context.resources.configuration.fontScale)
        var showCost: Boolean
        val chartWidthDp: Int
        var chartHeightDp: Int
        when (layout) {
            Layout.PORTRAIT -> {
                val chrome = 54 + 60 + 28 + f * (58 + 96 + 27)
                val costDp = 85 * f
                showCost = heightDp - chrome - costDp >= 90
                chartWidthDp = widthDp - 24
                chartHeightDp = (heightDp - chrome - (if (showCost) costDp else 0f)).roundToInt()
            }
            Layout.SPLIT -> {
                val middle = heightDp - 113
                // wie die freigegebene Vorschau: links nur Werte + großes Statusfeld, Kosten stehen in der Fußzeile
                showCost = false
                chartWidthDp = ((widthDp - 24 - 8) * 0.54f).roundToInt()
                chartHeightDp = (middle - 27 * f - 4).roundToInt()
            }
            Layout.COMPACT -> {
                showCost = false
                chartWidthDp = ((widthDp - 20 - 6) * 0.54f).roundToInt()
                chartHeightDp = (heightDp - 96 - 24 * f - 3).roundToInt()
            }
        }
        views.setViewVisibility(R.id.cost_box, if (showCost) View.VISIBLE else View.GONE)

        // Legende: nur so viele Einträge, wie neben den Reitern Platz haben (nie abschneiden)
        val cmpMode = mode != ViewMode.DAY
        val tabsDp = when (layout) {
            Layout.PORTRAIT -> 170 * f
            Layout.SPLIT -> 150 * f
            Layout.COMPACT -> 130 * f
        }
        var room = (if (layout == Layout.PORTRAIT) widthDp - 24 else chartWidthDp) - tabsDp - 6
        val cmpLabel = when (mode) {
            ViewMode.WEEK -> "Vorwoche"
            ViewMode.MONTH -> Periods.monthShort(Periods.monthOf(offset, today).minusYears(1))
            ViewMode.DAY -> ""
        }
        fun take(need: Float): Boolean = (room >= need).also { if (it) room -= need }
        val order = if (cmpMode) listOf(R.id.legend_cmp to (cmpLabel.length * 6.5f + 22) * f, R.id.legend_heat to 62 * f, R.id.legend_ww to 40 * f)
        else listOf(R.id.legend_heat to 62 * f, R.id.legend_ww to 40 * f, R.id.legend_cool to 64 * f)
        val shown = order.filter { (_, need) -> take(need) }.map { it.first }.toSet()
        for (chip in listOf(R.id.legend_ww, R.id.legend_heat, R.id.legend_cool, R.id.legend_cmp)) {
            views.setViewVisibility(chip, if (chip in shown) View.VISIBLE else View.GONE)
        }
        views.setViewVisibility(R.id.legend, if (shown.isEmpty()) View.GONE else View.VISIBLE)

        // --- Diagramm in genau der verfügbaren Größe zeichnen, damit nichts gestaucht wird
        val density = context.resources.displayMetrics.density
        val cw = max(120, chartWidthDp)
        val (minRatio, maxRatio) = if (layout == Layout.PORTRAIT) 1.6f to 3.6f else 1.1f to 3.6f
        chartHeightDp = max(48, chartHeightDp).coerceIn((cw / maxRatio).roundToInt(), (cw / minRatio).roundToInt())
        // Bitmaps in RemoteViews sind in der Größe begrenzt – Auflösung notfalls reduzieren
        val scale = min(density, 1000f / cw)
        val pxW = (cw * scale).roundToInt()
        val pxH = (chartHeightDp * scale).roundToInt()

        val stand = SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(storage.lastRefresh))
        val footerStatus = when {
            refreshing || System.currentTimeMillis() - storage.refreshingSince < Refresher.MAX_WAIT_MS -> "Aktualisiere …"
            storage.lastError != null -> "⚠ ${storage.lastError}"
            storage.lastRefresh > 0 -> null
            else -> "Tippen zum Aktualisieren"
        }
        val tariff = storage.tariff
        views.setViewVisibility(R.id.next, if (offset > 0) View.VISIBLE else View.INVISIBLE)
        when (mode) {
            ViewMode.DAY -> {
                val date = today.minusDays(offset.toLong())
                val day = storage.consumption(date.toString())
                views.setImageViewUri(
                    R.id.chart,
                    ChartFiles.uri(context, day, pxW, pxH, scale, currentHour = if (offset == 0) LocalTime.now().hour else null),
                )
                if (showCost || storage.lastRefresh <= 0) {
                    views.setTextViewText(R.id.total_date, date.format(dateFormat))
                    views.setTextViewText(R.id.updated, footerStatus ?: "Stand $stand")
                } else {
                    // Ohne Kostenkarte: oben „10.12. · 08:44“, darunter die Monatskosten „Dez ≈ 45,53 €“
                    views.setTextViewText(R.id.total_date, date.format(shortDate) + " · " + stand)
                    val kwhMonth = Periods.monthSoFar(storage, today)
                    val monthCost = Periods.monthShort(java.time.YearMonth.from(today)).substringBefore(" ") + " ≈ " +
                        Periods.euro(Periods.cost(storage, kwhMonth, today.withDayOfMonth(1), today.dayOfMonth))
                    views.setTextViewText(R.id.updated, footerStatus ?: monthCost)
                }
                views.setTextViewText(R.id.total, day?.let { String.format(Locale.US, "%.2f", it.total) } ?: "–")
                val dayCost = day?.let { Periods.cost(storage, it.total, date, 1) }
                views.setTextViewText(
                    R.id.cost_line,
                    dayCost?.let { "≈ " + Periods.euro(it) + if (layout == Layout.PORTRAIT && !showCost) " · " + (if (offset == 0) "heute" else "Tag") else "" } ?: "",
                )
                views.setViewVisibility(R.id.compare_badge, View.GONE)
            }
            ViewMode.WEEK, ViewMode.MONTH -> {
                val pv = if (mode == ViewMode.WEEK) Periods.week(storage, offset, today) else Periods.month(storage, offset, today)
                views.setImageViewUri(R.id.chart, ChartFiles.barsUri(context, pv.bars, pxW, pxH, scale))
                views.setTextViewText(R.id.legend_cmp_text, pv.legendLabel)
                if (layout == Layout.PORTRAIT) {
                    views.setTextViewText(R.id.total_date, pv.title)
                    views.setTextViewText(R.id.updated, footerStatus ?: "${pv.subtitle} · Stand $stand")
                } else {
                    // schmal: „KW 50 · 08:44“ / „Dez 2026 · 08:44“, darunter der Zeitraum
                    val shortTitle = if (mode == ViewMode.WEEK) pv.title else Periods.monthShort(Periods.monthOf(offset, today))
                    views.setTextViewText(R.id.total_date, if (storage.lastRefresh > 0) "$shortTitle · $stand" else shortTitle)
                    views.setTextViewText(R.id.updated, footerStatus ?: pv.subtitle)
                }
                views.setTextViewText(R.id.total, String.format(Locale.US, "%.1f", pv.total))
                views.setTextViewText(R.id.cost_line, "≈ " + Periods.euro(Periods.cost(storage, pv.total, pv.firstDay, pv.days)))
                val pct = pv.changePct
                if (pct == null) {
                    views.setViewVisibility(R.id.compare_badge, View.GONE)
                } else {
                    val up = pct > 0
                    views.setViewVisibility(R.id.compare_badge, View.VISIBLE)
                    views.setTextViewText(R.id.compare_badge, (if (pct > 0) "+$pct" else "−${-pct}") + " % " + if (up) "↑" else "↓")
                    views.setTextColor(R.id.compare_badge, context.getColor(if (up) R.color.bad else R.color.good))
                    views.setInt(R.id.compare_badge, "setBackgroundResource", if (up) R.drawable.badge_bad else R.drawable.badge_good)
                }
            }
        }

        // --- Kostenkarte: heute und laufender Monat
        if (showCost) {
            val todayKwh = storage.consumption(today.toString())?.total
            val monthKwh = Periods.monthSoFar(storage, today)
            val ct = tariff.currentCt(Periods.yearKwhBefore(storage, today))
            views.setTextViewText(R.id.cost_title, "Kosten (Schätzung, " + String.format(Locale.GERMANY, "%.2f", ct) + " ct/kWh" + (if (tariff.includeBaseFee) " + Pauschale)" else ")"))
            views.setTextViewText(R.id.cost_today, todayKwh?.let { "≈ " + Periods.euro(Periods.cost(storage, it, today, 1)) } ?: "–")
            views.setTextViewText(R.id.cost_month_label, Periods.monthLong(java.time.YearMonth.from(today)).substringBefore(" ") + " bisher")
            views.setTextViewText(R.id.cost_month, "≈ " + Periods.euro(Periods.cost(storage, monthKwh, today.withDayOfMonth(1), today.dayOfMonth)))
            views.setTextViewText(R.id.cost_kwh, Periods.kwh(monthKwh))
            val m = Periods.month(storage, 0, today)
            views.setTextViewText(R.id.cost_cmp, m.changePct?.let { (if (it > 0) "+$it" else "−${-it}") + " % zu " + m.legendLabel } ?: "")
        }

        // --- Klicks
        views.setOnClickPendingIntent(R.id.refresh, broadcast(context, id, LwpWidgetProvider.ACTION_REFRESH))
        views.setOnClickPendingIntent(R.id.updated, broadcast(context, id, LwpWidgetProvider.ACTION_REFRESH))
        views.setOnClickPendingIntent(R.id.prev, broadcast(context, id, LwpWidgetProvider.ACTION_PREV))
        views.setOnClickPendingIntent(R.id.next, broadcast(context, id, LwpWidgetProvider.ACTION_NEXT))
        // Tippen aufs Widget öffnet die Comfort-Cloud-App (falls installiert), sonst unsere App
        val open = cachedPi("open") {
            val comfortCloud = context.packageManager
                .getLaunchIntentForPackage(ComfortCloudClient.COMFORT_CLOUD_PACKAGE)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(context, 0, comfortCloud ?: Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        views.setOnClickPendingIntent(R.id.root, open)
        views.setOnClickPendingIntent(R.id.status_box, open)
        // Kostenkarte öffnet unsere App (dort wird der Strompreis eingestellt)
        views.setOnClickPendingIntent(R.id.cost_box, cachedPi("own") {
            PendingIntent.getActivity(
                context, 1, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        })
        return views
    }

    /**
     * PendingIntents nur einmal anlegen: Jedes Anlegen ist ein Aufruf beim System, und pro Zeichnen
     * (jede Widget-Größe) brauchte es rund 15 davon. Das hat jedes Tippen spürbar gebremst.
     */
    private val piCache = java.util.concurrent.ConcurrentHashMap<String, PendingIntent>()

    private fun cachedPi(key: String, create: () -> PendingIntent): PendingIntent = piCache.getOrPut(key, create)

    private val TABS = listOf(ViewMode.DAY to R.id.tab_day, ViewMode.WEEK to R.id.tab_week, ViewMode.MONTH to R.id.tab_month)

    private fun viewIntent(context: Context, id: Int, mode: ViewMode): PendingIntent = cachedPi("v|$id|$mode") {
        val intent = Intent(context, LwpWidgetProvider::class.java)
            .setAction(LwpWidgetProvider.ACTION_VIEW)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(LwpWidgetProvider.EXTRA_VIEW, mode.name)
        PendingIntent.getBroadcast(
            context, id * 10 + 7 + (mode.ordinal + 1) * 1_000_000, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private val OP_BUTTONS = listOf(
        Operation.HEAT_AND_WATER to R.id.op_heat_water,
        Operation.HEAT to R.id.op_heat,
        Operation.COOL to R.id.op_cool,
        Operation.COOL_AND_WATER to R.id.op_cool_water,
        Operation.WATER to R.id.op_water,
    )

    private fun selectOp(context: Context, id: Int, op: Operation): PendingIntent = cachedPi("o|$id|$op") {
        val intent = Intent(context, LwpWidgetProvider::class.java)
            .setAction(LwpWidgetProvider.ACTION_SELECT_OP)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(LwpWidgetProvider.EXTRA_OP, op.name)
        PendingIntent.getBroadcast(
            context, id * 10 + 6 + op.ordinal * 100_000, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun broadcast(context: Context, id: Int, action: String): PendingIntent = cachedPi("b|$id|$action") {
        val intent = Intent(context, LwpWidgetProvider::class.java)
            .setAction(action)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val requestCode = id * 10 + when (action) {
            LwpWidgetProvider.ACTION_REFRESH -> 1
            LwpWidgetProvider.ACTION_PREV -> 2
            LwpWidgetProvider.ACTION_TOGGLE_FORCE -> 5
            LwpWidgetProvider.ACTION_TANK_MINUS -> 8
            LwpWidgetProvider.ACTION_TANK_PLUS -> 9
            else -> 3
        }
        PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Lädt die Daten im Hintergrund: alle 15 Minuten (Android-Minimum) und auf Knopfdruck. */
class RefreshJob : JobService() {
    // Ein Thread pro Job: dieselbe Service-Instanz kann mehrere Jobs gleichzeitig ausführen
    private val workers = java.util.concurrent.ConcurrentHashMap<Int, Thread>()

    override fun onStartJob(params: JobParameters): Boolean {
        val thread = Thread {
            if (Refresher.running.compareAndSet(false, true)) {
                try {
                    Refresher.run(this, afterCommand = params.jobId == AFTER_COMMAND_ID)
                } finally {
                    Refresher.running.set(false)
                }
            }
            LwpWidgetProvider.renderAll(this)
            workers.remove(params.jobId)
            if (!Thread.currentThread().isInterrupted) jobFinished(params, false)
        }
        workers[params.jobId] = thread
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        workers.remove(params.jobId)?.interrupt()
        return true
    }

    companion object {
        private const val PERIODIC_ID = 1001
        private const val ONE_SHOT_ID = 1002
        private const val AFTER_COMMAND_ID = 1004

        /** Status ein paar Sekunden nach einem Befehl neu laden – die Pumpe übernimmt ihn verzögert. */
        fun refreshAfterCommand(context: Context) {
            context.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(AFTER_COMMAND_ID, ComponentName(context, RefreshJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(4_000)
                    .setOverrideDeadline(15_000)
                    .build()
            )
        }

        fun schedulePeriodic(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(PERIODIC_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(PERIODIC_ID, ComponentName(context, RefreshJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        }

        fun cancelPeriodic(context: Context) {
            context.getSystemService(JobScheduler::class.java).cancel(PERIODIC_ID)
        }

        fun runNow(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            // Einen laufenden Abruf nicht durch Neuplanen abbrechen
            if (scheduler.getPendingJob(ONE_SHOT_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(ONE_SHOT_ID, ComponentName(context, RefreshJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setOverrideDeadline(0)
                    .build()
            )
        }
    }
}

/** Gemeinsamer Abruf für Knopf, Blättern und Hintergrund-Jobs – immer nur einer gleichzeitig. */
object Refresher {
    const val MAX_WAIT_MS = 50_000L
    val running = java.util.concurrent.atomic.AtomicBoolean(false)

    fun run(context: Context, afterCommand: Boolean = false) {
        val storage = Storage(context)
        val ids = LwpWidgetProvider.widgetIds(context)
        val offsets = ids.filter { storage.viewMode(it) == ViewMode.DAY }.map { storage.dayOffset(it) }.toSet() + 0 + 1
        // Monatsdaten: laufender Monat (Kosten) plus was Wochen-/Monatsansichten brauchen
        val months = ids.flatMap { Periods.neededMonths(storage.viewMode(it), storage.dayOffset(it)) }.toSet()
        val ok = Repository.get(context).refresh(offsets, months) != null
        // Ein Umschaltbefehl gilt als erledigt, sobald frische Daten da sind (oder nach 60 s)
        if (ok || afterCommand) {
            // nur abschließen, was schon gesendet wurde – eine laufende Auswahl bleibt stehen
            if (storage.opSentSeq == storage.opSeq) {
                storage.dhwPendingUntil = 0
                storage.pendingOperation = null
            }
            if (storage.forceSentSeq == storage.forceSeq) storage.forcePendingUntil = 0
            if (storage.tankSentSeq == storage.tankSeq) storage.tankPendingUntil = 0
        }
        // Benachrichtigungen und Urlaubsplan prüfen (auch ohne geöffnete App)
        if (ok) runCatching { Watcher.check(context) }
    }
}
