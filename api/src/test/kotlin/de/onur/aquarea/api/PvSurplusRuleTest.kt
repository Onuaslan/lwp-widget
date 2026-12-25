package de.onur.aquarea.api

import de.onur.aquarea.api.PvSurplusRule.Decision
import de.onur.aquarea.api.PvSurplusRule.PvReading
import de.onur.aquarea.api.PvSurplusRule.Run
import de.onur.aquarea.api.PvSurplusRule.Settings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PvSurplusRuleTest {
    private val min = 60_000L
    private val now = 10_000_000_000L
    private val on = Settings(enabled = true)

    private fun status(
        tank: Int,
        op: Operation = Operation.HEAT,
        fetchedAt: Long = now,
        force: Boolean = false,
        direction: Direction = Direction.IDLE,
        heatMax: Int = 65,
    ) = HeatPumpStatus(
        guid = "g", name = "LWP", on = true,
        mode = if (op.cooling) Mode.COOL else Mode.HEAT,
        direction = direction, defrosting = false,
        zones = listOf(Zone(1, "Haus", on = op.zones, heatSet = 30, coolSet = 20, coolMin = 18, coolMax = 25)),
        tank = Tank(on = op.hotWater, temperatureNow = tank, heatSet = 48, heatMax = heatMax),
        forceHotWater = force,
        fetchedAt = fetchedAt,
    )

    private fun pv(grid: Double, battery: Double? = null, soc: Double? = 80.0, time: Long = now) =
        PvReading(gridW = grid, batteryW = battery, batterySocPct = soc, time = time)

    /** Entscheidung ohne laufenden Vorgang; Überschuss besteht standardmäßig seit 15 Minuten. */
    private fun idle(
        st: HeatPumpStatus = status(45),
        reading: PvReading = pv(-2000.0),
        s: Settings = on,
        since: Long? = now - 15 * min,
        lastStop: Long = 0,
    ) = PvSurplusRule.decide(s, st, reading, null, since, lastStop, now)

    private val run = Run(
        startedAt = now - 60 * min, previous = Operation.HEAT, applied = Operation.HEAT_AND_WATER,
        forced = true, target = 55,
    )

    private fun running(st: HeatPumpStatus?, r: Run = run, reading: PvReading? = pv(-2000.0), s: Settings = on) =
        PvSurplusRule.decide(s, st, reading, r, null, 0, now)

    // ---- Einschalten ----

    @Test
    fun startsAfter15MinutesRememberingHeat() {
        val d = assertIs<Decision.Start>(idle())
        assertEquals(Operation.HEAT, d.previous)
        assertEquals(Operation.HEAT_AND_WATER, d.applied)
        assertEquals(55, d.target)
    }

    @Test
    fun coolingBecomesCoolingWithWater() {
        val d = assertIs<Decision.Start>(idle(status(45, Operation.COOL)))
        assertEquals(Operation.COOL, d.previous)
        assertEquals(Operation.COOL_AND_WATER, d.applied)
    }

    @Test
    fun noStartBeforeSurplusLasted15Minutes() {
        assertEquals(Decision.Nothing, idle(since = null))
        assertEquals(Decision.Nothing, idle(since = now - 10 * min))
        // Es zählen Messwerte, nicht die Uhr: der letzte Wert kam nur 5 Minuten nach dem ersten
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, time = now - 10 * min), since = now - 15 * min))
        // Der 15-Minuten-Abruf kommt oft ein paar Sekunden früher
        assertIs<Decision.Start>(idle(since = now - 15 * min + 30_000))
    }

    @Test
    fun surplusThresholdIsConfigurable() {
        assertEquals(Decision.Nothing, idle(reading = pv(-1000.0)))
        assertIs<Decision.Start>(idle(reading = pv(-1000.0), s = on.copy(startSurplusW = 800)))
    }

    @Test
    fun noStartBelowMinimumBatteryOrWithUnknownBattery() {
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, soc = 19.0)))
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, soc = null)))
        assertIs<Decision.Start>(idle(reading = pv(-2000.0, soc = 20.0)))
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, soc = 30.0), s = on.copy(minSocPct = 40)))
    }

    @Test
    fun batteryChargeIsSurplusAndDischargeIsNot() {
        assertIs<Decision.Start>(idle(reading = pv(0.0, battery = 2000.0, soc = 25.0)))
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, battery = -1500.0)))
    }

    @Test
    fun noStartWhenDisabledTankWarmDataOldOrCoolingDown() {
        assertEquals(Decision.Nothing, idle(s = Settings()))
        assertEquals(Decision.Nothing, idle(status(52)))
        assertEquals(Decision.Nothing, idle(reading = pv(-2000.0, time = now - 60 * min), since = now - 90 * min))
        assertEquals(Decision.Nothing, idle(lastStop = now - min))
    }

    @Test
    fun targetIsLimitedToWhatThePumpAllows() {
        assertEquals(50, assertIs<Decision.Start>(idle(status(44, heatMax = 50))).target)
        assertEquals(Decision.Nothing, idle(status(47, heatMax = 50)))
    }

    // ---- 15 Minuten durchgehend ----

    @Test
    fun surplusTimerKeepsFirstTimeAndResetsOnDip() {
        val t0 = now - 30 * min
        val a = pv(-2000.0, time = t0)
        val b = pv(-1800.0, time = t0 + 15 * min)
        assertEquals(t0, PvSurplusRule.surplusSince(on, null, null, a))
        assertEquals(t0, PvSurplusRule.surplusSince(on, a, t0, b))
        assertNull(PvSurplusRule.surplusSince(on, b, t0, pv(-200.0)))
        assertNull(PvSurplusRule.surplusSince(on, b, t0, pv(-2000.0, soc = 15.0)))
    }

    @Test
    fun surplusTimerRestartsAfterDataGap() {
        val a = pv(-2000.0, time = now - 60 * min)
        assertEquals(now, PvSurplusRule.surplusSince(on, a, a.time, pv(-2000.0)))
    }

    @Test
    fun missingBatteryLevelUsesLastKnownForAWhile() {
        val known = pv(-2000.0, soc = 45.0, time = now - 30 * min)
        val gap1 = PvSurplusRule.fillBatteryLevel(known, pv(-2000.0, soc = null, time = now - 15 * min))
        assertEquals(45.0, gap1.batterySocPct)
        val gap2 = PvSurplusRule.fillBatteryLevel(gap1, pv(-2000.0, soc = null))
        assertEquals(45.0, gap2.batterySocPct)
        // Das Alter zählt ab dem letzten echten Wert, nicht ab dem übernommenen
        assertNull(PvSurplusRule.fillBatteryLevel(gap2, pv(-2000.0, soc = null, time = now + 15 * min)).batterySocPct)
        // Echter Wert geht immer vor
        assertEquals(19.0, PvSurplusRule.fillBatteryLevel(known, pv(-2000.0, soc = 19.0)).batterySocPct)
        assertNull(PvSurplusRule.fillBatteryLevel(null, pv(-2000.0, soc = null)).batterySocPct)
    }

    // ---- Laufender Vorgang ----

    @Test
    fun runIsNeverInterruptedByPvValues() {
        val st = status(50, Operation.HEAT_AND_WATER, force = true, direction = Direction.WATER)
        assertEquals(Decision.Nothing, running(st, reading = pv(4000.0, battery = -3000.0, soc = 5.0)))
        assertEquals(Decision.Nothing, running(st, reading = null))
        assertEquals(Decision.Nothing, running(st, reading = pv(-2000.0, time = now - 300 * min)))
    }

    @Test
    fun switchingAutomaticOffLetsRunFinish() {
        assertEquals(Decision.Nothing, running(status(50, Operation.HEAT_AND_WATER), s = Settings()))
        assertIs<Decision.Stop>(running(status(55, Operation.HEAT_AND_WATER), s = Settings()))
    }

    @Test
    fun stopsAtTargetOfTheRun() {
        assertIs<Decision.Stop>(running(status(55, Operation.HEAT_AND_WATER, force = true)))
        assertIs<Decision.Stop>(running(status(50, Operation.HEAT_AND_WATER), run.copy(target = 50)))
        // Läufe aus der Vorversion haben kein eigenes Ziel
        assertIs<Decision.Stop>(running(status(55, Operation.HEAT_AND_WATER), run.copy(target = null)))
    }

    @Test
    fun safetyLimitEndsRun() {
        val st = status(50, Operation.HEAT_AND_WATER)
        assertEquals(Decision.Nothing, running(st, run.copy(startedAt = now - 359 * min)))
        assertIs<Decision.Stop>(running(st, run.copy(startedAt = now - 360 * min)))
    }

    @Test
    fun forcedPumpMayReportWaterOnly() {
        assertEquals(Decision.Nothing, running(status(50, Operation.WATER, force = true, direction = Direction.WATER)))
        assertIs<Decision.Stop>(running(status(55, Operation.WATER, force = true)))
    }

    @Test
    fun pumpEndingForceModeItselfEndsRun() {
        val seen = run.copy(forceSeen = true)
        assertIs<Decision.Stop>(running(status(54, Operation.HEAT_AND_WATER), seen))
        // Pumpe macht noch Warmwasser: nicht unterbrechen
        assertEquals(Decision.Nothing, running(status(54, Operation.HEAT_AND_WATER, direction = Direction.WATER), seen))
        // Erzwingen wurde nie gemeldet: kein Rückschluss möglich
        assertEquals(Decision.Nothing, running(status(54, Operation.HEAT_AND_WATER)))
    }

    @Test
    fun forceModeIsRememberedOnlyFromStatusAfterStart() {
        assertTrue(PvSurplusRule.observe(run, status(50, force = true)).forceSeen)
        assertFalse(PvSurplusRule.observe(run, status(50, force = true, fetchedAt = run.startedAt - 1)).forceSeen)
        assertFalse(PvSurplusRule.observe(run, status(50)).forceSeen)
    }

    @Test
    fun manualChangeIsLeftAlone() {
        assertIs<Decision.Abandon>(running(status(50, Operation.COOL)))
        // kurz nach dem Start meldet die Pumpe noch die alte Betriebsart: kein Handeingriff
        assertEquals(Decision.Nothing, running(status(50, Operation.HEAT), run.copy(startedAt = now - min)))
    }

    // ---- Zurückstellen prüfen ----

    @Test
    fun afterRunModeIsCheckedAndOnlyCorrectedIfNeeded() {
        val done = run.copy(finishedAt = now - 10 * min)
        assertEquals(Decision.Done, running(status(55, Operation.HEAT), done))
        assertEquals(Decision.Restore, running(status(55, Operation.HEAT_AND_WATER), done))
        assertEquals(Decision.Restore, running(status(55, Operation.WATER), done))
        // von Hand gewählt: so lassen
        assertEquals(Decision.Done, running(status(55, Operation.COOL), done))
        // nicht endlos versuchen
        assertEquals(Decision.Done, running(status(55, Operation.WATER), done.copy(restoreTries = PvSurplusRule.MAX_RESTORE_TRIES)))
        // Pumpe braucht ein paar Minuten, bis sie die Umstellung meldet
        assertEquals(Decision.Nothing, running(status(55, Operation.WATER), done.copy(finishedAt = now - min)))
    }
}
