package org.groundzero.mesh.app.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.groundzero.mesh.agent.AudioObservation
import org.groundzero.mesh.agent.NodeAgent
import org.groundzero.mesh.agent.SensoryWindow
import org.groundzero.mesh.agent.SlmFeatureVector
import org.groundzero.mesh.agent.VisionObservation
import org.groundzero.mesh.app.mesh.MeshStack

/**
 * L1's eyes and ears on the device: accelerometer, ambient light and microphone into the
 * agent.
 *
 * Without this the danger score only moves when someone presses the button, which makes the
 * whole sensing half of the design decorative. With it a phone that is dropped, buried or
 * shaken raises its own score with nobody touching it.
 *
 * ### Two cadences, and why the window has its own
 *
 * The sensing ticker runs every [SENSE_INTERVAL_MS] and feeds `senseVector`. Separately, from
 * the moment an SOS opens a sensory window, the bridge accumulates the **strongest** reading
 * seen on each channel and hands that to the agent as Stage 3 at [COMPLETE_AFTER_MS] — before
 * [NodeAgent.SENSORY_WINDOW_MS] closes it. Maxima, not averages: a phone that was underwater
 * for four seconds of a thirty-second window was underwater, and averaging that away is how a
 * casualty gets scored as calm.
 *
 * ### Where the audio comes from
 *
 * [audio] is pulled, not pushed: [AudioBridge] keeps its own analysis current on its own
 * thread and this tick reads whatever is latest. That keeps a single writer to the agent and
 * means a stalled microphone costs a stale reading rather than a stalled sensing loop. The
 * default supplier reports [AudioObservation.SILENT] forever, which is exactly what a phone
 * with no microphone permission should contribute: nothing, rather than a fabricated zero
 * dressed up as a measurement.
 *
 * Sensors are read on the main looper via [Handler], matching the rest of the app's
 * threading, and `MeshStack` serialises the agent calls anyway.
 */
class SensorBridge(
    context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val audio: () -> AudioObservation = { AudioObservation.SILENT },
    /**
     * Pulled the same way [audio] is, and for the same reason. The default reports
     * [VisionObservation.BLIND] forever, which is what a phone with no camera permission
     * should contribute: nothing.
     */
    private val vision: () -> VisionObservation = { VisionObservation.BLIND },
    /**
     * Fired once, on the tick a sensory window opens.
     *
     * This is what triggers the camera burst. It is a callback rather than a direct call
     * into [CameraBridge] because the camera needs a `LifecycleOwner` the bridge has no
     * business knowing about, and because a burst is the sort of thing a test must be able
     * to observe without a camera.
     */
    private val onWindowOpened: () -> Unit = {},
) : SensorEventListener {

    private val sensors =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val accelerometer: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val lightSensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_LIGHT)

    @Volatile private var lastX = 0.0
    @Volatile private var lastY = 0.0
    @Volatile private var lastZ = SensorNormalisation.GRAVITY

    /** Null until the device reports light; a phone with no light sensor never fakes one. */
    @Volatile private var lastLux: Double? = null

    @Volatile private var running = false

    /** Strongest reading per channel since the current sensory window opened. */
    private var windowPeak: SensoryWindow? = null
    private var windowOpenedAtMs: Long = 0L

    private val tick = object : Runnable {
        override fun run() {
            sample()
            handler.postDelayed(this, SENSE_INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        accelerometer?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        lightSensor?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        if (accelerometer == null) Log.w(TAG, "no accelerometer — IMU channels stay zero")
        handler.postDelayed(tick, SENSE_INTERVAL_MS)
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(tick)
        sensors.unregisterListener(this)
        windowPeak = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                lastX = event.values[0].toDouble()
                lastY = event.values[1].toDouble()
                lastZ = event.values[2].toDouble()
            }
            Sensor.TYPE_LIGHT -> lastLux = event.values[0].toDouble()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** One sensing tick. Visible for tests to drive without a device. */
    internal fun sample(nowMs: Long = System.currentTimeMillis()) {
        val reading = read()
        MeshStack.senseVector(
            SlmFeatureVector.from(reading.window),
            accelMagnitude = reading.shock,
        )
        trackWindow(reading.window, nowMs)
    }

    private fun read(): Reading {
        val magnitude = SensorNormalisation.magnitude(lastX, lastY, lastZ)
        val heard = audio()
        val seen = vision()
        return Reading(
            window = SensoryWindow(
                audioWater = heard.water,
                audioVoice = heard.voice,
                audioStructural = heard.structural,
                visionOccluded = seen.occluded,
                visionHaze = seen.haze,
                visionFlicker = seen.flicker,
                visionMotion = seen.motion,
                imuShock = SensorNormalisation.shock(magnitude),
                imuPinned = SensorNormalisation.pinned(lastX, lastY, lastZ),
                // No light sensor means no claim about darkness: 0.5 is the neutral the
                // core's default uses, and enclosure needs >= 0.8 darkness to count at all.
                ambientLight = lastLux?.let { SensorNormalisation.ambientLight(it) } ?: 0.5,
            ),
            shock = SensorNormalisation.shock(magnitude),
        )
    }

    /**
     * Accumulate the window's peaks and close it out as Stage 3 when it is time.
     *
     * The agent rejects a window handed over after [NodeAgent.SENSORY_WINDOW_MS], so this
     * fires deliberately early.
     */
    private fun trackWindow(reading: SensoryWindow, nowMs: Long) {
        if (!MeshStack.sensoryWindowOpen()) {
            windowPeak = null
            return
        }
        val peak = windowPeak
        if (peak == null) {
            windowPeak = reading
            windowOpenedAtMs = nowMs
            // The one moment a picture of the scene is worth the battery it costs. Fired
            // here rather than on every tick so the camera runs for about two seconds per
            // incident instead of continuously.
            onWindowOpened()
            return
        }
        windowPeak = SensoryWindow(
            audioWater = maxOf(peak.audioWater, reading.audioWater),
            audioVoice = maxOf(peak.audioVoice, reading.audioVoice),
            audioStructural = maxOf(peak.audioStructural, reading.audioStructural),
            imuPinned = maxOf(peak.imuPinned, reading.imuPinned),
            imuShock = maxOf(peak.imuShock, reading.imuShock),
            visionOccluded = maxOf(peak.visionOccluded, reading.visionOccluded),
            visionHaze = maxOf(peak.visionHaze, reading.visionHaze),
            visionFlicker = maxOf(peak.visionFlicker, reading.visionFlicker),
            visionMotion = maxOf(peak.visionMotion, reading.visionMotion),
            // Darkest moment, not the brightest: a phone briefly lit by a torch was still
            // buried the rest of the time.
            ambientLight = minOf(peak.ambientLight, reading.ambientLight),
        )

        if (nowMs - windowOpenedAtMs >= COMPLETE_AFTER_MS) {
            MeshStack.completeSensoryWindow(windowPeak!!)
            windowPeak = null
        }
    }

    private class Reading(val window: SensoryWindow, val shock: Double)

    companion object {
        private const val TAG = "SensorBridge"

        /** Fast enough to catch a collapse, slow enough not to be the battery story. */
        const val SENSE_INTERVAL_MS = 1_500L

        /** Comfortably inside [NodeAgent.SENSORY_WINDOW_MS] (30 s). */
        const val COMPLETE_AFTER_MS = 25_000L
    }
}
