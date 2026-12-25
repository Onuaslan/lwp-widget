package de.onur.aquarea

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.onur.aquarea.api.HeatPump
import de.onur.aquarea.api.HeatPumpStatus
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
 * damit das Zurückstellen am Ziel auch klappt, wenn gerade keine PV-Werte kommen.
 */
object PvSurplus {
    const val ACTION_PV_UPDATE = "de.onur.aquarea.PV_UPDATE"
    private const val ID_NOTE = 2004
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    /** Eigene Sperre: [store] läuft im Main-Thread und darf nicht auf das Netzwerk in [evaluate] warten. */
    private val readingLock = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("pv_surplus", Context.MODE_PRIVATE)

    fun settings(context: Context): PvSurplusRule.Settings = prefs(context).getString("settings", null)
        ?.let { runCatching { json.decodeFromString<PvSurplusRule.Settings>(it) }.getOrNull() }
        ?: PvSurplusRule.Settings()

    fun saveSettings(context: Context, s: PvSurplusRule.Settings) = synchronized(readingLock) {
        val old = settings(context)
        prefs(context).edit().putString("settings", json.encodeToString(s)).commit()
        // Andere Schwelle: die 15 Minuten zählen ab dem letzten Messwert neu
        if (old.startSurplusW != s.startSurplusW || old.minSocPct != s.minSocPct) {
            saveSince(context, reading(context)?.let { PvSurplusRule.surplusSince(s, null, null, it) })
        }
    }

    /** Seit wann Überschuss und Batteriestand durchgehend passen (null = gerade nicht). */
    fun surplusSince(context: Context): Long? = prefs(context).getLong("surplus_since", 0).takeIf { it > 0 }

    private fun saveSince(context: Context, since: Long?) =
        prefs(context).edit().putLong("surplus_since", since ?: 0).commit()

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

    /** Neue PV-Werte aus dem Broadcast übernehmen. */
    fun store(context: Context, intent: Intent): PvSurplusRule.PvReading? {
        fun d(key: String) = if (intent.hasExtra(key)) intent.getDoubleExtra(key, 0.0) else null
        val grid = d("gridPowerW") ?: return null
        val received = PvSurplusRule.PvReading(
            gridW = grid,
            batteryW = d("batteryPowerW"),
            batterySocPct = d("batterySocPct"),
            pvW = d("pvPowerW"),
            time = intent.getLongExtra("timeMs", System.currentTimeMillis()),
        )
        return synchronized(readingLock) {
            val last = reading(context)
            val r = PvSurplusRule.fillBatteryLevel(last, received)
            saveSince(context, PvSurplusRule.surplusSince(settings(context), last, surplusSince(context), r))
            saveReading(context, r)
            r
        }
    }

    /**
     * Regel auswerten und ggf. schalten. Blockiert (Netzwerk), nicht im Main-Thread aufrufen.
     * [freshStatus]: vorher den Status der Pumpe neu laden (beim Broadcast; nach dem eigenen Abruf ist er frisch).
     */
    fun evaluate(context: Context, freshStatus: Boolean = false) = synchronized(lock) {
        val settings = settings(context)
        val stored = run(context)
        if (!settings.enabled && stored == null) return@synchronized
        val repo = Repository.get(context)
        val storage = repo.storage
        val pump = storage.selectedPump ?: return@synchronized
        if (freshStatus) {
            runCatching { repo.client.status(pump) }.getOrNull()?.let {
                storage.status = it
                storage.lastRefresh = System.currentTimeMillis()
            }
        }
        val status = storage.status
        val now = System.currentTimeMillis()
        val current = if (stored != null && status != null) PvSurplusRule.observe(stored, status) else stored
        if (current != stored) saveRun(context, current)
        val decision = PvSurplusRule.decide(
            settings, status, reading(context), current, surplusSince(context), lastStopAt(context), now,
        )
        when (decision) {
            Decision.Nothing -> Unit
            is Decision.Start -> start(context, repo, pump, status ?: return@synchronized, settings, decision, now)
            is Decision.Stop -> stop(context, repo, pump, status, current ?: return@synchronized, decision.reason, now)
            is Decision.Abandon -> {
                val r = current ?: return@synchronized
                // Nur „Warmwasser erzwingen“ und das Speicher-Soll zurücknehmen, die Betriebsart bleibt wie von Hand gewählt
                runCatching { if (r.forced) repo.client.setForceHotWater(pump, false) }
                runCatching { r.previousTankSet?.let { repo.client.setTankTemperature(pump, it) } }
                saveRun(context, null)
                prefs(context).edit().putLong("last_stop", now).apply()
                note(context, "Beendet: ${decision.reason}")
            }
            Decision.Restore -> {
                val r = current ?: return@synchronized
                val s = status ?: return@synchronized
                // Versuch vorher zählen, damit ein Fehler nicht endlos wiederholt wird
                saveRun(context, r.copy(restoreTries = r.restoreTries + 1, finishedAt = now))
                try {
                    repo.client.setOperation(pump, s, r.previous)
                    log(repo, s.operation.label, r.previous.label)
                    note(context, "Betriebsart nachgestellt: ${r.previous.label}")
                    RefreshJob.refreshAfterCommand(context)
                } catch (e: Exception) {
                    note(context, "Zurückstellen auf ${r.previous.label} fehlgeschlagen: ${message(e)}")
                }
            }
            Decision.Done -> {
                val r = current ?: return@synchronized
                val op = status?.operation
                saveRun(context, null)
                if (op != null && op != r.previous && r.restoreTries >= PvSurplusRule.MAX_RESTORE_TRIES) {
                    note(context, "Bitte prüfen: Pumpe steht auf ${op.label} statt ${r.previous.label}")
                    Watcher.notify(context, ID_NOTE, "Betriebsart bitte prüfen", "Die Wärmepumpe steht auf ${op.label}, vorher war ${r.previous.label}.")
                }
                Unit
            }
        }
    }

    private fun start(
        context: Context, repo: Repository, pump: HeatPump, s: HeatPumpStatus,
        settings: PvSurplusRule.Settings, d: Decision.Start, now: Long,
    ) {
        val tankSet = s.tank?.heatSet
        val force = settings.forceHotWater && !s.forceHotWater
        // Zuerst merken, dann schalten: so geht die alte Betriebsart auch bei einem Abbruch nicht verloren
        val planned = PvSurplusRule.Run(
            startedAt = now, previous = d.previous, applied = d.applied,
            previousTankSet = tankSet?.takeIf { it != d.target }, forced = force, target = d.target,
        )
        saveRun(context, planned)
        try {
            if (d.applied != d.previous) repo.client.setOperation(pump, s, d.applied)
        } catch (e: Exception) {
            saveRun(context, null)
            note(context, "Einschalten fehlgeschlagen: ${message(e)}")
            return
        }
        // Ab hier läuft Warmwasser. Ein Fehler bei den nächsten Befehlen bricht den Vorgang nicht ab.
        var problem = ""
        if (planned.previousTankSet != null) {
            try {
                repo.client.setTankTemperature(pump, d.target)
            } catch (e: Exception) {
                // Die Pumpe heizt dann nur bis zum alten Soll, also ist das unser Ziel
                saveRun(context, planned.copy(target = tankSet, previousTankSet = null))
                problem = " (Speicher-Soll nicht geändert: ${message(e)})"
            }
        }
        if (force) {
            try {
                repo.client.setForceHotWater(pump, true)
            } catch (e: Exception) {
                problem += " (Sofortstart nicht möglich: ${message(e)})"
            }
        }
        log(repo, d.previous.label, d.applied.label)
        note(context, "Warmwasser ein: ${d.reason}$problem")
        Watcher.notify(context, ID_NOTE, "PV-Überschuss: Warmwasser an", "${d.reason}. Danach wieder ${d.previous.label}.")
        RefreshJob.refreshAfterCommand(context)
    }

    private fun stop(
        context: Context, repo: Repository, pump: HeatPump, status: HeatPumpStatus?,
        r: PvSurplusRule.Run, reason: String, now: Long,
    ) {
        try {
            // Hat die Pumpe „erzwingen“ schon selbst beendet, ist kein Befehl nötig
            if (r.forced && !(r.forceSeen && status?.forceHotWater == false)) repo.client.setForceHotWater(pump, false)
            r.previousTankSet?.let { repo.client.setTankTemperature(pump, it) }
            if (r.previous != r.applied) {
                // aktuellen Stand holen, damit die Zonen-Sollwerte stimmen
                val s = runCatching { repo.client.status(pump) }.getOrNull() ?: status
                if (s != null && s.operation != r.previous) repo.client.setOperation(pump, s, r.previous)
            }
            // Lauf bleibt gespeichert, bis die Pumpe die alte Betriebsart bestätigt
            saveRun(context, r.copy(finishedAt = System.currentTimeMillis()))
            prefs(context).edit().putLong("last_stop", now).apply()
            log(repo, r.applied.label, r.previous.label)
            note(context, "Zurück auf ${r.previous.label}: $reason")
            Watcher.notify(context, ID_NOTE, "Warmwasser fertig: wieder ${r.previous.label}", reason)
            RefreshJob.refreshAfterCommand(context)
        } catch (e: Exception) {
            // Lauf bleibt gespeichert: beim nächsten Abruf erneut versuchen
            note(context, "Zurückstellen fehlgeschlagen, neuer Versuch beim nächsten Abruf: ${message(e)}")
        }
    }

    private fun message(e: Exception) = e.message ?: e.javaClass.simpleName

    private fun log(repo: Repository, before: String, after: String) {
        val now = System.currentTimeMillis()
        repo.changeLog.put(ChangeLog.Entry(now, now, "PV-Überschuss", "Betriebsart", before, after, ChangeLog.Result.SENT))
    }
}

/** Empfängt die PV-Werte der PV-App und wertet die Regel im Hintergrund aus. */
class PvUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PvSurplus.ACTION_PV_UPDATE) return
        PvSurplus.store(context, intent) ?: return
        val result = goAsync()
        Thread {
            try {
                PvSurplus.evaluate(context, freshStatus = true)
                LwpWidgetProvider.renderAll(context)
            } catch (_: Exception) {
            } finally {
                result.finish()
            }
        }.start()
    }
}
