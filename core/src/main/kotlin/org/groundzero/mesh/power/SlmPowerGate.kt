package org.groundzero.mesh.power

import java.util.Locale
import org.groundzero.mesh.agent.AgentState

/**
 * How much work one on-device generation is allowed to do.
 *
 * The gate does not answer yes/no and stop there. A phone at 22% should still be able to
 * answer a responder — just not with a 4096-token context and 260 tokens of output. So the
 * verdict carries the shape of the run as well as permission for it, and the caller applies
 * these instead of its own defaults.
 *
 * @param maxTokens ceiling on generated tokens.
 * @param contextTokens KV-cache size. The dominant *memory* cost and a real energy cost too:
 *   attention is quadratic in it.
 * @param threads CPU threads. Fewer threads is slower per answer but draws less instantaneous
 *   power, which is what a hot or failing battery actually needs.
 */
data class SlmBudget(
    val maxTokens: Int,
    val contextTokens: Int,
    val threads: Int,
) {
    init {
        require(maxTokens > 0) { "maxTokens must be positive, got $maxTokens" }
        require(contextTokens > 0) { "contextTokens must be positive, got $contextTokens" }
        require(threads > 0) { "threads must be positive, got $threads" }
    }

    companion object {
        /** Mains, or a healthy pack above [PowerPolicy.COMFORTABLE_PERCENT]. */
        val FULL = SlmBudget(maxTokens = 260, contextTokens = 4096, threads = 4)

        /** Enough for a real answer, at roughly half the energy. */
        val REDUCED = SlmBudget(maxTokens = 160, contextTokens = 2048, threads = 3)

        /** Two or three sentences. What an alarm gets when the battery is nearly gone. */
        val MINIMAL = SlmBudget(maxTokens = 96, contextTokens = 1024, threads = 2)
    }
}

/** Why the gate said what it said, in the caller's own terms. */
enum class SlmDenial {
    /** Nothing was denied. */
    NONE,

    /** The platform says the pack is dead or failed. */
    BATTERY_FAULT,

    /** Too hot to add a sustained CPU load to, from either the battery or the thermal API. */
    THERMAL,

    /** Below the floor the mesh radio's own reserve is held at. */
    RESERVE_FLOOR,

    /** Enough charge to run, but not enough to run and still meet the reserve. */
    BUDGET,

    /** The user asked the system to conserve. */
    POWER_SAVE,

    /** Ran too recently. Protects against a responder holding the button down. */
    COOLDOWN,
}

/**
 * The gate's answer, and enough of its arithmetic to be argued with.
 *
 * [reason] is written for a responder reading a panel, not for a log. When [allowed] is
 * false the caller shows the deterministic brief and this sentence, so a person can see that
 * the model was *skipped on purpose* rather than broken.
 */
data class SlmVerdict(
    val allowed: Boolean,
    val budget: SlmBudget,
    val denial: SlmDenial,
    val reason: String,
    /** Charge the gate believed was available to spend, mAh. Null when the device said nothing. */
    val availableMah: Double?,
    /** What the gate expected this run to cost, mAh. */
    val estimatedCostMah: Double,
    /** True when an ALARM bought a run the ordinary budget had refused. */
    val escalated: Boolean = false,
)

/**
 * Constants the gate reasons with, in one place so they can be argued with or retuned.
 *
 * ### On where these numbers come from
 *
 * [SLM_DRAW_MA] and [MESH_IDLE_DRAW_MA] are **estimates, not measurements on this
 * hardware.** They are the order-of-magnitude figures for a mid-range ARM SoC holding four
 * cores busy, and for a phone doing BLE advertise/scan with the screen off. They are wrong
 * by some factor on any specific device, and the gate is built so that being wrong by a
 * factor of two changes when the model is skipped rather than whether the mesh survives:
 * the reserve is expressed in hours of radio, the floor is a percentage, and both hold even
 * if the draw figures are badly off.
 *
 * Replace them with real numbers the moment anyone measures a device. That is a two-constant
 * change, which is the reason they are constants.
 *
 * ### What the mAh arithmetic is, and is not
 *
 * Worth stating plainly, because the arithmetic below looks like it is the main event and it
 * is not: at these figures a single generation costs roughly **4 to 6 mAh**. Against a pack
 * holding thousands, that is nothing, and the budget branch therefore only refuses when the
 * phone is already close to the reserve. It is a backstop, not the mechanism.
 *
 * What actually protects the device is the rest of the gate: the hard floor at
 * [HARD_FLOOR_PERCENT], the thermal and health denials, the cooldown that stops a responder
 * turning one question into fifty, and — most of all — the *shape* the run is given
 * ([SlmBudget]), which is what keeps a phone at 20% from being asked for 260 tokens.
 * Pretending the mAh sum were doing the work would be the more impressive-sounding lie.
 */
object PowerPolicy {

    /** Estimated instantaneous draw while generating, mA at nominal pack voltage. */
    const val SLM_DRAW_MA: Double = 700.0

    /** Estimated draw of the mesh doing nothing but staying discoverable, mA. */
    const val MESH_IDLE_DRAW_MA: Double = 35.0

    /**
     * How long the mesh must still be able to run after the model has had its turn.
     *
     * Twelve hours is a night. It is the interval in which a report is still worth
     * relaying and a rescue team is still arriving, and it is the thing the optional
     * feature is not permitted to eat into.
     */
    const val RESERVE_HOURS: Double = 12.0

    /** Below this, nothing optional runs at all. The remaining charge belongs to the radio. */
    const val HARD_FLOOR_PERCENT: Double = 0.08

    /** An ALARM may spend down to here, but no further. */
    const val ESCALATION_FLOOR_PERCENT: Double = 0.12

    /** Below this the run is shrunk even when the budget would allow a full one. */
    const val COMFORTABLE_PERCENT: Double = 0.45

    /** Below this a run is [SlmBudget.MINIMAL]. */
    const val LEAN_PERCENT: Double = 0.22

    /** Battery temperature at or above which no optional CPU load is added. */
    const val THERMAL_DENY_C: Double = 45.0

    /** `PowerManager.THERMAL_STATUS_SEVERE`. At or above this the platform is already throttling. */
    const val THERMAL_DENY_AT: Int = 3

    /**
     * How many further answers must remain affordable after this one.
     *
     * A gate that permits the run that empties the budget has not budgeted; it has just
     * moved the refusal to the next question, which is the one a responder actually needed.
     */
    const val RUNS_IN_HAND: Double = 3.0

    /** Tokens per second the cost estimate assumes, for a small quantised model on CPU. */
    const val ASSUMED_TOKENS_PER_SECOND: Double = 8.0

    /** Minimum gap between runs at a comfortable charge. */
    const val COOLDOWN_COMFORTABLE_MS: Long = 0L

    /** Minimum gap below [COMFORTABLE_PERCENT]. */
    const val COOLDOWN_REDUCED_MS: Long = 20_000L

    /** Minimum gap below [LEAN_PERCENT]. */
    const val COOLDOWN_LEAN_MS: Long = 60_000L

    /**
     * The pack size assumed when the device reports no charge counter and no capacity.
     *
     * Opt-in by name at the call site, and null by default, because an assumed capacity is
     * a number that reads like a measurement on a panel. With it null the gate falls back to
     * percentage rules alone, which are weaker but true.
     */
    val assumedCapacityMah: Double? = null
}

/**
 * Decides whether the on-device model is allowed to run, given the battery.
 *
 * ### Where this sits, and why the order is not negotiable
 *
 * 1. [org.groundzero.mesh.agent.MathEngine] projects the feature vector and
 *    [org.groundzero.mesh.agent.DangerScore] smooths it into a score. That happens on every
 *    sensing tick, costs nothing measurable, and is what actually reaches the mesh.
 * 2. The report is sent. **The gate is not consulted before this and cannot suppress it.**
 * 3. *Then* this class decides whether it is affordable to also ask a language model to
 *    explain the board.
 *
 * Inverting 2 and 3 would make a flat battery able to silence a casualty, which is the one
 * failure this whole architecture is arranged to prevent. The score is the product; the
 * model is commentary on it.
 *
 * ### Why a battery gate at all
 *
 * On-device generation is, by a wide margin, the most expensive thing this app can do: it
 * holds several cores at full tilt for tens of seconds where every other subsystem here
 * measures its draw in milliamps. On a phone that is someone's only link out of a collapsed
 * building, "the advisory ran twice and the radio died at 03:00" is a worse outcome than
 * "the advisory was skipped and the deterministic brief was shown instead". The brief needs
 * no model, so there is always something to fall back to.
 *
 * ### Escalation
 *
 * A node in [AgentState.ALARM] may spend below the ordinary budget, down to
 * [PowerPolicy.ESCALATION_FLOOR_PERCENT]. That is the point of holding a reserve: to have
 * something left for the moment that justifies spending it. Escalation overrides the budget
 * arithmetic only — never a battery fault, never a thermal denial, and never the hard floor.
 *
 * @param policyCapacityMah pack size to assume when the device reports none. Null keeps the
 *   gate on percentage rules rather than inventing a capacity.
 * @param clockMs injectable so the cooldown is testable without sleeping.
 */
class SlmPowerGate(
    private val policyCapacityMah: Double? = PowerPolicy.assumedCapacityMah,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var lastRunAtMs: Long = 0L

    /** Call after a generation actually starts, so the cooldown measures runs and not asks. */
    fun recordRun(atMs: Long = clockMs()) {
        lastRunAtMs = atMs
    }

    /**
     * The decision.
     *
     * @param battery what the platform currently reports.
     * @param state the agent's posture, from the deterministic score that has *already* been
     *   computed and sent. Only [AgentState.ALARM] unlocks the escalation path.
     */
    fun evaluate(battery: BatteryState, state: AgentState = AgentState.CALM): SlmVerdict {
        val budget = shape(battery)
        val cost = estimatedCostMah(budget)
        val available = availableMah(battery)

        // Order matters below, and it is severity order rather than cheapness order: a
        // responder told "battery too hot" learns something; the same phone told "cooling
        // down, try in a minute" because the cooldown check ran first does not.

        if (battery.health.fatal) {
            return deny(
                budget, SlmDenial.BATTERY_FAULT, available, cost,
                "battery reports ${battery.health.name.lowercase(Locale.ROOT)} — no optional load on it",
            )
        }

        val tooHot = (battery.temperatureC ?: Double.NEGATIVE_INFINITY) >= PowerPolicy.THERMAL_DENY_C ||
            (battery.thermalSeverity ?: 0) >= PowerPolicy.THERMAL_DENY_AT
        if (tooHot) {
            val detail = battery.temperatureC
                ?.let { fmt("battery at %.1f C", it) }
                ?: "the platform reports severe thermal throttling"
            return deny(budget, SlmDenial.THERMAL, available, cost, "$detail — the model would make it worse")
        }

        val floor = if (state == AgentState.ALARM) {
            PowerPolicy.ESCALATION_FLOOR_PERCENT
        } else {
            PowerPolicy.HARD_FLOOR_PERCENT
        }
        if (!battery.charging && battery.percent < floor) {
            return deny(
                budget, SlmDenial.RESERVE_FLOOR, available, cost,
                fmt(
                    "at %.0f%% the rest of the charge is the radio's — deterministic brief only",
                    battery.percent * 100,
                ),
            )
        }

        // Power save is an instruction from the person holding the phone, so it is honoured
        // rather than weighed. An alarm overrides it: someone who switched on battery saver
        // this morning did not thereby decide anything about tonight's collapse.
        if (battery.powerSaveMode && !battery.charging && state != AgentState.ALARM) {
            return deny(
                budget, SlmDenial.POWER_SAVE, available, cost,
                "battery saver is on — the model is skipped until it is off, charging, or an alarm",
            )
        }

        // A charging phone at the perimeter has a power bank behind it. Nothing to conserve,
        // so the budget arithmetic is skipped entirely — but not the fault, thermal or
        // cooldown checks above and below, which hold regardless of where the energy comes
        // from.
        val mains = battery.charging && battery.percent >= PowerPolicy.HARD_FLOOR_PERCENT

        if (!mains && available != null) {
            val reserve = reserveMah()
            val spendable = (available - reserve) * battery.health.derate * fadeDerate(battery)
            val needed = cost * PowerPolicy.RUNS_IN_HAND
            if (spendable < needed) {
                if (state != AgentState.ALARM) {
                    return deny(
                        budget, SlmDenial.BUDGET, available, cost,
                        fmt(
                            "%.0f mAh spendable after a %.0f mAh radio reserve, and %d runs need %.0f mAh",
                            spendable.coerceAtLeast(0.0), reserve, PowerPolicy.RUNS_IN_HAND.toInt(), needed,
                        ),
                    )
                }
                // Escalation: the alarm is what the reserve was being held for. Still shrink
                // the run — spending the reserve is not a reason to spend it wastefully.
                return allow(
                    SlmBudget.MINIMAL, available, estimatedCostMah(SlmBudget.MINIMAL),
                    fmt(
                        "alarm state — spending into the radio reserve at %.0f%%, shortest answer only",
                        battery.percent * 100,
                    ),
                    escalated = true,
                )
            }
        }

        val cooldown = cooldownMs(battery)
        val since = clockMs() - lastRunAtMs
        if (lastRunAtMs > 0L && since < cooldown) {
            return deny(
                budget, SlmDenial.COOLDOWN, available, cost,
                fmt("%.0f s since the last answer; %.0f s between runs at this charge", since / 1000.0, cooldown / 1000.0),
            )
        }

        val why = when {
            mains -> "charging — full budget"
            available == null -> fmt("no charge counter on this device; running on the %.0f%% level alone", battery.percent * 100)
            else -> fmt("%.0f%% charge, %.0f mAh spendable after the radio reserve", battery.percent * 100, (available - reserveMah()).coerceAtLeast(0.0))
        }
        return allow(budget, available, cost, why)
    }

    /**
     * How large a run this charge justifies.
     *
     * Charging is not automatically [SlmBudget.FULL]: a phone plugged into a dying power bank
     * at 9% is charging and still nearly empty. The percentage bands apply either way; what
     * charging buys is exemption from the reserve arithmetic, not from the shape.
     */
    private fun shape(battery: BatteryState): SlmBudget = when {
        battery.percent < PowerPolicy.LEAN_PERCENT -> SlmBudget.MINIMAL
        battery.percent < PowerPolicy.COMFORTABLE_PERCENT -> SlmBudget.REDUCED
        battery.health == BatteryHealth.OVERHEAT -> SlmBudget.REDUCED
        // A worn pack sags under load long before its percentage says it should. Fewer
        // threads is the part of the budget that addresses that directly.
        (battery.capacityFade ?: 1.0) < WORN_PACK_FADE -> SlmBudget.REDUCED
        else -> SlmBudget.FULL
    }

    private fun cooldownMs(battery: BatteryState): Long = when {
        battery.charging -> PowerPolicy.COOLDOWN_COMFORTABLE_MS
        battery.percent < PowerPolicy.LEAN_PERCENT -> PowerPolicy.COOLDOWN_LEAN_MS
        battery.percent < PowerPolicy.COMFORTABLE_PERCENT -> PowerPolicy.COOLDOWN_REDUCED_MS
        else -> PowerPolicy.COOLDOWN_COMFORTABLE_MS
    }

    /** mAh one run of this shape is expected to cost. */
    fun estimatedCostMah(budget: SlmBudget): Double {
        val seconds = budget.maxTokens / PowerPolicy.ASSUMED_TOKENS_PER_SECOND
        return PowerPolicy.SLM_DRAW_MA * seconds / 3600.0
    }

    /** mAh the mesh needs to stay discoverable for [PowerPolicy.RESERVE_HOURS]. */
    fun reserveMah(): Double = PowerPolicy.MESH_IDLE_DRAW_MA * PowerPolicy.RESERVE_HOURS

    private fun availableMah(battery: BatteryState): Double? =
        battery.chargeLeftMah() ?: policyCapacityMah?.let { it * battery.percent }

    /**
     * Wear applied as a straight multiplier on spendable charge.
     *
     * A pack at 70% of its design capacity does not merely hold less — the charge it does
     * hold comes out under a sagging voltage, so a sustained load gets less work done per mAh
     * than the counter implies. Derating the budget by the fade is the crude, defensible
     * version of that. Unknown fade derates nothing.
     */
    private fun fadeDerate(battery: BatteryState): Double = battery.capacityFade ?: 1.0

    private fun allow(
        budget: SlmBudget,
        available: Double?,
        cost: Double,
        reason: String,
        escalated: Boolean = false,
    ) = SlmVerdict(true, budget, SlmDenial.NONE, reason, available, cost, escalated)

    private fun deny(
        budget: SlmBudget,
        denial: SlmDenial,
        available: Double?,
        cost: Double,
        reason: String,
    ) = SlmVerdict(false, budget, denial, reason, available, cost)

    private fun fmt(pattern: String, vararg args: Any) = String.format(Locale.ROOT, pattern, *args)

    companion object {
        /** Below this fraction of design capacity a pack is treated as worn. */
        const val WORN_PACK_FADE = 0.80
    }
}
