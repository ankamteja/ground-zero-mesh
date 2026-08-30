package org.groundzero.mesh.slm

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Where the GGUF actually is on this phone.
 *
 * ### Why the shipped model lives in `jniLibs`
 *
 * A model has to be a real file at a real path: llama.cpp mmaps it, and mmap needs a file
 * descriptor, not an `AssetManager` stream. Android gives three options and only one of them
 * is good:
 *
 * - **`assets/`** — compressed in the APK, so it has to be copied to `filesDir` on first
 *   launch. That means a multi-second copy in front of a user who just installed the app,
 *   and two copies of the model on a device that may have little room for one.
 * - **A download on first run** — no. The premise of this entire app is that there is no
 *   network.
 * - **`jniLibs/`** — the packager stores `.so` files uncompressed and, with legacy packaging
 *   on, the installer extracts them to `nativeLibraryDir`. A GGUF named `libgzm-model.so` is
 *   therefore laid down as an ordinary uncompressed file at install time, ready to mmap,
 *   with no copy and no duplicate. It is a trick, and it is the one that works.
 *
 * ### And why a sideloaded model still wins
 *
 * [EXTERNAL_DIR_NAME] under the app's external files directory is checked first, so a model
 * can be swapped with `adb push` without rebuilding a gigabyte APK. That is how the model
 * gets evaluated on real hardware, and how a field team could carry a better one on a card.
 */
object ModelStore {

    /** The shipped model's filename in `nativeLibraryDir`. Must start `lib` and end `.so`. */
    const val BUNDLED_LIB_NAME = "libgzm-model.so"

    /** `Android/data/org.groundzero.mesh.app/files/models` — `adb push` lands here. */
    const val EXTERNAL_DIR_NAME = "models"

    /**
     * The model to load, or null if this device has none.
     *
     * Sideloaded first so a pushed file overrides the shipped one — that ordering is what
     * makes the phone testable without a rebuild.
     */
    fun locate(context: Context): File? {
        sideloaded(context).firstOrNull()?.let {
            Log.i(TAG, "using sideloaded model ${it.name} (${it.length() / 1_048_576} MB)")
            return it
        }
        bundled(context)?.let {
            Log.i(TAG, "using bundled model (${it.length() / 1_048_576} MB)")
            return it
        }
        Log.i(TAG, "no on-device model found — the advisor will use the deterministic brief")
        return null
    }

    /** Every `.gguf` a user or a test has pushed, newest first. */
    fun sideloaded(context: Context): List<File> {
        val dirs = context.getExternalFilesDirs(EXTERNAL_DIR_NAME).filterNotNull() +
            listOfNotNull(File(context.filesDir, EXTERNAL_DIR_NAME))
        return dirs.filter { it.isDirectory }
            .flatMap { it.listFiles()?.toList() ?: emptyList() }
            .filter { it.isFile && it.length() > 0 && it.name.endsWith(".gguf", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
    }

    /**
     * The model shipped inside the APK, if this build has one.
     *
     * Returns null rather than throwing when the file is absent: a debug build without the
     * model is a normal thing to have, and it must produce an app that runs and falls back,
     * not one that crashes on the advisor screen.
     */
    fun bundled(context: Context): File? {
        val file = File(context.applicationInfo.nativeLibraryDir, BUNDLED_LIB_NAME)
        return if (file.isFile && file.length() > MIN_PLAUSIBLE_MODEL_BYTES) file else null
    }

    /**
     * Anything smaller than this is not a model.
     *
     * Guards a specific and very confusing failure: if the packaging step is misconfigured
     * the name can end up present as a stub or a symlink, and llama.cpp's error for "this is
     * not a GGUF" is far less obvious than simply reporting no model at all.
     */
    private const val MIN_PLAUSIBLE_MODEL_BYTES = 32L * 1024 * 1024

    private const val TAG = "ModelStore"
}
