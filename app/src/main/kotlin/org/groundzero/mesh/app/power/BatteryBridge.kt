package org.groundzero.mesh.app.power

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.io.File
import org.groundzero.mesh.power.BatteryHealth
import org.groundzero.mesh.power.BatteryState

/**
 * Reads what this device will actually tell us about its battery, and nothing more.
 *
 * The gate that consumes this ([org.groundzero.mesh.power.SlmPowerGate]) is the one place in
 * the app that decides to spend a casualty's remaining charge, so the rule here is stricter
 * than elsewhere: **a field this device does not report stays null.** No assumed pack size,
 * no assumed health, no "most phones are about 4000 mAh". The gate has defined, weaker
 * behaviour when it knows less, and weaker-but-true beats confident-and-invented.
 *
 * ### What is reliable, and what is not
 *
 * - `EXTRA_LEVEL / EXTRA_SCALE` — every device. This is the only field that is always there.
 * - `BATTERY_PROPERTY_CHARGE_COUNTER` — a large minority of devices return
 *   [Integer.MIN_VALUE] or 0 here. Both are treated as "not reported".
 * - `EXTRA_HEALTH` — reports faults, never wear. A pack down to 70% of its design capacity
 *   reads `GOOD` for its whole life, which is why [readDesignCapacityMah] exists.
 * - `charge_full_design` in sysfs — world-readable on most Android kernels, absent or
 *   permission-denied on some. Read once, best effort, never fatal.
 */
class BatteryBridge(context: Context) {

    private val appContext = context.applicationContext

    private val batteryManager =
        appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    /**
     * Read once and cached: design capacity is a property of the hardware, and re-reading
     * sysfs on every sensing tick to learn the same constant is the kind of thing that shows
     * up on a battery report.
     */
    private val designCapacityMah: Double? by lazy { readDesignCapacityMah() }

    /**
     * A snapshot, right now.
     *
     * A sticky broadcast — [Context.registerReceiver] with a null receiver — is the documented
     * way to read the current battery intent without registering anything, so this costs no
     * listener and can be called from a sensing tick.
     */
    fun read(): BatteryState {
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val percent = readPercent(intent)
        val remainingMah = readChargeCounterMah()

        return BatteryState(
            percent = percent,
            charging = readCharging(intent),
            health = mapHealth(intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1),
            remainingMah = remainingMah,
            fullCapacityMah = BatteryState.deriveFullCapacity(remainingMah, percent),
            designCapacityMah = designCapacityMah,
            temperatureC = readTemperatureC(intent),
            powerSaveMode = runCatching { powerManager.isPowerSaveMode }.getOrDefault(false),
            thermalSeverity = readThermalSeverity(),
        )
    }

    /**
     * `EXTRA_LEVEL / EXTRA_SCALE` first, `BATTERY_PROPERTY_CAPACITY` second.
     *
     * That order looks backwards — the property is the newer API — but the property returns
     * an int percentage that some vendors round or cache, while level/scale is the value the
     * platform itself renders in the status bar. When they disagree, the status bar is what
     * the person holding the phone believes, and a gate that refuses at "8%" while the phone
     * shows 11% is a gate nobody trusts.
     */
    private fun readPercent(intent: Intent?): Double {
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) return (level.toDouble() / scale).coerceIn(0.0, 1.0)

        val property = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrDefault(-1)
        if (property in 0..100) return property / 100.0

        // Nothing answered. Report full rather than empty: an unreadable battery must not
        // silently become a permanent denial of every optional feature. The gate's other
        // guards — thermal, health, cooldown — still apply.
        Log.w(TAG, "no battery level from either API — assuming full so the gate falls back to its other guards")
        return 1.0
    }

    private fun readCharging(intent: Intent?): Boolean {
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        if (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) {
            return true
        }
        // Some devices leave EXTRA_STATUS at UNKNOWN while still reporting a plug.
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return plugged != 0
    }

    /**
     * `BATTERY_PROPERTY_CHARGE_COUNTER` is documented in microampere-hours.
     *
     * Devices that do not implement it return [Integer.MIN_VALUE]; some return 0. Neither is
     * a measurement, and both become null rather than "this phone has no charge left", which
     * is what a naive conversion would put in front of the gate.
     */
    private fun readChargeCounterMah(): Double? {
        val microAmpHours = runCatching {
            batteryManager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        }.getOrNull() ?: return null
        if (microAmpHours <= 0L || microAmpHours == Long.MIN_VALUE || microAmpHours == Int.MIN_VALUE.toLong()) {
            return null
        }
        return microAmpHours / 1000.0
    }

    /** `EXTRA_TEMPERATURE` is tenths of a degree Celsius. */
    private fun readTemperatureC(intent: Intent?): Double? {
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (tenths == Int.MIN_VALUE) return null
        val celsius = tenths / 10.0
        // A plausibility band, not a clamp: -40..100 C covers every real reading, and a
        // device reporting 0 because it reports nothing would otherwise read as freezing.
        return if (celsius in -40.0..100.0 && tenths != 0) celsius else null
    }

    private fun readThermalSeverity(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching { powerManager.currentThermalStatus }.getOrNull()
    }

    private fun mapHealth(raw: Int): BatteryHealth = when (raw) {
        BatteryManager.BATTERY_HEALTH_GOOD -> BatteryHealth.GOOD
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryHealth.OVERHEAT
        BatteryManager.BATTERY_HEALTH_COLD -> BatteryHealth.COLD
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryHealth.OVER_VOLTAGE
        BatteryManager.BATTERY_HEALTH_DEAD -> BatteryHealth.DEAD
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> BatteryHealth.FAILURE
        else -> BatteryHealth.UNKNOWN
    }

    /**
     * Design capacity from sysfs, in mAh, or null.
     *
     * There is no public Android API for this. `charge_full_design` is microampere-hours and
     * `energy_full_design` is microwatt-hours; the second is converted at a nominal 3.85 V,
     * which is an approximation and is why the energy path is tried second.
     *
     * Everything about this is best-effort. It is used for exactly one thing — the wear
     * figure in [BatteryState.capacityFade] — and the gate has defined behaviour when it is
     * null, so a device that refuses the read loses a refinement, not a feature.
     */
    private fun readDesignCapacityMah(): Double? {
        for (path in CHARGE_FULL_DESIGN_PATHS) {
            val value = readLong(path) ?: continue
            // Kernels are inconsistent: most report uAh, a few report mAh already.
            val mah = if (value > 100_000L) value / 1000.0 else value.toDouble()
            if (mah in PLAUSIBLE_CAPACITY_MAH) {
                Log.i(TAG, "design capacity ${mah.toInt()} mAh from $path")
                return mah
            }
        }
        for (path in ENERGY_FULL_DESIGN_PATHS) {
            val microWattHours = readLong(path) ?: continue
            val mah = microWattHours / 1000.0 / NOMINAL_PACK_VOLTS
            if (mah in PLAUSIBLE_CAPACITY_MAH) {
                Log.i(TAG, "design capacity ~${mah.toInt()} mAh from $path at ${NOMINAL_PACK_VOLTS} V nominal")
                return mah
            }
        }
        Log.i(TAG, "no design capacity on this device — battery wear will read as unknown")
        return null
    }

    private fun readLong(path: String): Long? = runCatching {
        val file = File(path)
        if (!file.canRead()) return null
        file.readText().trim().toLongOrNull()
    }.getOrNull()

    companion object {
        private const val TAG = "BatteryBridge"

        /** Li-ion nominal, for the microwatt-hour fallback only. */
        private const val NOMINAL_PACK_VOLTS = 3.85

        /** Anything outside this is a unit mistake, not a phone battery. */
        private val PLAUSIBLE_CAPACITY_MAH = 500.0..30_000.0

        private val CHARGE_FULL_DESIGN_PATHS = listOf(
            "/sys/class/power_supply/battery/charge_full_design",
            "/sys/class/power_supply/bms/charge_full_design",
            "/sys/class/power_supply/main/charge_full_design",
        )

        private val ENERGY_FULL_DESIGN_PATHS = listOf(
            "/sys/class/power_supply/battery/energy_full_design",
            "/sys/class/power_supply/bms/energy_full_design",
        )
    }
}
