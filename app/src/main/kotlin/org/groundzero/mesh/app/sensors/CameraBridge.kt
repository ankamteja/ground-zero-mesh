package org.groundzero.mesh.app.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.groundzero.mesh.agent.VisionFeatures
import org.groundzero.mesh.agent.VisionObservation

/**
 * The camera half of L1's perception, plus the evidence recorder.
 *
 * Sibling of [AudioBridge] and [GpsBridge], with the same contract: it degrades a report
 * rather than blocking one, it does nothing at all without its permission, and what escapes
 * it is confidences and a token, never pixels.
 *
 * ### Why the camera is not always on, when the microphone is
 *
 * A microphone costs a few milliamps and hears through a pocket. A camera costs a couple of
 * hundred milliamps, needs the ISP and an encoder awake, and inside a pocket sees exactly one
 * thing, which is nothing. Running it continuously would be the largest battery line item in
 * the app by a wide margin, spent almost entirely on frames of black cloth.
 *
 * So this bridge is a **burst**: [captureBurst] opens the camera, takes
 * [BURST_FRAMES] frames roughly [BURST_FRAME_GAP_MS] apart, unbinds, and returns the
 * strongest reading it saw. That is on the order of two seconds of camera per SOS instead of
 * hours, and it is the difference between a feature and a battery bug. The burst is triggered
 * when a sensory window opens, which is exactly when a picture of the scene is worth anything.
 *
 * ### Recording is a separate, explicit act
 *
 * [startRecording] writes an MP4 to app-private storage. Nothing sends it anywhere: the
 * envelope has 223 bytes and no video path, by design. It exists so a responder who reaches
 * the phone has the footage, and so a victim can leave one. It is started by a person, never
 * automatically, and it is capped at [MAX_RECORDING_SECONDS].
 *
 * **Not verified on hardware.** Correct by inspection against the CameraX API; this
 * environment has no device to bind a camera on. Same caveat [AudioBridge] carries.
 */
class CameraBridge(
    context: Context,
    /**
     * Whether the battery currently permits opening the camera at all.
     *
     * Supplied rather than decided here for the same reason [org.groundzero.mesh.slm.LocalLlamaEngine]
     * does not consult the battery itself: one power policy, in one place, that someone can
     * find. Defaults to permitting, so a caller that does not care is not silently gated.
     */
    private val powerAllows: () -> Boolean = { true },
) {

    private val appContext = context.applicationContext

    /** One thread for frame analysis. CameraX requires an executor and must not get the main one. */
    private val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mesh-vision").apply { isDaemon = true }
    }

    private val bursting = AtomicBoolean(false)

    @Volatile private var provider: ProcessCameraProvider? = null
    @Volatile private var recording: Recording? = null

    /**
     * The strongest reading of the last burst, or [VisionObservation.BLIND].
     *
     * Pulled by [SensorBridge] on its own tick, exactly like [AudioBridge.latest], so there
     * stays one writer into the agent.
     */
    @Volatile
    var latest: VisionObservation = VisionObservation.BLIND
        private set

    fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.CAMERA,
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * Open the camera briefly, analyse a handful of frames, and close it.
     *
     * Returns immediately; [latest] is updated when the burst finishes. A burst already in
     * flight, a missing permission, or a battery the policy has closed the camera on all
     * result in no-ops rather than exceptions — every one of them is an ordinary state on a
     * phone in a disaster, not an error.
     */
    @SuppressLint("MissingPermission") // gated by hasPermission() below
    fun captureBurst(owner: LifecycleOwner, onDone: (VisionObservation) -> Unit = {}) {
        if (!hasPermission()) {
            Log.i(TAG, "no camera permission — vision channels stay zero")
            return
        }
        if (!powerAllows()) {
            Log.i(TAG, "battery policy says no camera right now — vision channels stay zero")
            return
        }
        if (!bursting.compareAndSet(false, true)) return

        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            val cameraProvider = runCatching { future.get() }.getOrNull()
            if (cameraProvider == null) {
                Log.w(TAG, "no camera provider on this device — vision channels stay zero")
                bursting.set(false)
                return@addListener
            }
            provider = cameraProvider

            val analysis = ImageAnalysis.Builder()
                // The classifier works on a 24x18 thumbnail, so a 640x480 stream is already
                // far more than it needs, and the smaller stream is the cheaper one to keep
                // the ISP awake for.
                .setTargetResolution(android.util.Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            var frames = 0
            var strongest = VisionObservation.BLIND
            var previous: IntArray? = null
            var lastAt = 0L

            analysis.setAnalyzer(analysisExecutor) { image ->
                try {
                    val now = System.currentTimeMillis()
                    // KEEP_ONLY_LATEST still delivers at the stream rate. Sampling here rather
                    // than analysing every frame is what makes "motion since the last frame"
                    // mean something on a human timescale instead of 33 ms of camera shake.
                    if (now - lastAt >= BURST_FRAME_GAP_MS) {
                        lastAt = now
                        val observation = analyse(image, previous)
                        previous = observation.thumbnail
                        if (observation.strongestChannel >= strongest.strongestChannel) {
                            strongest = observation
                        }
                        frames++
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "frame analysis failed — treating as blind", e)
                } finally {
                    image.close()
                    if (frames >= BURST_FRAMES) finishBurst(cameraProvider, strongest, onDone)
                }
            }

            runCatching {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            }.onFailure {
                Log.w(TAG, "could not bind the camera — vision channels stay zero", it)
                finishBurst(cameraProvider, VisionObservation.BLIND, onDone)
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    private fun finishBurst(
        cameraProvider: ProcessCameraProvider,
        result: VisionObservation,
        onDone: (VisionObservation) -> Unit,
    ) {
        if (!bursting.compareAndSet(true, false)) return
        latest = result
        ContextCompat.getMainExecutor(appContext).execute {
            // Only the analysis use case is unbound: a recording in flight must survive a
            // burst, or pressing SOS would silently stop the video someone started.
            runCatching { if (recording == null) cameraProvider.unbindAll() }
            onDone(result)
        }
    }

    /**
     * One [ImageProxy] to a [VisionObservation].
     *
     * Plane 0 of a `YUV_420_888` image is luma, and it is the only plane read. The buffer is
     * copied into a `ByteArray` because it is a direct `ByteBuffer` owned by the camera that
     * is recycled the moment [ImageProxy.close] runs — and the copy dies with this function.
     */
    private fun analyse(image: ImageProxy, previous: IntArray?): VisionObservation {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return VisionFeatures.analyse(
            luma = bytes,
            width = image.width,
            height = image.height,
            // Not image.width. Almost every device pads rows, and reading the frame as if it
            // did not is what turns a flat scene into a diagonal gradient — texture that is
            // not there, on a channel that claims to detect entrapment.
            rowStride = plane.rowStride,
            previous = previous,
        )
    }

    /**
     * Record video to app-private storage until [stopRecording] or [MAX_RECORDING_SECONDS].
     *
     * @return the file being written, or null if recording could not start.
     */
    @SuppressLint("MissingPermission")
    fun startRecording(owner: LifecycleOwner, withAudio: Boolean = true): File? {
        if (!hasPermission()) return null
        if (recording != null) return null

        val dir = File(appContext.filesDir, RECORDING_DIR).apply { mkdirs() }
        val target = File(dir, "incident-${System.currentTimeMillis()}.mp4")

        val recorder = Recorder.Builder()
            // SD, not the sensor's maximum. A minute of 4K is hundreds of megabytes and
            // minutes of encoder time on a phone that may have neither to spare, and nothing
            // downstream reads a single pixel of it.
            .setQualitySelector(QualitySelector.from(Quality.SD))
            .build()
        val videoCapture = VideoCapture.withOutput(recorder)

        val future = ProcessCameraProvider.getInstance(appContext)
        val cameraProvider = runCatching { future.get() }.getOrNull() ?: return null

        return try {
            cameraProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, videoCapture)
            var pending = recorder.prepareRecording(appContext, FileOutputOptions.Builder(target).build())
            if (withAudio && AudioPermission.granted(appContext)) {
                pending = pending.withAudioEnabled()
            }
            recording = pending.start(ContextCompat.getMainExecutor(appContext)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    recording = null
                    if (event.hasError()) {
                        Log.w(TAG, "recording ended with error ${event.error}")
                    } else {
                        Log.i(TAG, "recorded ${target.name} (${target.length() / 1024} KB)")
                    }
                }
            }
            target
        } catch (e: Exception) {
            Log.w(TAG, "could not start recording", e)
            recording = null
            null
        }
    }

    fun stopRecording() {
        recording?.stop()
        recording = null
    }

    val isRecording: Boolean get() = recording != null

    /** Everything this bridge has recorded, newest first. */
    fun recordings(): List<File> =
        File(appContext.filesDir, RECORDING_DIR).listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    fun stop() {
        stopRecording()
        provider?.let { cameraProvider ->
            ContextCompat.getMainExecutor(appContext).execute { runCatching { cameraProvider.unbindAll() } }
        }
        latest = VisionObservation.BLIND
    }

    /** Kept out of [CameraBridge] so the audio permission check has exactly one owner. */
    private object AudioPermission {
        fun granted(context: Context) = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "CameraBridge"

        /** Frames analysed per burst. Enough for motion and flicker, which both need two. */
        const val BURST_FRAMES = 8

        /** Roughly 250 ms apart, so a burst is about two seconds of camera. */
        const val BURST_FRAME_GAP_MS = 250L

        const val MAX_RECORDING_SECONDS = 60

        private const val RECORDING_DIR = "incidents"
    }
}
