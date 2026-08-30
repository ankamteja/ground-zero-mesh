package org.groundzero.mesh.agent

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * What one camera frame, and the difference from the last one, say about the scene.
 *
 * Sibling of [AudioFeatures], with the same contract and for the same reasons: it takes a
 * raw buffer, returns a handful of `0..1` confidences, and keeps nothing. Raw pixels never
 * leave this function, are never copied anywhere, and cannot reach the wire — the envelope
 * carries a token, not an image, exactly as it does for audio.
 *
 * ### Luma only
 *
 * Every measure below is computed from the Y plane of a YUV frame. That is not a shortcut,
 * it is the whole design: the Y plane arrives from `ImageAnalysis` already separated, needs
 * no colour conversion, is a third of the data, and none of the four things this looks for
 * is a colour question. It also removes the temptation to claim "fire detected" from an
 * orange histogram, which is the kind of thing that reads brilliantly in a demo and puts a
 * rescue team on a street lamp.
 *
 * ### What it deliberately does not do
 *
 * No object detection, no classifier, no model. There is no labelled dataset of what a phone
 * sees while its owner is trapped, so a trained detector here would be a confident guess
 * dressed as a measurement. Four physical statistics with thresholds a responder can be
 * walked through are worth more than an unvalidated network, and they compose with the
 * deterministic score the same way the audio channels do.
 */
object VisionFeatures {

    /**
     * Analyse one luma plane against the previous one.
     *
     * @param luma Y-plane bytes, unsigned `0..255` in a signed [ByteArray] as Android
     *   delivers them.
     * @param width row length in pixels. May be less than `rowStride`; see [rowStride].
     * @param height number of rows.
     * @param rowStride bytes per row in [luma]. `ImageAnalysis` pads rows on most devices, and
     *   reading past the row is what turns a bright scene into a diagonal smear.
     * @param previous the last frame's downsampled luma, from [VisionObservation.thumbnail],
     *   or null for the first frame — in which case motion asserts nothing rather than
     *   asserting everything.
     */
    fun analyse(
        luma: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int = width,
        previous: IntArray? = null,
    ): VisionObservation {
        require(width > 0 && height > 0) { "a frame needs positive dimensions, got ${width}x$height" }
        require(rowStride >= width) { "rowStride $rowStride cannot be less than width $width" }
        if (luma.size < rowStride * (height - 1) + width) return VisionObservation.BLIND

        val thumbnail = downsample(luma, width, height, rowStride)

        var sum = 0.0
        var sumSquares = 0.0
        for (value in thumbnail) {
            sum += value
            sumSquares += value.toDouble() * value
        }
        val n = thumbnail.size.toDouble()
        val mean = sum / n
        // Population variance, clamped at zero: the algebraic form can go slightly negative
        // on a perfectly flat frame through floating-point cancellation, and sqrt of that is
        // NaN — which would propagate into the score as a feature that fails every range
        // check downstream.
        val variance = max(0.0, sumSquares / n - mean * mean)
        val contrast = sqrt(variance)

        // Local texture: the mean absolute difference between horizontally adjacent cells.
        // A lens against a surface has almost none; a real scene, however dim, has some.
        var edgeSum = 0.0
        var edgeCount = 0
        for (row in 0 until THUMB_H) {
            for (col in 1 until THUMB_W) {
                val i = row * THUMB_W + col
                edgeSum += abs(thumbnail[i] - thumbnail[i - 1]).toDouble()
                edgeCount++
            }
        }
        val texture = if (edgeCount == 0) 0.0 else edgeSum / edgeCount

        // Motion is measured *after* removing the frame-to-frame change in mean brightness,
        // and that subtraction is the whole difference between two channels that would
        // otherwise be the same number. A light switching on changes every cell by roughly
        // the same amount: that is flicker, and a naive absolute difference would report it
        // as violent motion. What is left after the global shift is taken out is the part of
        // the frame that actually moved.
        val hasPrevious = previous != null && previous.size == thumbnail.size
        val previousMean = if (!hasPrevious) 0.0 else {
            var total = 0.0
            for (value in previous!!) total += value
            total / n
        }
        val meanShift = if (hasPrevious) mean - previousMean else 0.0

        val motion = if (!hasPrevious) {
            // No previous frame is not "no motion". It is no claim, and the caller sees that
            // as a zero it must not read as evidence of stillness — SensoryWindow's maxima
            // treat an absent channel and a quiet one identically, which is correct here.
            0.0
        } else {
            var delta = 0.0
            for (i in thumbnail.indices) delta += abs((thumbnail[i] - previous!![i]) - meanShift)
            norm(delta / n, MOTION_FLOOR, MOTION_CEILING)
        }

        // Occluded: dark *and* featureless. Darkness alone is a pocket at night, which the
        // ambient light sensor already reports; what distinguishes a lens pressed against
        // rubble is that there is nothing in the frame to see either.
        val darkness = norm(DARK_CEILING - mean, 0.0, DARK_CEILING)
        val featureless = 1.0 - norm(texture, TEXTURE_FLOOR, TEXTURE_CEILING)
        val occluded = clamp(darkness * featureless)

        // Haze: bright and flat. Smoke and airborne dust lift the floor of the histogram and
        // crush its spread, which is the opposite of a dark scene and reads nothing like one.
        val bright = norm(mean, HAZE_MEAN_FLOOR, HAZE_MEAN_CEILING)
        val flat = 1.0 - norm(contrast, HAZE_CONTRAST_FLOOR, HAZE_CONTRAST_CEILING)
        val haze = clamp(bright * flat)

        // Flicker: brightness swinging frame to frame while the scene itself is not moving
        // much. Fire, an arcing cable, a failing light. Requires a previous frame; without
        // one it asserts nothing.
        val flicker = if (!hasPrevious) {
            0.0
        } else {
            clamp(norm(abs(meanShift), FLICKER_FLOOR, FLICKER_CEILING) * (1.0 - min(1.0, motion)))
        }

        return VisionObservation(
            occluded = occluded,
            motion = motion,
            haze = haze,
            flicker = flicker,
            meanLuma = mean / 255.0,
            contrast = contrast / 128.0,
            thumbnail = thumbnail,
        )
    }

    /**
     * Box-average the frame down to [THUMB_W] x [THUMB_H].
     *
     * Averaging rather than nearest-neighbour sampling, because every measure above is a
     * statistic and point-sampling a 1080p frame down to 24x18 would make all of them a
     * function of sensor noise in 432 unlucky pixels. The thumbnail is also what is kept
     * between frames — 432 ints, which is the entire memory this class holds.
     */
    private fun downsample(luma: ByteArray, width: Int, height: Int, rowStride: Int): IntArray {
        val out = IntArray(THUMB_W * THUMB_H)
        for (ty in 0 until THUMB_H) {
            val y0 = ty * height / THUMB_H
            val y1 = max(y0 + 1, (ty + 1) * height / THUMB_H)
            for (tx in 0 until THUMB_W) {
                val x0 = tx * width / THUMB_W
                val x1 = max(x0 + 1, (tx + 1) * width / THUMB_W)
                var total = 0
                var count = 0
                for (y in y0 until y1) {
                    val base = y * rowStride
                    for (x in x0 until x1) {
                        total += luma[base + x].toInt() and 0xFF
                        count++
                    }
                }
                out[ty * THUMB_W + tx] = if (count == 0) 0 else total / count
            }
        }
        return out
    }

    private fun norm(value: Double, floor: Double, ceiling: Double): Double =
        clamp((value - floor) / (ceiling - floor))

    private fun clamp(value: Double): Double = when {
        value.isNaN() -> 0.0
        value < 0.0 -> 0.0
        value > 1.0 -> 1.0
        else -> value
    }

    /** 24x18 keeps the aspect roughly 4:3 and the whole frame history at 432 ints. */
    const val THUMB_W = 24
    const val THUMB_H = 18

    /** Mean luma at or below which a frame counts as fully dark. */
    private const val DARK_CEILING = 40.0

    /** Adjacent-cell difference: below the floor is featureless, above the ceiling is a scene. */
    private const val TEXTURE_FLOOR = 2.0
    private const val TEXTURE_CEILING = 18.0

    /** Mean absolute inter-frame change per cell. */
    private const val MOTION_FLOOR = 2.0
    private const val MOTION_CEILING = 30.0

    private const val HAZE_MEAN_FLOOR = 90.0
    private const val HAZE_MEAN_CEILING = 200.0
    private const val HAZE_CONTRAST_FLOOR = 8.0
    private const val HAZE_CONTRAST_CEILING = 45.0

    /** Frame-to-frame swing in mean brightness. */
    private const val FLICKER_FLOOR = 6.0
    private const val FLICKER_CEILING = 40.0
}

/**
 * One frame's reading, normalised to `0..1`, plus the thumbnail the next frame needs.
 *
 * [thumbnail] is the only state the vision channel carries between frames, and it is 432
 * integers. That is a deliberate ceiling: anything that needed a real frame buffer retained
 * between calls would be a place a raw image could accumulate, and the rule here is the same
 * one [AudioFeatures] holds — the sensor's raw output does not outlive the function that
 * read it.
 */
data class VisionObservation(
    /** Dark *and* featureless: a lens against a surface, or a phone buried. */
    val occluded: Double,
    /** How much changed since the last frame. */
    val motion: Double,
    /** Bright and low-contrast: smoke, dust, steam. */
    val haze: Double,
    /** Brightness swinging while the scene is still: fire, an arcing cable, a failing light. */
    val flicker: Double,
    val meanLuma: Double,
    val contrast: Double,
    val thumbnail: IntArray? = null,
) {
    init {
        listOf(occluded, motion, haze, flicker).forEach {
            require(it in 0.0..1.0) { "vision confidences must be 0..1, got $it" }
        }
    }

    /** The strongest of the four — what a max fusion would select. */
    val strongestChannel: Double get() = maxOf(occluded, motion, haze, flicker)

    // A data class holding an array needs both of these written out: the generated versions
    // compare and hash the array by identity, so two identical observations would differ.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VisionObservation) return false
        return occluded == other.occluded && motion == other.motion && haze == other.haze &&
            flicker == other.flicker && meanLuma == other.meanLuma && contrast == other.contrast &&
            (thumbnail?.contentEquals(other.thumbnail ?: IntArray(0)) ?: (other.thumbnail == null))
    }

    override fun hashCode(): Int {
        var result = occluded.hashCode()
        result = 31 * result + motion.hashCode()
        result = 31 * result + haze.hashCode()
        result = 31 * result + flicker.hashCode()
        result = 31 * result + (thumbnail?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        /** No camera, no permission, or an unreadable frame. Asserts nothing about the world. */
        val BLIND = VisionObservation(0.0, 0.0, 0.0, 0.0, meanLuma = 0.0, contrast = 0.0)
    }
}
