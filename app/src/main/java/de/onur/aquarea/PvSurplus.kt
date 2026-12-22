package de.onur.aquarea

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import de.onur.aquarea.api.PvSurplusRule
import de.onur.aquarea.api.PvSurplusRule.Decision
import de.onur.aquarea.api.operation
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * PV-Überschuss → Warmwasser.
 *
 * Die PV-App (isolar-widget) schickt nach jedem Abruf ihre Werte per Broadcast [ACTION_PV_UPDATE] an
 * diese App. Ausgewertet wird bei jedem neuen PV-Wert und nach jedem eigenen Abruf (alle 15 Minuten),
 * damit das Abschalten bei 55 °C auch klappt, wenn gerade keine PV-Werte kommen.
 */
object PvSurplus {
    const val ACTION_PV_UPDATE = "de.onur.aquarea.PV_UPDATE"

    /** Livetest der PV-App „Nur prüfen“: gleiche Werte und gleiche Regel, es wird nichts geschaltet oder gespeichert. */
    const val ACTION_PV_TEST = "de.onur.aquarea.PV_TEST"

    /** Antwort an die PV-App (nur bei geordnetem Broadcast): Ergebnis-Code und Felder. */
    const val RESULT_ANSWERED = 1
    const val EXTRA_OUTCOME = "outcome"
    const val EXTRA_REASON = "reason"

    /** Ergebnis einer Auswertung. [code]: start, stop, abandon, nothing oder error. */
    data class Outcome(val code: String, val reason: String)

    private const val ID_NOTE = 2004
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private const val NO_PUMP = "WP Control ist nicht angemeldet oder keine Wärmepumpe gewählt"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("pv_surplus", Context.MODE_PRIVATE)

    fun settings(context: Context): PvSurplusRule.Settings = prefs(context).getString("settings", null)
        ?.let { runCatching { json.decodeFromString<PvSurplusRule.Settings>(it) }.getOrNull() }
        ?: PvSurplusRule.Settings()

    fun saveSettings(context: Context, s: PvSurplusRule.Settings) {
        prefs(context).edit().putString("settings", json.encodeToString(s)).commit()
    }

    fun reading(context: Context): PvSurplusRule.PvReading? = prefs(context).getString("reading", null)
        ?.let { runCatching { json.decodeFromString<PvSurplusRule.PvReading>(it) }.getOrNull() }

    private fun saveReading(context: Context, r: PvSurplusRule.PvReading) =
        prefs(context).edit().putString("reading", json.encodeToString(r)).commit()

    fun run(context: Context): PvSurplusRule.Run? = prefs(context).getString("run", null)
        ?.let { runCatching { json.decodeFromString<PvSurplusRule.Run>(it) }.getOrNull() }

    private fun saveRun(context: Context, r: PvSurplusRule.Run?) =
        prefs(context).edit().putString("run", r?.let { json.encodeToString(it) }).commit()

    private fun lastStopAt(context: Context) = prefs(context).getLong("last_stop", 0)

    /** Letzte Aktion der Automatik als Text für die App („Ein um 12:05: 2300 W Überschuss …“). */
    fun lastNote(context: Context): String? = prefs(context).getString("note", null)

    private fun note(context: Context, text: String) {
        val time = java.time.LocalTime.now().withNano(0).toString().take(5)
        prefs(context).edit().putString("note", "$time · $text").apply()
    }

    /** PV-Werte aus dem Broadcast lesen (ohne zu speichern). */
    fun parse(intent: Intent): PvSurplusRule.PvReading? {
        fun d(key: String) = if (intent.hasExtra(key)) intent.getDoubleExtra(key, 0.0) else null
        val grid = d("gridPowerW") ?: return null
        return PvSurplusRule.PvReading(
            gridW = grid,
            batteryW = d("batteryPowerW"),
            batterySocPct = d("batterySocPct"),
            pvW = d("pvPowerW"),
            time = intent.getLongExtra("timeMs", System.currentTimeMillis()),
            test = intent.getBooleanExtra("test", false),
        )
    }

    /** Neue PV-Werte übernehmen. */
    fun store(context: Context, r: PvSurplusRule.PvReading) { saveReading(context, r) }

    /** Livetest „Nur prüfen“: sagt, was [evaluate] mit [reading] tun würde. Schaltet und speichert nichts. */
    fun check(context: Context, reading: PvSurplusRule.PvReading): Outcome = synchronized(lock) {
        val repo = Repository.get(context)
        val pump = repo.storage.selectedPump ?: return@synchronized Outcome("error", NO_PUMP)
        val status = runCatching { repo.client.status(pump) }.getOrNull() ?: repo.storage.status
        when (val d = PvSurplusRule.decide(settings(context), status, reading, run(context), lastStopAt(context), System.currentTimeMillis())) {
            is Decision.Nothing -> Outcome("nothing", d.reason)
            is Decision.Start -> Outcome("start", d.reason)
            is Decision.Stop -> Outcome("stop", d.reason)
            is Decision.Abandon -> Outcome("abandon", d.reason)
        }
    }

    /**
     * Regel auswerten und ggf. schalten. Blockiert (Netzwerk), nicht im Main-Thread aufrufen.
     * [freshStatus]: vorher den Status der Pumpe neu laden (beim Broadcast; nach dem eigenen Abruf ist er frisch).
     */
    fun evaluate(context: Context, freshStatus: Boolean = false): Outcome = synchronized(lock) {
        val settings = settings(context)
        val current = run(context)
        if (!settings.enabled && current == null) return@synchronized Outcome("nothing", "Automatik in WP Control ist aus")
        val repo = Repository.get(context)
        val storage = repo.storage
        val pump = storage.selectedPump ?: return@synchronized Outcome("error", NO_PUMP)
        if (freshStatus) {
            runCatching { repo.client.status(pump) }.getOrNull()?.let {
                storage.status = it
                storage.lastRefresh = System.currentTimeMillis()
            }
        }
        val status = storage.status
        val now = System.currentTimeMillis()
        val pv = reading(context)
        // Im Livetest sollen Notiz und Meldung klar als Test erkennbar sein
        val test = if (pv?.test == true) "Test: " else ""
        when (val d = PvSurplusRule.decide(settings, status, pv, current, lastStopAt(context), now)) {
            is Decision.Nothing -> Outcome("nothing", d.reason)
            is Decision.Start -> {
                val s = status ?: return@synchronized Outcome("error", "Kein Status von der Wärmepumpe")
                try {
                    if (d.applied != d.previous) repo.client.setOperation(pump, s, d.applied)
                    val tankSet = s.tank?.heatSet
                    val target = settings.targetTemp.coerceAtMost(s.tank?.heatMax ?: settings.targetTemp)
                    val changedTank = tankSet != null && tankSet != target
                    if (changedTank) repo.client.setTankTemperature(pump, target)
                    if (settings.forceHotWater && !s.forceHotWater) repo.client.setForceHotWater(pump, true)
                    saveRun(context, PvSurplusRule.Run(
                        startedAt = now, previous = d.previous, applied = d.applied,
                        previousTankSet = if (changedTank) tankSet else null,
                        forced = settings.forceHotWater && !s.forceHotWater,
                    ))
                    log(repo, d.previous.label, d.applied.label)
                    note(context, "${test}Warmwasser ein: ${d.reason}")
                    Watcher.notify(context, ID_NOTE, "${test}PV-Überschuss: Warmwasser an", "${d.reason}. Danach wieder ${d.previous.label}.")
                    RefreshJob.refreshAfterCommand(context)
                    Outcome("start", d.reason)
                } catch (e: Exception) {
                    val text = "Einschalten fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}"
                    note(context, test + text)
                    Outcome("error", text)
                }
            }
            is Decision.Stop -> {
                val r = current ?: return@synchronized Outcome("nothing", d.reason)
                try {
                    if (r.forced) repo.client.setForceHotWater(pump, false)
                    r.previousTankSet?.let { repo.client.setTankTemperature(pump, it) }
                    if (r.previous != r.applied) {
                        // aktuellen Stand holen, damit die Zonen-Sollwerte stimmen
                        val s = runCatching { repo.client.status(pump) }.getOrNull() ?: status
                        if (s != null && s.operation != r.previous) repo.client.setOperation(pump, s, r.previous)
                    }
                    saveRun(context, null)
                    prefs(context).edit().putLong("last_stop", now).apply()
                    log(repo, r.applied.label, r.previous.label)
                    note(context, "${test}Zurück auf ${r.previous.label}: ${d.reason}")
                    Watcher.notify(context, ID_NOTE, "${test}Warmwasser fertig: wieder ${r.previous.label}", d.reason)
                    RefreshJob.refreshAfterCommand(context)
                    Outcome("stop", d.reason)
                } catch (e: Exception) {
                    // Lauf bleibt gespeichert: beim nächsten Abruf erneut versuchen
                    val text = "Zurückstellen fehlgeschlagen, neuer Versuch beim nächsten Abruf: ${e.message ?: e.javaClass.simpleName}"
                    note(context, test + text)
                    Outcome("error", text)
                }
            }
            is Decision.Abandon -> {
                val r = current ?: return@synchronized Outcome("nothing", d.reason)
                // Nur „Warmwasser erzwingen“ und das Speicher-Soll zurücknehmen, die Betriebsart bleibt wie von Hand gewählt
                runCatching { if (r.forced) repo.client.setForceHotWater(pump, false) }
                runCatching { r.previousTankSet?.let { repo.client.setTankTemperature(pump, it) } }
                saveRun(context, null)
                prefs(context).edit().putLong("last_stop", now).apply()
                note(context, "${test}Beendet: ${d.reason}")
                Outcome("abandon", d.reason)
            }
        }
    }

    private fun log(repo: Repository, before: String, after: String) {
        val now = System.currentTimeMillis()
        repo.changeLog.put(ChangeLog.Entry(now, now, "PV-Überschuss", "Betriebsart", before, after, ChangeLog.Result.SENT))
    }
}

/** Empfängt die PV-Werte der PV-App, wertet die Regel im Hintergrund aus und antwortet dem Livetest. */
class PvUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dryRun = intent.action == PvSurplus.ACTION_PV_TEST
        if (!dryRun && intent.action != PvSurplus.ACTION_PV_UPDATE) return
        val reading = PvSurplus.parse(intent) ?: return
        if (!dryRun) PvSurplus.store(context, reading)
        val answer = isOrderedBroadcast
        val result = goAsync()
        Thread {
            try {
                val outcome = try {
                    if (dryRun) PvSurplus.check(context, reading) else PvSurplus.evaluate(context, freshStatus = true)
                } catch (e: Exception) {
                    PvSurplus.Outcome("error", e.message ?: e.javaClass.simpleName)
                }
                if (answer) result.setResult(PvSurplus.RESULT_ANSWERED, null, Bundle().apply {
                    putString(PvSurplus.EXTRA_OUTCOME, outcome.code)
                    putString(PvSurplus.EXTRA_REASON, outcome.reason)
                })
                if (!dryRun) LwpWidgetProvider.renderAll(context)
            } catch (_: Exception) {
            } finally {
                result.finish()
            }
        }.start()
    }
}
