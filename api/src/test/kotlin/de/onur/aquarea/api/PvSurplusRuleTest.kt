package de.onur.aquarea.api

import de.onur.aquarea.api.PvSurplusRule.Decision
import de.onur.aquarea.api.PvSurplusRule.PvReading
import de.onur.aquarea.api.PvSurplusRule.Run
import de.onur.aquarea.api.PvSurplusRule.Settings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PvSurplusRuleTest {
    private val now = 10_000_000_000L
    private val on = Settings(enabled = true)

    private fun status(tank: Int, op: Operation = Operation.HEAT, fetchedAt: Long = now) = HeatPumpStatus(
        guid = "g", name = "LWP", on = true,
        mode = if (op.cooling) Mode.COOL else Mode.HEAT,
        direction = Direction.IDLE, defrosting = false,
        zones = listOf(Zone(1, "Haus", on = op.zones, heatSet = 30, coolSet = 20, coolMin = 18, coolMax = 25)),
        tank = Tank(on = op.hotWater, temperatureNow = tank, heatSet = 48, heatMax = 65),
        fetchedAt = fetchedAt,
    )

    private fun pv(grid: Double, battery: Double? = null, soc: Double? = null, time: Long = now) =
        PvReading(gridW = grid, batteryW = battery, batterySocPct = soc, time = time)

    @Test
    fun startsOnSurplusAndColdTankRememberingHeat() {
        val d = PvSurplusRule.decide(on, status(45), pv(-2000.0), null, 0, now)
        assertIs<Decision.Start>(d)
        assertEquals(Operation.HEAT, d.previous)
        assertEquals(Operation.HEAT_AND_WATER, d.applied)
    }

    @Test
    fun coolingBecomesCoolingWithWater() {
        val d = PvSurplusRule.decide(on, status(45, Operation.COOL), pv(-2000.0), null, 0, now)
        assertIs<Decision.Start>(d)
        assertEquals(Operation.COOL, d.previous)
        assertEquals(Operation.COOL_AND_WATER, d.applied)
    }

    @Test
    fun noStartWhenDisabledTankWarmSurplusLowOrDataOld() {
        assertEquals(Decision.Nothing, PvSurplusRule.decide(Settings(), status(45), pv(-2000.0), null, 0, now))
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(52), pv(-2000.0), null, 0, now))
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(45), pv(-1000.0), null, 0, now))
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(45), pv(-2000.0, time = now - 3_600_000), null, 0, now))
        // Pause nach dem letzten Lauf
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(45), pv(-2000.0), null, now - 60_000, now))
    }

    @Test
    fun batteryChargeCountsOnlyWhenNearlyFull() {
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(45), pv(-500.0, battery = 2000.0, soc = 60.0), null, 0, now))
        assertIs<Decision.Start>(PvSurplusRule.decide(on, status(45), pv(-500.0, battery = 2000.0, soc = 95.0), null, 0, now))
    }

    private val run = Run(startedAt = now - 30 * 60_000, previous = Operation.HEAT, applied = Operation.HEAT_AND_WATER, forced = true)

    @Test
    fun stopsAtTargetEvenBeforeMinRun() {
        val young = run.copy(startedAt = now - 60_000)
        assertIs<Decision.Stop>(PvSurplusRule.decide(on, status(55, Operation.HEAT_AND_WATER), pv(-2000.0), young, 0, now))
    }

    @Test
    fun stopsOnGridDrawOnlyAfterMinRun() {
        val young = run.copy(startedAt = now - 5 * 60_000)
        val st = status(50, Operation.HEAT_AND_WATER)
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, st, pv(1500.0), young, 0, now))
        assertIs<Decision.Stop>(PvSurplusRule.decide(on, st, pv(1500.0), run, 0, now))
        // Batterie-Entladung zählt auch als Bezug
        assertIs<Decision.Stop>(PvSurplusRule.decide(on, st, pv(0.0, battery = -1200.0), run, 0, now))
        // Pumpe läuft mit Rest-Überschuss: weiter
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, st, pv(100.0), run, 0, now))
    }

    @Test
    fun manualChangeIsLeftAlone() {
        val d = PvSurplusRule.decide(on, status(50, Operation.COOL), pv(-2000.0), run, 0, now)
        assertIs<Decision.Abandon>(d)
        // kurz nach dem Start meldet die Pumpe noch die alte Betriebsart: kein Handeingriff
        val young = run.copy(startedAt = now - 60_000)
        assertEquals(Decision.Nothing, PvSurplusRule.decide(on, status(50, Operation.HEAT), pv(-2000.0), young, 0, now))
    }

    @Test
    fun disablingDuringRunRestores() {
        assertIs<Decision.Stop>(PvSurplusRule.decide(Settings(), status(50, Operation.HEAT_AND_WATER), pv(-2000.0), run, 0, now))
    }
}
