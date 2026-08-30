package org.groundzero.mesh.power

/**
 * What the platform says about the battery, normalised and nullable where it is unknown.
 *
 * Every field a phone might not report is nullable, and nothing here substitutes a plausible
 * number for a missing one. That rule matters more here than almost anywhere else in the
 * system: this is the input to the one decision that spends a casualty's remaining battery,
 * and a fabricated capacity would spend it against a measurement nobody took.
 *
 * @param percent charge remaining, `0..1`. The one field every Android device reports.
 * @param charging true when on mains, USB or wireless. Not "battery full".
 * @param health what the platform's own battery health enum says, mapped by [BatteryHealth].
 * @param remainingMah charge left in mAh, from `BATTERY_PROPERTY_CHARGE_COUNTER`. Null on a
 *   device that does not implement the property — a large minority of them.
 * @param fullCapacityMah what a full charge holds *today*, in mAh. Null unless it could be
 *   measured or derived; see [deriveFullCapacity].
 * @param designCapacityMah what a full charge held when the phone was new. Null unless the
 *   platform exposed it. Only ever used to compute fade against [fullCapacityMah].
 * @param temperatureC battery temperature. Null if unreported.
 * @param powerSaveMode the user has asked the system to conserve. Treated as an instruction,
 *   not a hint.
 * @param thermalSeverity `0..6` from `PowerManager.getCurrentThermalStatus`, or null below
 *   API 29. Higher is hotter; see [PowerPolicy.THERMAL_DENY_AT].
 */
data class BatteryState(
    val percent: Double,
    val charging: Boolean,
    val health: BatteryHealth = BatteryHealth.UNKNOWN,
    val remainingMah: Double? = null,
    val fullCapacityMah: Double? = null,
    val designCapacityMah: Double? = null,
    val temperatureC: Double? = null,
    val powerSaveMode: Boolean = false,
    val thermalSeverity: Int? = null,
) {
    init {
        require(percent.isFinite()) { "battery percent is not finite: $percent" }
        require(percent in 0.0..1.0) { "battery percent must be 0..1, got $percent — is this 0..100?" }
        remainingMah?.let { require(it.isFinite() && it >= 0.0) { "remainingMah must be finite and >= 0, got $it" } }
        fullCapacityMah?.let { require(it.isFinite() && it > 0.0) { "fullCapacityMah must be finite and > 0, got $it" } }
        designCapacityMah?.let { require(it.isFinite() && it > 0.0) { "designCapacityMah must be finite and > 0, got $it" } }
        temperatureC?.let { require(it.isFinite()) { "temperatureC is not finite: $it" } }
        thermalSeverity?.let { require(it >= 0) { "thermalSeverity must be >= 0, got $it" } }
    }

    /**
     * How much of the battery's original capacity survives, `0..1`, or null when it cannot be
     * computed from what this device reported.
     *
     * This is the "battery health" a user actually means — an eighteen-month-old phone whose
     * 5000 mAh pack now holds 3900 is at 0.78, and reads `GOOD` on the platform enum the
     * entire time. The enum only ever reports a fault, never wear, so a gate that trusted it
     * alone would believe an exhausted battery was fine right up until it shut down.
     */
    val capacityFade: Double? =
        if (fullCapacityMah != null && designCapacityMah != null && designCapacityMah > 0.0) {
            (fullCapacityMah / designCapacityMah).coerceIn(0.0, 1.0)
        } else {
            null
        }

    /**
     * Best available estimate of the charge left, in mAh, or null if nothing supports one.
     *
     * Preference order is measurement, then arithmetic, then nothing:
     *
     * 1. [remainingMah] as the platform reported it.
     * 2. [percent] against [fullCapacityMah] — today's capacity, so wear is already priced in.
     * 3. null. Deliberately *not* `percent x 4000`: an assumed pack size is a number that
     *    looks like evidence, and [PowerPolicy] has a defined behaviour for not knowing
     *    (see [PowerPolicy.assumedCapacityMah], which the caller must opt into by name).
     */
    fun chargeLeftMah(): Double? = remainingMah ?: fullCapacityMah?.let { it * percent }

    companion object {
        /**
         * Full-charge capacity implied by a charge counter and a level.
         *
         * `charge_counter / percent` is the standard way to get today's capacity out of
         * Android without a vendor API: at 62% holding 2418 mAh, a full charge is ~3900 mAh.
         * It is noisy near empty — dividing by 0.03 multiplies the counter's own error by
         * thirty — so it refuses below [MIN_PERCENT_FOR_DERIVATION] rather than returning a
         * confident wrong answer.
         */
        fun deriveFullCapacity(remainingMah: Double?, percent: Double): Double? {
            if (remainingMah == null || remainingMah <= 0.0) return null
            if (percent < MIN_PERCENT_FOR_DERIVATION) return null
            return remainingMah / percent
        }

        /** Below this the derivation's error is larger than the thing being derived. */
        const val MIN_PERCENT_FOR_DERIVATION = 0.15
    }
}

/**
 * The platform's battery health enum, plus what this system does about each value.
 *
 * [derate] multiplies the usable energy budget. It is not a claim about capacity — that is
 * [BatteryState.capacityFade] — it is a claim about how much of the remaining charge is safe
 * to *plan* on. A battery reporting `OVERHEAT` may well deliver its last 30%, and may equally
 * shut the phone down mid-generation, so the budget it is allowed to spend shrinks.
 */
enum class BatteryHealth(val derate: Double, val fatal: Boolean) {
    GOOD(1.0, fatal = false),

    /** Nothing reported. Assume mostly-fine, but do not plan on the last sixth of it. */
    UNKNOWN(0.85, fatal = false),

    /** Hot batteries deliver less than they claim and are the ones that cut out. */
    OVERHEAT(0.40, fatal = false),

    /** Cold ones under-deliver too, and recover when warm, so this is not fatal. */
    COLD(0.60, fatal = false),

    /** A charging fault, not a discharge fault. The pack still holds what it holds. */
    OVER_VOLTAGE(0.70, fatal = false),

    /** The platform is telling us the pack is gone. Nothing optional runs on it. */
    DEAD(0.0, fatal = true),

    /** Same, with less information about why. Treated identically. */
    FAILURE(0.0, fatal = true),
    ;

    init {
        require(derate in 0.0..1.0)
    }
}
