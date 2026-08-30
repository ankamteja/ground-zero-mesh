package org.groundzero.mesh.slm

/**
 * The raw JNI surface. Four calls, no state on this side beyond an opaque handle.
 *
 * Kept separate from [LocalLlamaEngine] so that everything unsafe is in one small, boring
 * file: a native handle that must be freed exactly once, and calls that must not overlap.
 * The engine above it owns the lifecycle and the locking; this class owns nothing.
 *
 * `handle` is a pointer cast to a `Long`. Passing a stale one is a use-after-free, which is
 * why the engine nulls its copy under a lock before calling [nativeFree] and never hands it
 * out.
 */
internal class LlamaNative {

    /** @return an opaque session handle, never 0. @throws java.io.IOException on failure. */
    external fun nativeLoad(path: String, contextTokens: Int, threads: Int): Long

    /** The model's own chat template applied to these turns, or null if the GGUF carries none. */
    external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String?

    /** @throws java.io.IOException when the prompt cannot be evaluated or does not fit. */
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float, seed: Int): String?

    /** Ask an in-flight generation to stop at the next token. Safe from any thread. */
    external fun nativeCancel()

    external fun nativeFree(handle: Long)

    companion object {
        /**
         * True when the native library is present and loaded.
         *
         * A build without the native artifact — a JVM unit test, an ABI this was not built
         * for — must degrade to "no on-device model" rather than throwing
         * [UnsatisfiedLinkError] out of a constructor at the moment someone presses SOS.
         */
        val available: Boolean = try {
            System.loadLibrary("gzmslm")
            true
        } catch (_: Throwable) {
            false
        }
    }
}
