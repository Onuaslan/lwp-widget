package de.onur.aquarea.api

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.ZoneId

/** Tokens der Panasonic-ID (Auth0) plus die ACC-Client-ID der Comfort Cloud. */
@Serializable
data class Session(
    val accessToken: String,
    val refreshToken: String,
    /** Unix-Zeit in Sekunden, ab der der Access-Token abgelaufen ist. */
    val expiresAt: Long,
    val scope: String,
    val clientId: String? = null,
)

/** Speichert die Session dauerhaft (in der App: verschlüsselte SharedPreferences). */
interface SessionStore {
    fun load(): Session?
    fun save(session: Session?)
}

class InMemorySessionStore(private var session: Session? = null) : SessionStore {
    override fun load() = session
    override fun save(session: Session?) { this.session = session }
}

@Serializable
data class HeatPump(val guid: String, val name: String)

/** Betriebsmodus, wie ihn die Wärmepumpe meldet (`operationMode`). */
@Serializable
enum class Mode(val apiValue: Int, val label: String) {
    OFF(0, "Aus"),
    HEAT(1, "Heizen"),
    COOL(2, "Kühlen"),
    AUTO_HEAT(3, "Auto (Heizen)"),
    AUTO_COOL(4, "Auto (Kühlen)");

    val isCooling get() = this == COOL || this == AUTO_COOL

    companion object {
        fun fromApi(v: Int?): Mode = entries.firstOrNull { it.apiValue == v } ?: OFF
    }
}

/** Werte, mit denen der Modus geändert wird – sie unterscheiden sich von [Mode]. */
enum class ModeCommand(val apiValue: Int, val label: String) {
    HEAT(2, "Heizen"),
    COOL(3, "Kühlen"),
    AUTO(8, "Auto"),
}

/** Was die Wärmepumpe gerade macht (`direction`). */
@Serializable
enum class Direction(val apiValue: Int, val label: String) {
    IDLE(0, "Bereit"),
    PUMP(1, "Heizt/Kühlt Räume"),
    WATER(2, "Bereitet Warmwasser");

    companion object {
        fun fromApi(v: Int?): Direction = entries.firstOrNull { it.apiValue == v } ?: IDLE
    }
}

@Serializable
data class Zone(
    val id: Int,
    val name: String,
    val on: Boolean,
    val temperatureNow: Int? = null,
    val heatSet: Int? = null,
    val heatMin: Int? = null,
    val heatMax: Int? = null,
    val coolSet: Int? = null,
    val coolMin: Int? = null,
    val coolMax: Int? = null,
) {
    /**
     * Bei heizkurvengeführten Zonen ist der Sollwert eine Verschiebung (z.B. -5 … +5)
     * statt einer echten Temperatur. Daran erkennt man das.
     */
    val isOffset: Boolean get() = (heatMin ?: 0) < 0 || ((heatMax ?: 99) in 1..10)
}

@Serializable
data class Tank(
    val on: Boolean,
    val temperatureNow: Int? = null,
    val heatSet: Int? = null,
    val heatMin: Int? = null,
    val heatMax: Int? = null,
)

@Serializable
data class HeatPumpStatus(
    val guid: String,
    val name: String,
    val on: Boolean,
    val mode: Mode,
    val direction: Direction,
    val defrosting: Boolean,
    val outdoorTemperature: Int? = null,
    /**
     * Vorlauf-/Wassertemperatur. Panasonic liefert sie nicht als eigenes Feld für alle Geräte;
     * wir nehmen ein explizites Vorlauf-Feld, falls vorhanden, sonst die Ist-Temperatur der
     * ersten wassergeführten Zone (bei Heizkurven-Betrieb ist das die Vorlauftemperatur).
     */
    val flowTemperature: Int? = null,
    val zones: List<Zone> = emptyList(),
    val tank: Tank? = null,
    /** „Warmwasser erzwingen“ (Force DHW, am Panel: Wasserhahn mit Pfeil) aktiv */
    val forceHotWater: Boolean = false,
    /** Leise-Modus: 0 = aus, 1–3 = Stufe (`quietMode`) */
    val quietMode: Int = 0,
    /** Powerful: 0 = aus, 1/2/3 = 30/60/90 Minuten (`powerful`) */
    val powerful: Int = 0,
    /** Zusatzheizstab erzwingen (`forceHeater`) */
    val forceHeater: Boolean = false,
    /** Urlaubsmodus aktiv (`holidayTimer`) */
    val holidayTimer: Boolean = false,
    val faults: List<String> = emptyList(),
    /** Zeitpunkt des Abrufs, Unix-Millisekunden. */
    val fetchedAt: Long = System.currentTimeMillis(),
)

/** Was die Wärmepumpe in diesem Moment tut – für die Statusanzeige im Widget. */
enum class Activity(val label: String) {
    OFF("Aus"),
    IDLE("Bereit"),
    HEATING("Heizt"),
    COOLING("Kühlt"),
    HOT_WATER("Warmwasser"),
    DEFROST("Taut ab"),
}

val HeatPumpStatus.activity: Activity
    get() = when {
        defrosting -> Activity.DEFROST
        !on -> Activity.OFF
        direction == Direction.WATER -> Activity.HOT_WATER
        direction == Direction.PUMP && mode.isCooling -> Activity.COOLING
        direction == Direction.PUMP -> Activity.HEATING
        else -> Activity.IDLE
    }

/** Betriebsart wie am Bedienpanel der Wärmepumpe. */
enum class Operation(val label: String, val zones: Boolean, val cooling: Boolean, val hotWater: Boolean) {
    HEAT_AND_WATER("Heizen + Warmwasser", true, false, true),
    HEAT("Heizen", true, false, false),
    COOL("Kühlen", true, true, false),
    COOL_AND_WATER("Kühlen + Warmwasser", true, true, true),
    WATER("Warmwasser", false, false, true),
    NONE("Aus", false, false, false);

    /**
     * Nächste Stufe beim Tippen, Reihenfolge wie die Symbole am Panel:
     * Heizen + WW → Heizen → Kühlen → Kühlen + WW → Warmwasser → …
     * Ohne Kühlfunktion werden die Kühl-Stufen übersprungen.
     */
    fun next(coolingSupported: Boolean): Operation {
        val cycle = listOf(HEAT_AND_WATER, HEAT, COOL, COOL_AND_WATER, WATER)
            .filter { coolingSupported || !it.cooling }
        val i = cycle.indexOf(this)
        return if (i < 0) HEAT_AND_WATER else cycle[(i + 1) % cycle.size]
    }
}

/** Kann die Anlage kühlen? (Panasonic meldet dann einen Kühl-Sollwertbereich je Zone.) */
val HeatPumpStatus.coolingSupported: Boolean
    get() = zones.any { it.coolMin != null && it.coolMax != null }

val HeatPumpStatus.operation: Operation
    get() {
        val zonesOn = zones.any { it.on }
        val water = tank?.on == true
        return when {
            zonesOn && mode.isCooling -> if (water) Operation.COOL_AND_WATER else Operation.COOL
            zonesOn -> if (water) Operation.HEAT_AND_WATER else Operation.HEAT
            water -> Operation.WATER
            else -> Operation.NONE
        }
    }

/** Powerful-Dauer, wie in der Comfort-Cloud-App (`powerfulRequest`). */
enum class PowerfulTime(val apiValue: Int, val label: String) {
    OFF(0, "Aus"),
    MIN_30(1, "30 min"),
    MIN_60(2, "60 min"),
    MIN_90(3, "90 min");

    companion object {
        fun fromApi(v: Int?): PowerfulTime = entries.firstOrNull { it.apiValue == v } ?: OFF
    }
}

/** Verbrauch einer Stunde in kWh. */
@Serializable
data class HourConsumption(
    val hour: Int,
    val heat: Double = 0.0,
    val cool: Double = 0.0,
    val hotWater: Double = 0.0,
    /** Außentemperatur dieser Stunde (°C), falls die Cloud sie liefert. */
    val outdoorTemp: Double? = null,
) {
    val total get() = heat + cool + hotWater
}

/** Stündlicher Verbrauch eines Tages, wie im Comfort-Cloud-Monitor (Ansicht „Tag“). */
@Serializable
data class DayConsumption(
    /** ISO-Datum, z.B. 2026-11-24 */
    val date: String,
    val hours: List<HourConsumption>,
    /** Wann diese Werte von der Cloud geholt wurden (epoch ms); 0 = unbekannt (alter Cache). */
    val fetchedAt: Long = 0,
) {
    val total get() = hours.sumOf { it.total }

    /**
     * true, wenn die Werte erst nach Ende des Tages (plus [FINAL_GRACE_HOURS] Puffer, weil die Cloud
     * die letzte Stunde verzögert nachliefert) geholt wurden. Nur dann ist der Tag vollständig und
     * muss nicht mehr neu geladen werden. Ein tagsüber geladener Tag fehlt sonst ab der Abrufstunde.
     */
    fun isFinal(zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val endOfDay = LocalDate.parse(date).plusDays(1).atStartOfDay(zone)
        return fetchedAt >= endOfDay.plusHours(FINAL_GRACE_HOURS).toInstant().toEpochMilli()
    }

    companion object {
        const val FINAL_GRACE_HOURS = 2L
    }
}

open class ComfortCloudException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Login fehlgeschlagen oder Session abgelaufen – der Nutzer muss sich neu anmelden. */
class NeedsLoginException(message: String, cause: Throwable? = null) : ComfortCloudException(message, cause)

class ApiException(val code: String?, message: String) : ComfortCloudException(message)
