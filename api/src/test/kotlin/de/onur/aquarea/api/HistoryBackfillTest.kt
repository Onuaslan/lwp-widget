package de.onur.aquarea.api

import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HistoryBackfillTest {
    private val today = LocalDate.of(2026, 12, 25)
    private val stats = mutableMapOf<String, DailyStat>()
    private val dayCalls = mutableListOf<LocalDate>()

    private fun monthOf(m: YearMonth, temp: Double? = null, kwh: (LocalDate) -> Double = { 10.0 }) =
        PeriodConsumption(m.toString(), (1..m.lengthOfMonth()).map { PeriodItem(it, heat = kwh(m.atDay(it)), outdoorTemp = temp) })

    private fun dayOf(d: LocalDate, temp: Double? = 3.0, kwh: Double = 0.5) =
        DayConsumption(d.toString(), (0..23).map { HourConsumption(it, heat = kwh, outdoorTemp = temp) })

    private fun backfill(
        month: (YearMonth) -> PeriodConsumption = { monthOf(it) },
        day: (LocalDate) -> DayConsumption = { dayOf(it) },
    ) = HistoryBackfill(
        month = month,
        day = { dayCalls += it; day(it) },
        known = { stats.values.toList() },
        save = { l -> l.forEach { stats[it.date] = it } },
        pauseMs = 0,
    )

    @Test
    fun `loads every missing day and reports progress`() {
        val progress = mutableListOf<Pair<Int, Int>>()
        val r = backfill().run(30, today, onProgress = { i, n -> progress += i to n })
        assertEquals(30, r.loaded)
        assertEquals(30, stats.size)
        assertEquals(today.minusDays(30).toString(), stats.keys.min())
        assertEquals(today.minusDays(1).toString(), stats.keys.max())
        assertEquals(30 to 30, progress.last())
        assertEquals("30 Tage geladen.", r.message)
    }

    @Test
    fun `says so when nothing is missing instead of doing nothing silently`() {
        backfill().run(30, today)
        dayCalls.clear()
        val r = backfill().run(30, today)
        assertTrue(dayCalls.isEmpty())
        assertEquals("Alle 30 Tage sind schon geladen.", r.message)
    }

    @Test
    fun `month values with temperature save the slow single requests`() {
        val r = backfill(month = { monthOf(it, temp = 2.0) }).run(60, today)
        // nur die letzten zwei Tage einzeln, weil die Monatswerte dort noch unvollständig sein können
        assertEquals(listOf(today.minusDays(1), today.minusDays(2)), dayCalls)
        assertEquals(60, r.loaded)
    }

    @Test
    fun `days without consumption in the month are not requested one by one`() {
        val start = LocalDate.of(2026, 12, 1)
        val r = backfill(month = { m -> monthOf(m) { if (it < start) 0.0 else 10.0 } }).run(365, today)
        assertEquals(24, r.loaded)
        assertEquals(341, r.empty)
        assertEquals(24, dayCalls.size)
        assertEquals("24 Tage geladen. Für 341 Tage hat die Cloud keine Werte.", r.message)
    }

    @Test
    fun `stops after repeated errors, keeps what was loaded and shows the reason`() {
        val r = backfill(day = { if (it < today.minusDays(5)) throw ComfortCloudException("HTTP 429") else dayOf(it) }).run(30, today)
        assertEquals(5, r.loaded)
        assertEquals(5, stats.size)
        assertEquals(5 + HistoryBackfill.MAX_ERRORS, dayCalls.size)
        assertEquals("5 Tage geladen. Abgebrochen: HTTP 429", r.message)
    }

    @Test
    fun `an expired login stops at once`() {
        val r = backfill(month = { throw NeedsLoginException("x") }).run(30, today)
        assertTrue(dayCalls.isEmpty())
        assertEquals("Abgebrochen: Anmeldung abgelaufen, bitte neu anmelden", r.message)
    }

    @Test
    fun `a single failing day is skipped and counted`() {
        val bad = today.minusDays(4)
        val r = backfill(day = { if (it == bad) throw ComfortCloudException("weg") else dayOf(it) }).run(7, today)
        assertEquals("6 Tage geladen. 1 Tag ließ sich nicht laden (weg).", r.message)
    }

    @Test
    fun `days without outdoor temperature are named`() {
        val r = backfill(day = { dayOf(it, temp = null) }).run(7, today)
        assertEquals("7 Tage geladen, davon 7 ohne Außentemperatur (nicht im Diagramm).", r.message)
    }

    @Test
    fun `can be cancelled`() {
        val r = backfill().run(30, today, cancelled = { dayCalls.size >= 3 })
        assertEquals(3, stats.size)
        assertEquals("3 Tage geladen. Angehalten.", r.message)
    }

    @Test
    fun `summer days do not flatten the heating line`() {
        // 2 kWh je °C unter 15 °C, darüber kein Heizen: über ein ganzes Jahr muss dieselbe Heizgrenze herauskommen
        val year = (-10..30).map { t -> DailyStat("d$t", maxOf(0.0, 2.0 * (15 - t)), 0.0, 2.0, t.toDouble()) }
        val a = assertNotNull(HeatingAnalysis.of(year))
        assertEquals(2.0, a.kwhPerDegree, 1e-6)
        assertEquals(15.0, a.heatingLimit!!, 1e-6)
        assertEquals(41, a.days)
        assertFalse(a.heatAt(25.0) > 0)
    }
}
