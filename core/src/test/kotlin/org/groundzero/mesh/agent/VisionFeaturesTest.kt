package org.groundzero.mesh.agent

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [VisionFeatures] against frames whose statistics are known by construction.
 *
 * Same approach as [AudioFeaturesTest], for the same reason: this is the only honest way to
 * test a scene classifier with no camera. Each frame below is built to be exactly one of the
 * things the class claims to recognise, and every test asserts that the *other* channels stay
 * quiet — a detector that answers "smoke" to everything would pass a one-frame suite and put
 * a fire on every board in the mesh.
 */
class VisionFeaturesTest {

    private val w = 64
    private val h = 48

    private fun frame(fill: (x: Int, y: Int) -> Int): ByteArray {
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                out[y * w + x] = fill(x, y).coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun flat(level: Int) = frame { _, _ -> level }

    /** A textured scene: a coarse checkerboard, so contrast and texture are both high. */
    private fun textured(base: Int = 120, swing: Int = 60) =
        frame { x, y -> if (((x / 4) + (y / 4)) % 2 == 0) base + swing else base - swing }

    private fun analyse(bytes: ByteArray, previous: IntArray? = null) =
        VisionFeatures.analyse(bytes, w, h, w, previous)

    @Test
    fun `a dark featureless frame reads as occluded and nothing else`() {
        val dark = analyse(flat(6))
        assertTrue(dark.occluded > 0.8, "occluded was ${dark.occluded}")
        assertEquals(0.0, dark.haze, 1e-9)
        assertEquals(0.0, dark.motion, 1e-9)
        assertEquals(0.0, dark.flicker, 1e-9)
    }

    @Test
    fun `a dark but textured frame is not occluded — that is a night scene, not a buried lens`() {
        val nightScene = analyse(textured(base = 20, swing = 16))
        assertTrue(nightScene.occluded < 0.5, "occluded was ${nightScene.occluded}")
    }

    @Test
    fun `a bright flat frame reads as haze and is not confused with occlusion`() {
        val smoke = analyse(flat(170))
        assertTrue(smoke.haze > 0.7, "haze was ${smoke.haze}")
        assertEquals(0.0, smoke.occluded, 1e-9)
    }

    @Test
    fun `a bright textured scene is neither hazy nor occluded`() {
        val clear = analyse(textured(base = 150, swing = 70))
        assertTrue(clear.haze < 0.3, "haze was ${clear.haze}")
        assertEquals(0.0, clear.occluded, 1e-9)
    }

    @Test
    fun `the first frame asserts no motion rather than total motion`() {
        // No previous frame is "no claim". Reporting 1.0 here would make every camera start
        // look like a collapse.
        val first = analyse(textured())
        assertEquals(0.0, first.motion, 1e-9)
        assertEquals(0.0, first.flicker, 1e-9)
    }

    @Test
    fun `a scene that changed reads as motion`() {
        val before = analyse(textured(base = 120, swing = 60))
        val after = analyse(textured(base = 120, swing = 60).also { shiftRight(it) }, before.thumbnail)
        assertTrue(after.motion > 0.4, "motion was ${after.motion}")
    }

    @Test
    fun `an identical frame reads as no motion`() {
        val before = analyse(textured())
        val after = analyse(textured(), before.thumbnail)
        assertEquals(0.0, after.motion, 1e-9)
    }

    @Test
    fun `brightness swinging on a still scene reads as flicker`() {
        val lit = analyse(flat(60))
        val brighter = analyse(flat(110), lit.thumbnail)
        assertTrue(brighter.flicker > 0.5, "flicker was ${brighter.flicker}")
    }

    @Test
    fun `a scene that moved is not reported as flicker`() {
        // Panning a phone changes the mean too. Flicker has to mean "the light changed",
        // not "the picture changed", or every walk through a corridor is a fire.
        val before = analyse(textured(base = 100, swing = 60))
        val after = analyse(textured(base = 140, swing = 60).also { shiftRight(it) }, before.thumbnail)
        assertTrue(after.motion > after.flicker, "motion ${after.motion} flicker ${after.flicker}")
    }

    @Test
    fun `a padded row stride is honoured rather than smeared`() {
        // ImageAnalysis pads rows on most devices. Reading past the row turns a uniform
        // frame into a diagonal gradient, which reads as texture that is not there.
        val stride = w + 16
        val padded = ByteArray(stride * h)
        for (y in 0 until h) {
            for (x in 0 until w) padded[y * stride + x] = 200.toByte()
            for (x in w until stride) padded[y * stride + x] = 0 // padding, must be ignored
        }
        val observation = VisionFeatures.analyse(padded, w, h, stride)
        assertEquals(200.0 / 255.0, observation.meanLuma, 1e-6)
        assertTrue(observation.haze > 0.5, "haze was ${observation.haze}")
    }

    @Test
    fun `a truncated buffer is reported blind rather than read out of bounds`() {
        val short = ByteArray(10)
        assertEquals(VisionObservation.BLIND, VisionFeatures.analyse(short, w, h, w))
    }

    @Test
    fun `zero dimensions are refused rather than producing a fabricated reading`() {
        assertFailsWith<IllegalArgumentException> { VisionFeatures.analyse(ByteArray(0), 0, 0) }
        assertFailsWith<IllegalArgumentException> { VisionFeatures.analyse(ByteArray(64), 8, 8, rowStride = 4) }
    }

    @Test
    fun `noise alone does not assert any channel strongly`() {
        val random = Random(20260831)
        val noise = frame { _, _ -> 100 + random.nextInt(-40, 40) }
        val observation = analyse(noise)
        assertTrue(observation.strongestChannel < 0.6, "noise asserted ${observation.strongestChannel}")
    }

    @Test
    fun `every channel stays inside zero to one on adversarial input`() {
        val random = Random(7)
        repeat(50) {
            val bytes = ByteArray(w * h) { random.nextInt(256).toByte() }
            val previous = IntArray(VisionFeatures.THUMB_W * VisionFeatures.THUMB_H) { random.nextInt(256) }
            val observation = VisionFeatures.analyse(bytes, w, h, w, previous)
            listOf(observation.occluded, observation.motion, observation.haze, observation.flicker)
                .forEach { assertTrue(it in 0.0..1.0, "channel out of range: $it") }
        }
    }

    @Test
    fun `the thumbnail is the only state carried between frames`() {
        val observation = analyse(textured())
        assertEquals(VisionFeatures.THUMB_W * VisionFeatures.THUMB_H, observation.thumbnail!!.size)
    }

    @Test
    fun `two identical observations are equal despite holding arrays`() {
        val a = analyse(flat(90))
        val b = analyse(flat(90))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    /** Shift the image one cell to the right, wrapping — a pan, with the histogram unchanged. */
    private fun shiftRight(bytes: ByteArray) {
        for (y in 0 until h) {
            val row = ByteArray(w) { bytes[y * w + it] }
            for (x in 0 until w) bytes[y * w + x] = row[(x + 4) % w]
        }
    }
}
