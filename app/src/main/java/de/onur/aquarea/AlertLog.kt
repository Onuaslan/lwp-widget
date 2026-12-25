package de.onur.aquarea

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Die letzten [MAX] Benachrichtigungen der App. Beim Öffnen der App verschwindet die Meldung aus der
 * Leiste (und damit die Zahl am App-Symbol); hier bleibt nachlesbar, was sie war.
 */
class AlertLog(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("alerts", Context.MODE_PRIVATE)

    data class Entry(val time: Long, val title: String, val text: String, val read: Boolean) {
        val clock: String get() = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date(time))
    }

    fun all(): List<Entry> = synchronized(LOCK) {
        runCatching {
            val arr = JSONArray(prefs.getString(KEY, "[]"))
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Entry(o.getLong("time"), o.getString("title"), o.getString("text"), o.getBoolean("read"))
            }
        }.getOrDefault(emptyList())
    }

    fun unread(): List<Entry> = all().filter { !it.read }

    fun add(title: String, text: String) = synchronized(LOCK) {
        save(listOf(Entry(System.currentTimeMillis(), title, text, read = false)) + all())
    }

    fun markRead(entries: List<Entry>) = synchronized(LOCK) {
        save(all().map { if (it in entries) it.copy(read = true) else it })
    }

    private fun save(list: List<Entry>) {
        val arr = JSONArray()
        list.take(MAX).forEach {
            arr.put(JSONObject().put("time", it.time).put("title", it.title).put("text", it.text).put("read", it.read))
        }
        prefs.edit().putString(KEY, arr.toString()).commit()
    }

    private companion object {
        const val MAX = 10
        const val KEY = "entries"
        /** Meldungen kommen aus App, Widget-Job und PV-Empfänger, daher eine Sperre für alle Instanzen. */
        val LOCK = Any()
    }
}
