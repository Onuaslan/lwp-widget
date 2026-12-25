package de.onur.aquarea.api

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HotWaterRuleTest {
    private fun status(tank: Int?, set: Int? = 55, force: Boolean = false) = HeatPumpStatus(
        guid = "g", name = "LWP", on = true, mode = Mode.HEAT, direction = Direction.IDLE, defrosting = false,
        tank = Tank(on = false, temperatureNow = tank, heatSet = set), forceHotWater = force,
    )

    @Test
    fun signalSwitchesOnWhenTankIsColdOrUnknown() {
        assertNull(HotWaterRule.skipReason(status(45)))
        assertNull(HotWaterRule.skipReason(status(50)))
        assertNull(HotWaterRule.skipReason(status(null)))
        assertNull(HotWaterRule.skipReason(status(45, set = null)))
        assertNull(HotWaterRule.skipReason(null))
    }

    @Test
    fun switchFromPreviousVersionIsKept() {
        assertTrue(HotWaterRule.enabledInOldSettings("""{"enabled":true,"startSurplusW":1500,"targetTemp":55}"""))
        assertFalse(HotWaterRule.enabledInOldSettings("""{"enabled":false}"""))
        assertFalse(HotWaterRule.enabledInOldSettings(null))
        assertFalse(HotWaterRule.enabledInOldSettings("kaputt"))
    }

    @Test
    fun repeatedSignalDoesNotSwitchAgainWhileRunning() {
        assertNotNull(HotWaterRule.skipReason(status(45, force = true)))
    }

    @Test
    fun repeatedSignalDoesNotRestartWarmTank() {
        assertNotNull(HotWaterRule.skipReason(status(55)))
        assertNotNull(HotWaterRule.skipReason(status(51)))
    }
}
