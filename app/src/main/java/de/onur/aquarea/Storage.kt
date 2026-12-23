package de.onur.aquarea

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import de.onur.aquarea.api.DailyStat
import de.onur.aquarea.api.DayConsumption
import de.onur.aquarea.api.PeriodConsumption
import de.onur.aquarea.api.Tariff
import de.onur.aquarea.api.HeatPump
import de.onur.aquarea.api.HeatPumpStatus
import de.onur.aquarea.api.Session
import de.onur.aquarea.api.SessionStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Speichert Zugangsdaten und Tokens verschlüsselt (AES-GCM, Schlüssel im Android-Keystore)
 * und die zuletzt geladenen Werte für das Widget.
 */
class Storage(context: Context) : SessionStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("aquarea", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // --- Zugangsdaten & Session (verschlüsselt)

    var email: String?
        get() = prefs.getString(KEY_EMAIL, null)
        set(v) = prefs.edit().putString(KEY_EMAIL, v).apply()

    var password: String?
        get() = getSecret(KEY_PASSWORD)
        set(v) = putSecret(KEY_PASSWORD, v)

    override fun load(): Session? =
        getSecret(KEY_SESSION)?.let { runCatching { json.decodeFromString<Session>(it) }.getOrNull() }

    override fun save(session: Session?) =
        putSecret(KEY_SESSION, session?.let { json.encodeToString(it) })

    val isLoggedIn get() = email != null && password != null

    // --- Gerät & Cache

    var selectedPump: HeatPump?
        get() = cached(KEY_PUMP) { json.decodeFromString<HeatPump>(it) }
        set(v) = prefs.edit().putString(KEY_PUMP, v?.let { json.encodeToString(it) }).apply()

    var status: HeatPumpStatus?
        get() = cached(KEY_STATUS) { json.decodeFromString<HeatPumpStatus>(it) }
        set(v) = prefs.edit().putString(KEY_STATUS, v?.let { json.encodeToString(it) }).apply()

    fun consumption(date: String): DayConsumption? =
        cached(KEY_CONSUMPTION + date) { json.decodeFromString<DayConsumption>(it) }

    fun saveConsumption(day: DayConsumption) {
        val editor = prefs.edit().putString(KEY_CONSUMPTION + day.date, json.encodeToString(day))
        // nur die letzten 14 Tage behalten
        prefs.all.keys.filter { it.startsWith(KEY_CONSUMPTION) }.sorted().dropLast(14).forEach { editor.remove(it) }
        editor.apply()
    }

    /** Tageswerte eines Monats („2026-12“) oder Monatswerte eines Jahres („2026“). */
    fun period(key: String): PeriodConsumption? =
        cached(KEY_PERIOD + key) { json.decodeFromString<PeriodConsumption>(it) }

    fun savePeriod(p: PeriodConsumption) {
        val editor = prefs.edit().putString(KEY_PERIOD + p.key, json.encodeToString(p))
        // reicht für 2 Jahre Monatsansicht samt Vorjahresvergleich
        prefs.all.keys.filter { it.startsWith(KEY_PERIOD) && it.length > KEY_PERIOD.length + 4 }.sorted().dropLast(40).forEach { editor.remove(it) }
        editor.apply()
    }

    // --- Strompreis

    var tariff: Tariff
        get() = cached("tariff") { json.decodeFromString<Tariff>(it) } ?: Tariff()
        set(v) = prefs.edit().putString("tariff", json.encodeToString(v)).apply()

    // --- Auswertung Außentemperatur gegen Verbrauch: ein Eintrag pro abgeschlossenem Tag

    fun dailyStats(): List<DailyStat> =
        cached("daily_stats") { json.decodeFromString<List<DailyStat>>(it) }.orEmpty()

    fun putDailyStats(stats: Collection<DailyStat>) {
        if (stats.isEmpty()) return
        val map = dailyStats().associateBy { it.date }.toMutableMap()
        for (s in stats) {
            val old = map[s.date]
            // eine bekannte Außentemperatur nicht durch „unbekannt“ überschreiben
            map[s.date] = if (s.outdoorTemp == null && old?.outdoorTemp != null) s.copy(outdoorTemp = old.outdoorTemp) else s
        }
        val list = map.values.sortedBy { it.date }.takeLast(800)
        prefs.edit().putString("daily_stats", json.encodeToString(list)).apply()
    }

    // --- Heizkurve am kältesten Punkt: Vorlauf [curveFlow] bei Außentemperatur [curveOutdoor].
    // Die Cloud liefert die Kurve nicht, daher in der App einstellbar.

    var curveOutdoor: Int
        get() = prefs.getInt("curve_outdoor", -14)
        set(v) = prefs.edit().putInt("curve_outdoor", v).apply()
    var curveFlow: Int
        get() = prefs.getInt("curve_flow", 39)
        set(v) = prefs.edit().putInt("curve_flow", v).apply()

    // --- Benachrichtigungen

    var notifyFaults: Boolean
        get() = prefs.getBoolean("notify_faults", true)
        set(v) = prefs.edit().putBoolean("notify_faults", v).apply()
    var notifyLimit: Boolean
        get() = prefs.getBoolean("notify_limit", true)
        set(v) = prefs.edit().putBoolean("notify_limit", v).apply()
    var limitKwh: Float
        get() = prefs.getFloat("limit_kwh", 35f)
        set(v) = prefs.edit().putFloat("limit_kwh", v).apply()
    /** Zuletzt gemeldete Störung (damit sie nur einmal kommt). */
    var notifiedFault: String?
        get() = prefs.getString("notified_fault", null)
        set(v) = prefs.edit().putString("notified_fault", v).apply()
    /** Tag (ISO), für den der Grenzwert schon gemeldet wurde. */
    var notifiedLimitDate: String?
        get() = prefs.getString("notified_limit", null)
        set(v) = prefs.edit().putString("notified_limit", v).apply()

    // --- Urlaubsplan: ab [holidayFrom] (00:00) Urlaubsmodus an, am Rückkehrtag [holidayBack] (00:00) wieder aus

    var holidayFrom: String?
        get() = prefs.getString("holiday_from", null)
        set(v) = prefs.edit().putString("holiday_from", v).apply()
    var holidayBack: String?
        get() = prefs.getString("holiday_back", null)
        set(v) = prefs.edit().putString("holiday_back", v).apply()
    /** true, sobald die App den Urlaubsmodus für den Plan eingeschaltet hat. */
    var holidayStarted: Boolean
        get() = prefs.getBoolean("holiday_started", false)
        set(v) = prefs.edit().putBoolean("holiday_started", v).apply()
    var holidayNote: String?
        get() = prefs.getString("holiday_note", null)
        set(v) = prefs.edit().putString("holiday_note", v).apply()

    // --- Warmwasser-Soll am Widget (entprellt wie die Betriebsart)

    var tankPendingUntil: Long
        get() = prefs.getLong("tank_pending", 0)
        set(v) = prefs.edit().putLong("tank_pending", v).apply()
    var tankPendingTarget: Int
        get() = prefs.getInt("tank_target", 0)
        set(v) = prefs.edit().putInt("tank_target", v).commit().let { }
    var tankSeq: Long
        get() = prefs.getLong("tank_seq", 0)
        set(v) = prefs.edit().putLong("tank_seq", v).commit().let { }
    var tankSentSeq: Long
        get() = prefs.getLong("tank_sent_seq", -1)
        set(v) = prefs.edit().putLong("tank_sent_seq", v).commit().let { }

    var lastError: String?
        get() = prefs.getString(KEY_ERROR, null)
        set(v) = prefs.edit().putString(KEY_ERROR, v).apply()

    var lastRefresh: Long
        get() = prefs.getLong(KEY_REFRESHED, 0)
        set(v) = prefs.edit().putLong(KEY_REFRESHED, v).apply()

    /** Bis wann ein Warmwasser-Befehl als „läuft“ gilt (Unix-ms). */
    var dhwPendingUntil: Long
        get() = prefs.getLong("dhw_pending", 0)
        set(v) = prefs.edit().putLong("dhw_pending", v).apply()

    /** Bis wann „Warmwasser erzwingen“ als „läuft“ gilt, und auf welchen Zustand (Unix-ms / an?). */
    var forcePendingUntil: Long
        get() = prefs.getLong("force_pending", 0)
        set(v) = prefs.edit().putLong("force_pending", v).apply()
    var forcePendingTarget: Boolean
        get() = prefs.getBoolean("force_target", false)
        set(v) = prefs.edit().putBoolean("force_target", v).apply()

    /** Zähler fürs Entprellen: jedes Tippen erhöht seq, gesendet wird nur die letzte. */
    var opSeq: Long
        get() = prefs.getLong("op_seq", 0)
        set(v) = prefs.edit().putLong("op_seq", v).commit().let { }
    var opSentSeq: Long
        get() = prefs.getLong("op_sent_seq", -1)
        set(v) = prefs.edit().putLong("op_sent_seq", v).commit().let { }
    var forceSeq: Long
        get() = prefs.getLong("force_seq", 0)
        set(v) = prefs.edit().putLong("force_seq", v).commit().let { }
    var forceSentSeq: Long
        get() = prefs.getLong("force_sent_seq", -1)
        set(v) = prefs.edit().putLong("force_sent_seq", v).commit().let { }

    /** Seit wann ein Abruf läuft (Unix-ms, 0 = keiner). */
    var refreshingSince: Long
        get() = prefs.getLong("refreshing_since", 0)
        set(v) = prefs.edit().putLong("refreshing_since", v).apply()

    /** Die Betriebsart, auf die gerade umgeschaltet wird. */
    var pendingOperation: String?
        get() = prefs.getString("pending_op", null)
        set(v) = prefs.edit().putString("pending_op", v).apply()

    /** Ansicht des Widgets: Tag, Woche oder Monat. */
    fun viewMode(widgetId: Int): ViewMode =
        runCatching { ViewMode.valueOf(prefs.getString("view_$widgetId", null) ?: "DAY") }.getOrDefault(ViewMode.DAY)
    fun setViewMode(widgetId: Int, mode: ViewMode) = prefs.edit().putString("view_$widgetId", mode.name).putInt("offset_$widgetId", 0).apply()

    /** Wie viele Tage (Wochen, Monate – je nach Ansicht) das Widget zurückblättert (0 = aktuell). */
    fun dayOffset(widgetId: Int) = prefs.getInt("offset_$widgetId", 0)
    fun setDayOffset(widgetId: Int, offset: Int) = prefs.edit().putInt("offset_$widgetId", offset).apply()

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    /**
     * Gespeichertes JSON nur einmal entschlüsseln: Das Widget liest beim Zeichnen dieselben Werte
     * hundertfach (jeder Tag der Woche/des Monats, jede Widget-Größe). Ändert sich der gespeicherte Text,
     * wird neu gelesen.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> cached(key: String, decode: (String) -> T): T? {
        val raw = prefs.getString(key, null) ?: return null
        DECODED[key]?.let { (text, value) -> if (text === raw || text == raw) return value as T? }
        val value = runCatching { decode(raw) }.getOrNull()
        DECODED[key] = raw to value
        return value
    }

    // --- Verschlüsselung

    private fun putSecret(key: String, value: String?) {
        if (value == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val stored = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
        prefs.edit().putString(key, stored).apply()
    }

    private fun getSecret(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return runCatching {
            val (iv, enc) = stored.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(enc), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        val DECODED = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Any?>>()
        const val KEY_ALIAS = "aquarea_widget_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_EMAIL = "email"
        const val KEY_PASSWORD = "password"
        const val KEY_SESSION = "session"
        const val KEY_PUMP = "pump"
        const val KEY_STATUS = "status"
        const val KEY_CONSUMPTION = "consumption_"
        const val KEY_PERIOD = "period_"
        const val KEY_ERROR = "error"
        const val KEY_REFRESHED = "refreshed"
    }
}
