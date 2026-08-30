package org.groundzero.mesh.power

import org.groundzero.mesh.agent.AgentState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlmPowerGateTest {

    private fun healthy(
        percent: Double = 0.80,
        charging: Boolean = false,
        health: BatteryHealth = BatteryHealth.GOOD,
        remainingMah: Double? = null,
        fullCapacityMah: Double? = 4000.0,
        designCapacityMah: Double? = 4000.0,
        temperatureC: Double? = 28.0,
        powerSaveMode: Boolean = false,
        thermalSeverity: Int? = 0,
    ) = BatteryState(
        percent = percent,
        charging = charging,
        health = health,
        remainingMah = remainingMah,
        fullCapacityMah = fullCapacityMah,
        designCapacityMah = designCapacityMah,
        temperatureC = temperatureC,
        powerSaveMode = powerSaveMode,
        thermalSeverity = thermalSeverity,
    )

    @Test
    fun `a healthy charged phone runs the full budget`() {
        val verdict = SlmPowerGate().evaluate(healthy())
        assertTrue(verdict.allowed, verdict.reason)
        assertEquals(SlmBudget.FULL, verdict.budget)
        assertEquals(SlmDenial.NONE, verdict.denial)
        assertFalse(verdict.escalated)
    }

    @Test
    fun `a dead pack denies regardless of how much charge it claims`() {
        val verdict = SlmPowerGate().evaluate(healthy(percent = 0.95, health = BatteryHealth.DEAD))
        assertFalse(verdict.allowed)
        assertEquals(SlmDenial.BATTERY_FAULT, verdict.denial)
    }

    @Test
    fun `an alarm cannot override a battery fault`() {
        val verdict = SlmPowerGate().evaluate(
            healthy(percent = 0.95, health = BatteryHealth.FAILURE),
            AgentState.ALARM,
        )
        assertFalse(verdict.allowed)
        assertEquals(SlmDenial.BATTERY_FAULT, verdict.denial)
    }

    @Test
    fun `a hot battery denies, and an alarm cannot override that either`() {
        val hot = healthy(temperatureC = 46.0)
        assertEquals(SlmDenial.THERMAL, SlmPowerGate().evaluate(hot).denial)
        assertEquals(SlmDenial.THERMAL, SlmPowerGate().evaluate(hot, AgentState.ALARM).denial)
    }

    @Test
    fun `severe platform thermal throttling denies even with a cool battery reading`() {
        val verdict = SlmPowerGate().evaluate(healthy(temperatureC = 30.0, thermalSeverity = 3))
        assertFalse(verdict.allowed)
        assertEquals(SlmDenial.THERMAL, verdict.denial)
    }

    @Test
    fun `below the hard floor nothing optional runs`() {
        val verdict = SlmPowerGate().evaluate(healthy(percent = 0.05))
        assertFalse(verdict.allowed)
        assertEquals(SlmDenial.RESERVE_FLOOR, verdict.denial)
    }

    @Test
    fun `an alarm reaches lower than calm does, but not below its own floor`() {
        val gate = SlmPowerGate()
        // 0.10 is under the calm floor of 0.08? No: it is above it, so use 0.07 for both.
        val nearlyFlat = healthy(percent = 0.07)
        assertEquals(SlmDenial.RESERVE_FLOOR, gate.evaluate(nearlyFlat).denial)
        assertEquals(SlmDenial.RESERVE_FLOOR, gate.evaluate(nearlyFlat, AgentState.ALARM).denial)

        // Between the two floors: calm is refused, alarm is not.
        val low = healthy(percent = 0.10)
        assertEquals(SlmDenial.RESERVE_FLOOR, SlmPowerGate().evaluate(low, AgentState.ALARM).denial)
        assertTrue(SlmPowerGate().evaluate(low).denial != SlmDenial.NONE)
    }

    @Test
    fun `a run costing a few mAh is affordable at 30 percent, and the gate says so`() {
        // The honest arithmetic: 500 mAh left, a 420 mAh radio reserve, 80 mAh spendable,
        // and three reduced runs cost about 12 mAh between them. One generation is cheap.
        // This test exists so that nobody "fixes" the gate into refusing it.
        val verdict = SlmPowerGate().evaluate(healthy(percent = 0.30, remainingMah = 500.0))
        assertTrue(verdict.allowed, verdict.reason)
        assertEquals(SlmDenial.NONE, verdict.denial)
    }

    @Test
    fun `the reserve is defended against a calm node and spent for an alarming one`() {
        // 425 mAh left against a 420 mAh reserve: 5 mAh spendable, and three reduced runs
        // need about 12. This is where the budget arithmetic actually bites.
        val thin = healthy(percent = 0.25, remainingMah = 425.0, fullCapacityMah = 4000.0)

        val calm = SlmPowerGate().evaluate(thin)
        assertFalse(calm.allowed, calm.reason)
        assertEquals(SlmDenial.BUDGET, calm.denial)

        val alarm = SlmPowerGate().evaluate(thin, AgentState.ALARM)
        assertTrue(alarm.allowed, alarm.reason)
        assertTrue(alarm.escalated)
        assertEquals(SlmBudget.MINIMAL, alarm.budget)
    }

    @Test
    fun `battery saver is honoured while calm and overridden by an alarm`() {
        val saving = healthy(percent = 0.60, powerSaveMode = true)
        assertEquals(SlmDenial.POWER_SAVE, SlmPowerGate().evaluate(saving).denial)
        assertTrue(SlmPowerGate().evaluate(saving, AgentState.ALARM).allowed)
    }

    @Test
    fun `charging skips the reserve arithmetic but not the shape`() {
        // Charging off a nearly flat power bank: allowed, but not a full-size run.
        val verdict = SlmPowerGate().evaluate(
            healthy(percent = 0.18, charging = true, remainingMah = 200.0),
        )
        assertTrue(verdict.allowed, verdict.reason)
        assertEquals(SlmBudget.MINIMAL, verdict.budget)
    }

    @Test
    fun `the budget shrinks as the charge falls`() {
        val gate = SlmPowerGate()
        assertEquals(SlmBudget.FULL, gate.evaluate(healthy(percent = 0.90)).budget)
        assertEquals(SlmBudget.REDUCED, gate.evaluate(healthy(percent = 0.30, remainingMah = 3000.0)).budget)
        assertEquals(SlmBudget.MINIMAL, gate.evaluate(healthy(percent = 0.20, remainingMah = 3000.0)).budget)
    }

    @Test
    fun `a worn pack is throttled even at a high percentage`() {
        val worn = healthy(percent = 0.90, fullCapacityMah = 2800.0, designCapacityMah = 4000.0)
        assertEquals(0.70, worn.capacityFade!!, 1e-9)
        assertEquals(SlmBudget.REDUCED, SlmPowerGate().evaluate(worn).budget)
    }

    @Test
    fun `an overheating but not fatal pack still answers, in a smaller shape`() {
        val warm = healthy(percent = 0.90, health = BatteryHealth.OVERHEAT, temperatureC = 41.0)
        val verdict = SlmPowerGate().evaluate(warm)
        assertTrue(verdict.allowed, verdict.reason)
        assertEquals(SlmBudget.REDUCED, verdict.budget)
    }

    @Test
    fun `the cooldown holds off a second run and expires`() {
        var now = 1_000_000L
        val gate = SlmPowerGate(clockMs = { now })
        val lean = healthy(percent = 0.30, remainingMah = 3000.0)

        assertTrue(gate.evaluate(lean).allowed)
        gate.recordRun()

        now += 5_000
        val soon = gate.evaluate(lean)
        assertFalse(soon.allowed)
        assertEquals(SlmDenial.COOLDOWN, soon.denial)

        now += PowerPolicy.COOLDOWN_REDUCED_MS
        assertTrue(gate.evaluate(lean).allowed)
    }

    @Test
    fun `a charging phone has no cooldown`() {
        var now = 1_000_000L
        val gate = SlmPowerGate(clockMs = { now })
        val plugged = healthy(percent = 0.90, charging = true)
        assertTrue(gate.evaluate(plugged).allowed)
        gate.recordRun()
        now += 10
        assertTrue(gate.evaluate(plugged).allowed)
    }

    @Test
    fun `a device with no charge counter falls back to the percentage alone`() {
        val blind = BatteryState(percent = 0.75, charging = false)
        val verdict = SlmPowerGate().evaluate(blind)
        assertTrue(verdict.allowed, verdict.reason)
        assertNull(verdict.availableMah)
        assertTrue(verdict.reason.contains("no charge counter"))
    }

    @Test
    fun `an assumed capacity is opt-in and then used`() {
        val blind = BatteryState(percent = 0.10, charging = false)
        assertNull(SlmPowerGate().evaluate(blind).availableMah)
        val assuming = SlmPowerGate(policyCapacityMah = 4000.0).evaluate(blind)
        assertNotNull(assuming.availableMah)
        assertEquals(400.0, assuming.availableMah!!, 1e-9)
    }

    @Test
    fun `every verdict carries a cost estimate and a reason`() {
        for (percent in listOf(0.02, 0.10, 0.25, 0.50, 0.99)) {
            for (state in AgentState.values()) {
                val verdict = SlmPowerGate().evaluate(healthy(percent = percent), state)
                assertTrue(verdict.estimatedCostMah > 0.0)
                assertTrue(verdict.reason.isNotBlank())
                assertEquals(verdict.allowed, verdict.denial == SlmDenial.NONE)
            }
        }
    }

    @Test
    fun `capacity derivation refuses to divide by a near-empty level`() {
        assertNull(BatteryState.deriveFullCapacity(120.0, 0.03))
        assertNull(BatteryState.deriveFullCapacity(null, 0.80))
        assertEquals(4000.0, BatteryState.deriveFullCapacity(2000.0, 0.50)!!, 1e-9)
    }

    @Test
    fun `a percentage handed in as 0 to 100 is refused rather than silently clamped`() {
        assertFailsWith<IllegalArgumentException> { BatteryState(percent = 80.0, charging = false) }
    }
}
