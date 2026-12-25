package de.onur.aquarea

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.onur.aquarea.api.HotWaterRule
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Signal der PV-App → Warmwasser.
 *
 * Die PV-App prüft Überschuss und Akkustand selbst und schickt dann den Broadcast [ACTION_START] (ohne
 * Extras). Diese App schaltet darauf nur „Warmwasser erzwingen“ ein. Betriebsart und Speicher-Soll werden
 * nicht verändert: Die Wärmepumpe heizt bis zu ihrem Warmwasser-Soll und geht dann selbst in den
 * vorherigen Betrieb zurück. Ausgeschaltet oder zurückgestellt wird hier deshalb nichts.
 */
object HotWaterSignal {
    const val ACTION_START = "de.onur.aquarea.HOT_WATER_START"
    private const val ID_NOTE = 2004

    /** Klappt das Einschalten nicht (kein Netz), wird es so lange beim nächsten Abruf erneut versucht. */
    private const val RETRY_MS = 20 * 60_000L

    @Serializable
    private data class Settings(val enabled: Boolean = false)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    // Gleicher Speicher wie in der Vorversion, damit „Automatik einschalten“ nach dem Update erhalten bleibt
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("pv_surplus", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getString("settings", null)
        ?.let { runCatching { json.decodeFromString<Settings>(it).enabled }.getOrNull() } ?: false

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putString("settings", json.encodeToString(Settings(on))).commit()
    }

    /** Letzte Aktion als Text für die App („12:05 · Warmwasser eingeschaltet“). */
    fun lastNote(context: Context): String? = prefs(context).getString("note", null)

    private fun note(context: Context, text: String) {
        val time = java.time.LocalTime.now().withNano(0).toString().take(5)
        prefs(context).edit().putString("note", "$time · $text").apply()
    }

    fun received(context: Context) {
        prefs(context).edit().putLong("signal_at", System.currentTimeMillis()).commit()
    }

    /** Offenes Signal ausführen. Blockiert (Netzwerk), nicht im Main-Thread aufrufen. */
    fun process(context: Context) {
        synchronized(lock) {
            val at = prefs(context).getLong("signal_at", 0)
            if (at == 0L) return
            if (!enabled(context) || System.currentTimeMillis() - at > RETRY_MS) return done(context)
            val repo = Repository.get(context)
            val pump = repo.storage.selectedPump ?: return done(context)
            val status = runCatching { repo.client.status(pump) }.getOrNull()?.also {
                repo.storage.status = it
                repo.storage.lastRefresh = System.currentTimeMillis()
            }
            HotWaterRule.skipReason(status)?.let {
                note(context, "Signal erhalten, nichts geschaltet: $it")
                return done(context)
            }
            try {
                repo.client.setForceHotWater(pump, true)
            } catch (e: Exception) {
                note(context, "Einschalten fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            done(context)
            val now = System.currentTimeMillis()
            repo.changeLog.put(ChangeLog.Entry(now, now, "PV-Überschuss", "Warmwasser erzwingen", "aus", "ein", ChangeLog.Result.SENT))
            note(context, "Warmwasser eingeschaltet")
            Watcher.notify(context, ID_NOTE, "PV-Überschuss: Warmwasser an", "Die Wärmepumpe beendet es selbst, sobald der Speicher warm ist.")
            RefreshJob.refreshAfterCommand(context)
        }
    }

    private fun done(context: Context) {
        prefs(context).edit().remove("signal_at").commit()
    }
}

/** Empfängt das Signal der PV-App und schaltet Warmwasser im Hintergrund ein. */
class HotWaterSignalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HotWaterSignal.ACTION_START || !HotWaterSignal.enabled(context)) return
        HotWaterSignal.received(context)
        val result = goAsync()
        Thread {
            try {
                HotWaterSignal.process(context)
                LwpWidgetProvider.renderAll(context)
            } catch (_: Exception) {
            } finally {
                result.finish()
            }
        }.start()
    }
}
