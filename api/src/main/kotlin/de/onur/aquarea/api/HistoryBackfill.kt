package de.onur.aquarea.api

import java.time.LocalDate
import java.time.YearMonth

/** Ein Tag für die Auswertung; null, wenn die Cloud für den Tag keinen Verbrauch hat. */
fun DayConsumption.toDailyStat(minTemps: Int = 1): DailyStat? {
    if (total <= 0) return null
    val temps = hours.mapNotNull { it.outdoorTemp }
    return DailyStat(
        date, hours.sumOf { it.heat }, hours.sumOf { it.cool }, hours.sumOf { it.hotWater },
        temps.takeIf { it.size >= minTemps }?.average(),
    )
}

/**
 * Lädt fehlende Tage für die Auswertung Außentemperatur gegen Verbrauch nach. Zuerst die Monatswerte
 * (ein Abruf pro Monat), dann nur die Tage einzeln, denen noch die Außentemperatur fehlt.
 * Jeder Tag wird sofort gespeichert, damit bei einem Abbruch nichts verloren geht.
 */
class HistoryBackfill(
    private val month: (YearMonth) -> PeriodConsumption,
    private val day: (LocalDate) -> DayConsumption,
    private val known: () -> List<DailyStat>,
    private val save: (List<DailyStat>) -> Unit,
    /** Pause zwischen zwei Abrufen, um die Cloud nicht zu überlasten. */
    private val pauseMs: Long = 200,
) {
    data class Result(
        /** Gewünschter Zeitraum in Tagen. */
        val days: Int,
        val loaded: Int = 0,
        val withoutTemp: Int = 0,
        /** Tage, für die die Cloud keinen Verbrauch hat. */
        val empty: Int = 0,
        val failed: Int = 0,
        val lastError: String? = null,
        /** Vorzeitig wegen Fehlern beendet. */
        val aborted: Boolean = false,
        val cancelled: Boolean = false,
    ) {
        val message: String
            get() {
                val parts = mutableListOf<String>()
                if (loaded > 0) {
                    parts += "${count(loaded)} geladen" +
                        (if (withoutTemp > 0) ", davon $withoutTemp ohne Außentemperatur (nicht im Diagramm)." else ".")
                }
                if (empty > 0) parts += "Für ${count(empty)} hat die Cloud keine Werte."
                when {
                    cancelled -> parts += "Angehalten."
                    aborted -> parts += "Abgebrochen: $lastError"
                    failed > 0 -> parts += "${count(failed)} ${if (failed == 1) "ließ" else "ließen"} sich nicht laden ($lastError)."
                }
                return if (parts.isEmpty()) "Alle $days Tage sind schon geladen." else parts.joinToString(" ")
            }

        private fun count(n: Int) = if (n == 1) "1 Tag" else "$n Tage"
    }

    /** Blockiert. [onProgress] bekommt (Tag, Anzahl) der Einzelabrufe. */
    fun run(
        days: Int,
        today: LocalDate = LocalDate.now(),
        cancelled: () -> Boolean = { false },
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Result {
        val have = known().filter { it.outdoorTemp != null }.map { it.date }.toSet()
        val missing = (1..days).map { today.minusDays(it.toLong()) }.filter { it.toString() !in have }
        var r = Result(days)
        var errorsInARow = 0

        /** true = weitermachen, false = abbrechen */
        fun failed(e: Throwable): Boolean {
            val login = e is NeedsLoginException
            r = r.copy(lastError = if (login) "Anmeldung abgelaufen, bitte neu anmelden" else e.message ?: e.javaClass.simpleName)
            if (login || ++errorsInARow >= MAX_ERRORS) r = r.copy(aborted = true)
            return !r.aborted
        }

        val single = mutableListOf<LocalDate>()
        for ((m, dates) in missing.groupBy { YearMonth.from(it) }) {
            if (cancelled()) return r.copy(cancelled = true)
            val data = try {
                month(m).also { errorsInARow = 0 }
            } catch (e: Exception) {
                if (!failed(e)) return r
                null
            }
            val fromMonth = mutableListOf<DailyStat>()
            for (date in dates) {
                val item = data?.item(date.dayOfMonth)
                when {
                    // Monatswerte unbekannt oder zu frisch, um vollständig zu sein: einzeln laden
                    data == null || date >= today.minusDays(FRESH_DAYS) -> single += date
                    item == null || item.total <= 0 -> r = r.copy(empty = r.empty + 1)
                    item.outdoorTemp != null ->
                        fromMonth += DailyStat(date.toString(), item.heat, item.cool, item.hotWater, item.outdoorTemp)
                    else -> single += date
                }
            }
            if (fromMonth.isNotEmpty()) {
                save(fromMonth)
                r = r.copy(loaded = r.loaded + fromMonth.size)
            }
        }

        errorsInARow = 0
        single.forEachIndexed { i, date ->
            if (cancelled()) return r.copy(cancelled = true)
            onProgress(i + 1, single.size)
            if (i > 0 && pauseMs > 0) Thread.sleep(pauseMs)
            try {
                val stat = day(date).toDailyStat()
                errorsInARow = 0
                if (stat == null) {
                    r = r.copy(empty = r.empty + 1)
                } else {
                    save(listOf(stat))
                    r = r.copy(loaded = r.loaded + 1, withoutTemp = r.withoutTemp + if (stat.outdoorTemp == null) 1 else 0)
                }
            } catch (e: Exception) {
                r = r.copy(failed = r.failed + 1)
                if (!failed(e)) return r
            }
        }
        return r
    }

    companion object {
        /** Nach so vielen Fehlern hintereinander aufhören. */
        const val MAX_ERRORS = 3
        /** Für die letzten Tage können die Monatswerte noch unvollständig sein. */
        private const val FRESH_DAYS = 2L
    }
}
