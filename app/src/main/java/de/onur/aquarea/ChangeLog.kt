package de.onur.aquarea

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Protokoll aller Änderungen, die an die Wärmepumpe gesendet wurden: wann, was, von wo,
 * alter und neuer Wert und ob die Pumpe den neuen Wert danach wirklich meldet.
 * Liegt nur auf dem Gerät (die letzten [MAX] Einträge).
 */
class ChangeLog(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("changelog", Context.MODE_PRIVATE)

    enum class Result(val label: String, val symbol: String) {
        SENDING("wird gesendet", "…"),
        SENT("gesendet, wird geprüft", "↑"),
        CONFIRMED("bestätigt", "✓"),
        NOT_CONFIRMED("nicht bestätigt", "⚠"),
        ERROR("Fehler", "✗"),
    }

    data class Entry(
        val id: Long,
        val time: Long,
        /** Wo geändert wurde: Auto, Handy, Widget */
        val source: String,
        /** Was geändert wurde, z.B. „Betriebsart“ */
        val what: String,
        val before: String?,
        val target: String,
        val result: Result,
        /** Was die Pumpe nach dem Senden meldet, oder die Fehlermeldung */
        val detail: String? = null,
        /** Wann die Prüfung abgeschlossen war */
        val checkedAt: Long? = null,
    ) {
        val clock: String get() = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY).format(Date(time))
        val title: String get() = "$what → $target"
        val summary: String
            get() = buildString {
                append(result.symbol).append(' ').append(result.label)
                when (result) {
                    Result.NOT_CONFIRMED -> detail?.let { append(": Pumpe meldet ").append(it) }
                    Result.ERROR -> detail?.let { append(": ").append(it) }
                    else -> Unit
                }
                checkedAt?.let { append(" (").append(((it - time) / 1000).coerceAtLeast(1)).append(" s)") }
            }
        val origin: String get() = "$source · vorher ${before ?: "–"}"

        fun toJson() = JSONObject().apply {
            put("id", id); put("time", time); put("source", source); put("what", what)
            put("before", before ?: JSONObject.NULL); put("target", target); put("result", result.name)
            put("detail", detail ?: JSONObject.NULL); put("checkedAt", checkedAt ?: JSONObject.NULL)
        }

        companion object {
            fun fromJson(o: JSONObject) = Entry(
                id = o.getLong("id"),
                time = o.getLong("time"),
                source = o.optString("source"),
                what = o.optString("what"),
                before = o.optStringOrNull("before"),
                target = o.optString("target"),
                result = runCatching { Result.valueOf(o.getString("result")) }.getOrDefault(Result.ERROR),
                detail = o.optStringOrNull("detail"),
                checkedAt = if (o.isNull("checkedAt")) null else o.optLong("checkedAt"),
            )

            private fun JSONObject.optStringOrNull(k: String) = if (isNull(k)) null else optString(k)
        }
    }

    @Synchronized
    fun all(): List<Entry> = runCatching {
        val arr = JSONArray(prefs.getString(KEY, "[]"))
        (0 until arr.length()).map { Entry.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun latest(): Entry? = all().firstOrNull()

    /** Neuen Eintrag vorne anlegen oder einen bestehenden (gleiche id) ersetzen. */
    @Synchronized
    fun put(entry: Entry) {
        val list = all().filter { it.id != entry.id }.toMutableList()
        val index = all().indexOfFirst { it.id == entry.id }
        if (index >= 0) list.add(index.coerceAtMost(list.size), entry) else list.add(0, entry)
        val arr = JSONArray()
        list.take(MAX).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY, arr.toString()).commit()
    }

    @Synchronized
    fun clear() = prefs.edit().remove(KEY).commit()

    companion object {
        const val MAX = 50
        private const val KEY = "entries"
    }
}
