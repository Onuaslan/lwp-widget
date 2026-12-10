package de.onur.aquarea

import de.onur.aquarea.api.PeriodItem
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.IsoFields
import java.util.Locale
import kotlin.math.roundToInt

/** Was das Widget-Diagramm zeigt. */
enum class ViewMode { DAY, WEEK, MONTH }

/** Ein Balken der Wochen-/Monatsansicht; [ghost] = Wert der Vergleichsperiode (gestrichelt). */
data class Bar(
    val label: String?,
    val heat: Double,
    val cool: Double,
    val hotWater: Double,
    val ghost: Double?,
    val highlight: Boolean,
) {
    val total get() = heat + cool + hotWater
}

data class PeriodView(
    val title: String,
    val subtitle: String,
    val bars: List<Bar>,
    val total: Double,
    /** Verbrauch der Vergleichsperiode über dieselben Tage (null = keine Daten). */
    val compare: Double?,
    /** z. B. „Vorwoche Mo–Do“ oder „Dez 2025, 1.–10.“ */
    val compareLabel: String,
    /** Kurzname für die Legende, z. B. „Vorwoche“ oder „Dez 2025“ */
    val legendLabel: String,
    val firstDay: LocalDate,
    /** Wie viele Tage der Periode schon begonnen haben (für die Grundpauschale). */
    val days: Int,
) {
    /** Änderung in Prozent gegenüber der Vergleichsperiode, gerundet. */
    val changePct: Int? get() = compare?.takeIf { it > 0.05 }?.let { ((total / it - 1) * 100).roundToInt() }
}

/** Rechnet Wochen- und Monatsansichten aus den gespeicherten Monats- und Tagesdaten. */
object Periods {
    private val DAY_NAMES = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So")
    private val MONTHS = listOf("Jän", "Feb", "Mär", "Apr", "Mai", "Jun", "Jul", "Aug", "Sep", "Okt", "Nov", "Dez")
    private val MONTHS_LONG = listOf("Jänner", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember")

    fun monthShort(m: YearMonth) = "${MONTHS[m.monthValue - 1]} ${m.year}"
    fun monthLong(m: YearMonth) = "${MONTHS_LONG[m.monthValue - 1]} ${m.year}"

    /** Verbrauch eines Tages: heute aus den Stundenwerten (aktueller), sonst aus den Monatsdaten. */
    fun day(storage: Storage, date: LocalDate, today: LocalDate = LocalDate.now()): PeriodItem? {
        val hourly = storage.consumption(date.toString())
        val monthly = storage.period(YearMonth.from(date).toString())?.item(date.dayOfMonth)
        if (date.isAfter(today)) return null
        return when {
            date == today && hourly != null -> hourly.toItem(date)
            monthly != null && (hourly == null || monthly.total >= hourly.total - 0.01) -> monthly
            hourly != null -> hourly.toItem(date)
            else -> monthly
        }
    }

    private fun de.onur.aquarea.api.DayConsumption.toItem(date: LocalDate): PeriodItem {
        val temps = hours.mapNotNull { it.outdoorTemp }
        return PeriodItem(
            date.dayOfMonth, hours.sumOf { it.heat }, hours.sumOf { it.cool }, hours.sumOf { it.hotWater },
            temps.takeIf { it.isNotEmpty() }?.average(),
        )
    }

    fun weekStart(offset: Int, today: LocalDate = LocalDate.now()): LocalDate =
        today.with(DayOfWeek.MONDAY).minusWeeks(offset.toLong())

    fun monthOf(offset: Int, today: LocalDate = LocalDate.now()): YearMonth = YearMonth.from(today).minusMonths(offset.toLong())

    /** Monate, deren Tageswerte für die Ansicht gebraucht werden (inkl. Vergleich). */
    fun neededMonths(mode: ViewMode, offset: Int, today: LocalDate = LocalDate.now()): Set<YearMonth> = when (mode) {
        ViewMode.DAY -> setOf(YearMonth.from(today))
        ViewMode.WEEK -> {
            val start = weekStart(offset, today)
            (-7..6).map { YearMonth.from(start.plusDays(it.toLong())) }.toSet()
        }
        ViewMode.MONTH -> monthOf(offset, today).let { setOf(it, it.minusYears(1)) }
    }

    fun week(storage: Storage, offset: Int, today: LocalDate = LocalDate.now()): PeriodView {
        val start = weekStart(offset, today)
        val days = (0..6).map { start.plusDays(it.toLong()) }
        val current = days.map { day(storage, it, today) }
        val previous = days.map { day(storage, it.minusWeeks(1), today) }
        val elapsed = days.indices.filter { !days[it].isAfter(today) }
        val bars = days.indices.map { i ->
            val c = current[i]
            Bar(DAY_NAMES[i], c?.heat ?: 0.0, c?.cool ?: 0.0, c?.hotWater ?: 0.0, previous[i]?.total, days[i] == today)
        }
        val total = elapsed.sumOf { current[it]?.total ?: 0.0 }
        val cmpDays = elapsed.filter { previous[it] != null }
        val compare = cmpDays.takeIf { it.isNotEmpty() }?.sumOf { previous[it]!!.total }
        val last = elapsed.lastOrNull() ?: 0
        val kw = start.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        val end = start.plusDays(6)
        val range = if (start.month == end.month) "${start.dayOfMonth}.–${end.dayOfMonth}. ${MONTHS[end.monthValue - 1]}"
        else "${start.dayOfMonth}. ${MONTHS[start.monthValue - 1]}–${end.dayOfMonth}. ${MONTHS[end.monthValue - 1]}"
        return PeriodView(
            title = "KW $kw",
            subtitle = range,
            bars = bars,
            total = total,
            compare = compare,
            compareLabel = if (last >= 6) "Vorwoche" else "Vorwoche ${DAY_NAMES[0]}–${DAY_NAMES[last]}",
            legendLabel = "Vorwoche",
            firstDay = start,
            days = elapsed.size,
        )
    }

    fun month(storage: Storage, offset: Int, today: LocalDate = LocalDate.now()): PeriodView {
        val month = monthOf(offset, today)
        val lastYear = month.minusYears(1)
        val days = (1..month.lengthOfMonth()).map { month.atDay(it) }
        val current = days.map { day(storage, it, today) }
        val previous = days.map { d -> if (d.dayOfMonth <= lastYear.lengthOfMonth()) day(storage, lastYear.atDay(d.dayOfMonth), today) else null }
        val elapsed = days.indices.filter { !days[it].isAfter(today) }
        val labelEvery = 5
        val bars = days.indices.map { i ->
            val c = current[i]
            val label = if (i == 0 || (i + 1) % labelEvery == 0 && i + 1 <= days.size - 2 || i == days.size - 1) "${i + 1}" else null
            Bar(label, c?.heat ?: 0.0, c?.cool ?: 0.0, c?.hotWater ?: 0.0, previous[i]?.total, days[i] == today)
        }
        val total = elapsed.sumOf { current[it]?.total ?: 0.0 }
        val cmpDays = elapsed.filter { previous[it] != null }
        val compare = cmpDays.takeIf { it.isNotEmpty() }?.sumOf { previous[it]!!.total }
        val lastDay = (elapsed.lastOrNull() ?: 0) + 1
        val full = lastDay >= days.size
        return PeriodView(
            title = monthLong(month),
            subtitle = if (full) "ganzer Monat" else "1.–$lastDay. ${MONTHS[month.monthValue - 1]}",
            bars = bars,
            total = total,
            compare = compare,
            compareLabel = if (full) monthShort(lastYear) else "${monthShort(lastYear)}, 1.–$lastDay.",
            legendLabel = monthShort(lastYear),
            firstDay = month.atDay(1),
            days = elapsed.size,
        )
    }

    /**
     * Verbrauch im Kalenderjahr vor [date] (für die automatische Preisstufe). Aus den Jahreswerten
     * (Monate davor) plus den Tagen des Monats davor; fehlende Daten zählen als 0.
     */
    fun yearKwhBefore(storage: Storage, date: LocalDate): Double {
        val year = storage.period(date.year.toString())
        val monthsBefore = year?.items?.filter { it.index < date.monthValue }?.sumOf { it.total } ?: 0.0
        val month = storage.period(YearMonth.from(date).toString())
        val daysBefore = month?.items?.filter { it.index < date.dayOfMonth }?.sumOf { it.total } ?: 0.0
        return monthsBefore + daysBefore
    }

    /** Geschätzte Kosten in Euro für [kwh], die ab [from] über [days] Tage angefallen sind, samt anteiliger Grundpauschale. */
    fun cost(storage: Storage, kwh: Double, from: LocalDate, days: Int): Double =
        storage.tariff.costWithFee(kwh, days, yearKwhBefore(storage, from))

    /** Verbrauch des laufenden Monats bis jetzt (Monatsdaten, heute aus Stundenwerten). */
    fun monthSoFar(storage: Storage, today: LocalDate = LocalDate.now()): Double =
        (1..today.dayOfMonth).sumOf { day(storage, today.withDayOfMonth(it), today)?.total ?: 0.0 }

    fun euro(v: Double) = String.format(Locale.GERMANY, "%.2f €", v)
    fun kwh(v: Double, digits: Int = 1) = String.format(Locale.GERMANY, "%.${digits}f kWh", v)
}
