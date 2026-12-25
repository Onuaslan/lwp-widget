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

/** Verbrauch eines Tages (Monatsansicht) oder eines Monats (Jahresansicht) in kWh. */
@Serializable
data class PeriodItem(
    /** Tag im Monat (1–31) bzw. Monat im Jahr (1–12). */
    val index: Int,
    val heat: Double = 0.0,
    val cool: Double = 0.0,
    val hotWater: Double = 0.0,
    /** Mittlere Außentemperatur, falls die Cloud sie liefert. */
    val outdoorTemp: Double? = null,
) {
    val total get() = heat + cool + hotWater
}

/**
 * Tageswerte eines Monats (Comfort Cloud `dataMode` 1) oder Monatswerte eines Jahres (`dataMode` 2).
 * [key] ist „2026-12“ (Monat) bzw. „2026“ (Jahr).
 */
@Serializable
data class PeriodConsumption(
    val key: String,
    val items: List<PeriodItem>,
    val fetchedAt: Long = 0,
) {
    val total get() = items.sumOf { it.total }
    fun item(index: Int) = items.firstOrNull { it.index == index }

    /** Vollständig, wenn nach Ende des Zeitraums (+2 h) geladen. */
    fun isFinal(zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val end = if (key.length == 4) LocalDate.of(key.toInt() + 1, 1, 1)
        else LocalDate.parse("$key-01").plusMonths(1)
        return fetchedAt >= end.atStartOfDay(zone).plusHours(DayConsumption.FINAL_GRACE_HOURS).toInstant().toEpochMilli()
    }
}

/** Wie der Arbeitspreis gewählt wird. */
@Serializable
enum class TariffMode(val label: String) {
    TIER1("Immer Preis Stufe 1"),
    TIER2("Immer Preis Stufe 2"),
    AUTO("Automatisch nach Jahresverbrauch"),
}

/**
 * Stromtarif mit zwei Verbrauchsstufen (z. B. Kelag Energiezukunft: 15,00 ct bis 3 500 kWh im Jahr,
 * 11,40 ct darüber). Alle Preise brutto. Die Kosten sind immer eine Schätzung: Die Stufe hängt am
 * Jahresverbrauch des ganzen Zählers, die Cloud kennt nur die Wärmepumpe.
 */
@Serializable
data class Tariff(
    val tier1Ct: Double = 15.00,
    val tier2Ct: Double = 11.40,
    val thresholdKwh: Double = 3500.0,
    val baseFeeYearEur: Double = 64.80,
    val mode: TariffMode = TariffMode.AUTO,
    /** Grundpauschale anteilig pro Tag zu den Kosten rechnen. */
    val includeBaseFee: Boolean = true,
) {
    /** Anteil der Grundpauschale pro Tag (Jahrespauschale / 365). */
    val baseFeePerDay: Double get() = if (includeBaseFee) baseFeeYearEur / 365.0 else 0.0

    /** Arbeitspreis für [kwh] plus Grundpauschale für [days] Tage. */
    fun costWithFee(kwh: Double, days: Int, kwhBeforeInYear: Double = 0.0) = cost(kwh, kwhBeforeInYear) + days * baseFeePerDay

    /**
     * Kosten in Euro für [kwh]. Bei [TariffMode.AUTO] kostet der Teil bis zur Schwelle (gezählt ab
     * [kwhBeforeInYear], dem Verbrauch des Jahres vor diesem Zeitraum) den Preis der Stufe 1, der Rest Stufe 2.
     */
    fun cost(kwh: Double, kwhBeforeInYear: Double = 0.0): Double = when (mode) {
        TariffMode.TIER1 -> kwh * tier1Ct / 100
        TariffMode.TIER2 -> kwh * tier2Ct / 100
        TariffMode.AUTO -> {
            val inTier1 = (thresholdKwh - kwhBeforeInYear).coerceIn(0.0, kwh)
            (inTier1 * tier1Ct + (kwh - inTier1) * tier2Ct) / 100
        }
    }

    /** Preis, der gerade gilt (für die Anzeige „ct/kWh“). */
    fun currentCt(kwhInYear: Double = 0.0) = when (mode) {
        TariffMode.TIER1 -> tier1Ct
        TariffMode.TIER2 -> tier2Ct
        TariffMode.AUTO -> if (kwhInYear < thresholdKwh) tier1Ct else tier2Ct
    }
}

/** Ein Tag für die Auswertung Außentemperatur gegen Verbrauch. */
@Serializable
data class DailyStat(
    val date: String,
    val heat: Double,
    val cool: Double,
    val hotWater: Double,
    val outdoorTemp: Double?,
) {
    val total get() = heat + cool + hotWater
}

/** Ergebnis der Auswertung: lineare Näherung Heizen-kWh pro Tag über der Außentemperatur. */
data class HeatingAnalysis(
    val days: Int,
    /** kWh pro Tag mehr je 1 °C kälter (positiv). */
    val kwhPerDegree: Double,
    /** Außentemperatur, ab der rechnerisch nicht mehr geheizt wird (Heizgrenze). */
    val heatingLimit: Double?,
    val slope: Double,
    val intercept: Double,
) {
    fun heatAt(temp: Double) = (intercept + slope * temp).coerceAtLeast(0.0)

    companion object {
        /**
         * Kleinste Quadrate über Tage mit Außentemperatur; null, wenn zu wenig oder zu gleiche Daten.
         * Modell: unter der Heizgrenze eine Gerade, darüber 0. Sonst würden die heizfreien Sommertage
         * bei langen Zeiträumen die Gerade verflachen und die Heizgrenze verschieben.
         */
        fun of(stats: List<DailyStat>): HeatingAnalysis? {
            val pts = stats.mapNotNull { s -> s.outdoorTemp?.let { it to s.heat } }.sortedBy { it.first }
            val all = line(pts, pts.size) ?: return null
            fun error(a: HeatingAnalysis) = pts.sumOf { (t, heat) -> (heat - a.heatAt(t)).let { it * it } }
            // Gerade jeweils nur durch die n kältesten Tage legen, die beste über alle Tage gewinnt
            return (3 until pts.size)
                .mapNotNull { n -> line(pts.subList(0, n), pts.size)?.takeIf { it.slope < 0 } }
                .plus(all)
                .minBy(::error)
        }

        private fun line(pts: List<Pair<Double, Double>>, days: Int): HeatingAnalysis? {
            if (pts.size < 3) return null
            val n = pts.size.toDouble()
            val mx = pts.sumOf { it.first } / n
            val my = pts.sumOf { it.second } / n
            val sxx = pts.sumOf { (it.first - mx) * (it.first - mx) }
            if (sxx < 1.0) return null
            val slope = pts.sumOf { (it.first - mx) * (it.second - my) } / sxx
            val intercept = my - slope * mx
            val limit = if (slope < 0) -intercept / slope else null
            return HeatingAnalysis(days, -slope, limit, slope, intercept)
        }
    }
}
