package org.groundzero.mesh.slm

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.groundzero.mesh.llm.ChatEngine
import org.groundzero.mesh.llm.ChatMessage
import org.groundzero.mesh.llm.ChatOptions
import org.groundzero.mesh.llm.ChatReply
import org.groundzero.mesh.llm.ModelInfo
import org.groundzero.mesh.llm.OllamaClient

/**
 * llama.cpp, in this process, on this phone, with no server and no network.
 *
 * The other [ChatEngine] is [OllamaClient], which needs a laptop on the same LAN. That was
 * always the weak claim in a system whose entire premise is that infrastructure is gone: the
 * advisory worked right up until the responder's laptop was not there. This engine removes
 * the laptop.
 *
 * ### What it does not do
 *
 * It does not rank anything, and it cannot. The board is ranked by
 * [org.groundzero.mesh.agent.MathEngine] and gossiped as a number; this engine is handed the
 * finished ranking and asked to explain it in sentences. A model that decides to reorder the
 * casualties is a bug, and the prompt says so.
 *
 * ### Battery
 *
 * Nothing here consults the battery. That is deliberate — the decision belongs to
 * [org.groundzero.mesh.power.SlmPowerGate] and reaches this class only as the numbers in
 * [ChatOptions]. An engine that also gated itself would be a second, quieter policy nobody
 * would find when the answers stopped coming.
 *
 * @param modelFile the GGUF to load. Null asks [ModelStore] at load time.
 */
class LocalLlamaEngine(
    context: Context,
    private val modelFile: File? = null,
) : ChatEngine {

    private val appContext = context.applicationContext
    private val native = LlamaNative()

    /**
     * One generation at a time.
     *
     * `tryLock` rather than `lock`: a second question arriving while the first is still
     * generating is told so immediately. Queueing it would leave a responder watching a
     * spinner for twice as long with no way to know why, and on a phone the second question
     * has usually replaced the first anyway.
     */
    private val lock = ReentrantLock()

    @Volatile private var handle: Long = 0L
    @Volatile private var loadedContext: Int = 0
    @Volatile private var loadedThreads: Int = 0
    @Volatile private var loadedName: String? = null

    override val name: String
        get() = loadedName?.let { "on-device: $it" } ?: "on-device (llama.cpp)"

    /**
     * True when there is a native library and a model file. Deliberately does not load
     * anything — this is called to render a status line, and a status line must not block on
     * paging a gigabyte off flash.
     */
    override fun available(): Boolean = LlamaNative.available && resolveModel() != null

    override fun catalogue(): List<ModelInfo> {
        val model = resolveModel() ?: return emptyList()
        // Capabilities are empty, and specifically `thinking` is absent, on purpose. Ollama's
        // `think: false` is a server-side flag with no equivalent here; a reasoning model's
        // monologue is instead stripped from the output by
        // [OllamaClient.stripReasoning]. Advertising the capability would make [LlmAdvisor]
        // set a flag that this engine silently ignores.
        return listOf(ModelInfo(model.name, capabilities = emptyList()))
    }

    override fun chat(model: String, messages: List<ChatMessage>, options: ChatOptions): ChatReply {
        if (!LlamaNative.available) throw IOException("no native model runtime in this build")
        val file = resolveModel() ?: throw IOException("no model on this device")

        if (!lock.tryLock()) throw IOException("the model is already answering another question")
        try {
            val startedAt = System.currentTimeMillis()
            val session = ensureLoaded(file, options)

            val prompt = buildPrompt(session, suppressReasoning(file.name, messages))
            val raw = native.nativeGenerate(
                session,
                prompt,
                options.maxTokens,
                options.temperature.toFloat(),
                SEED,
            ) ?: throw IOException("the model returned nothing")

            // Same treatment the HTTP engine gives a reasoning model's output, from the same
            // function, so a panel cannot tell the two engines apart by their artefacts.
            val clean = OllamaClient.stripReasoning(raw).trim()
            if (clean.isEmpty()) throw IOException("model returned an empty answer")

            return ChatReply(
                model = file.name,
                content = clean,
                tookMs = System.currentTimeMillis() - startedAt,
            )
        } finally {
            lock.unlock()
        }
    }

    /**
     * Load the weights now.
     *
     * Worth doing off the critical path: mmap is lazy, but the first decode faults several
     * hundred megabytes in from flash, and paying that while someone waits for an answer is
     * the difference between "slow" and "broken". Best-effort — a failure here is not
     * reported, because the real request will fail properly on its own.
     */
    override fun warmUp(model: String): Boolean = try {
        val file = resolveModel()
        if (file == null || !LlamaNative.available) {
            false
        } else {
            lock.withLock { ensureLoaded(file, ChatOptions()) }
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "warm-up failed; the first question will load the model instead", e)
        false
    }

    /** Ask an in-flight generation to stop. Safe to call from the UI thread. */
    fun cancel() {
        if (LlamaNative.available) native.nativeCancel()
    }

    override fun close() {
        lock.withLock {
            val current = handle
            handle = 0L
            loadedName = null
            if (current != 0L) native.nativeFree(current)
        }
    }

    /**
     * The loaded session, reloading if this request needs a different shape.
     *
     * The context size and thread count are fixed at context-creation time in llama.cpp, and
     * the battery gate changes both between requests. Reloading is a few hundred milliseconds
     * against an mmapped file that is already in page cache, which is a good trade for
     * actually honouring the budget rather than quietly ignoring it.
     *
     * Caller must hold [lock].
     */
    private fun ensureLoaded(file: File, options: ChatOptions): Long {
        val current = handle
        if (current != 0L && loadedContext == options.contextTokens && loadedThreads == options.threads) {
            return current
        }
        if (current != 0L) {
            native.nativeFree(current)
            handle = 0L
        }
        val loadedAt = System.currentTimeMillis()
        val next = native.nativeLoad(file.absolutePath, options.contextTokens, options.threads)
        if (next == 0L) throw IOException("model at ${file.name} did not load")
        handle = next
        loadedContext = options.contextTokens
        loadedThreads = options.threads
        loadedName = file.name
        Log.i(
            TAG,
            "loaded ${file.name} in ${System.currentTimeMillis() - loadedAt} ms " +
                "(ctx=${options.contextTokens}, threads=${options.threads})",
        )
        return next
    }

    /**
     * Turn a reasoning model's monologue off, in the only way available on-device.
     *
     * Ollama has a `think: false` request field. llama.cpp has nothing equivalent — the flag
     * is a server-side concern and this engine *is* the server. What Qwen3 does support is a
     * `/no_think` marker in the prompt, which its own chat template understands.
     *
     * The cost of not doing this is not subtle. Measured on one laptop CPU against this
     * advisor's real prompt, qwen3:0.6b:
     *
     * - with the monologue suppressed: **4.1 s**, a 44-token answer, 45 tok/s.
     * - without: **7.1 s**, and it ran into the 260-token ceiling *mid-monologue*, so the
     *   answer a responder would have read was the model's scratch work, truncated.
     *
     * The second of those is worse than slow. [OllamaClient.stripReasoning] would remove the
     * think block and leave nothing, and the advisor would report an empty answer from a
     * model that was working perfectly.
     *
     * Applied by name, which is a real limitation: a GGUF renamed on the way onto the phone
     * loses the marker.
     */
    private fun suppressReasoning(modelName: String, messages: List<ChatMessage>): List<ChatMessage> {
        if (!REASONING_MODELS.any { modelName.contains(it, ignoreCase = true) }) return messages
        if (messages.isEmpty()) return messages
        val first = messages.first()
        if (first.role != "system") return listOf(ChatMessage("system", NO_THINK)) + messages
        return listOf(first.copy(content = first.content + "\n" + NO_THINK)) + messages.drop(1)
    }

    /**
     * The model's own chat template, or a plain fallback.
     *
     * The fallback is not equivalent and is not pretended to be: without the model's control
     * tokens an instruct model treats the system message as ordinary text, which is exactly
     * how a prompt that forbids re-ranking gets ignored. It exists so a GGUF with no embedded
     * template still answers rather than failing, and it logs loudly when used.
     */
    private fun buildPrompt(session: Long, messages: List<ChatMessage>): String {
        val templated = runCatching {
            native.nativeApplyTemplate(
                session,
                messages.map { it.role }.toTypedArray(),
                messages.map { it.content }.toTypedArray(),
            )
        }.getOrNull()

        if (templated != null) return templated

        Log.w(TAG, "this GGUF carries no chat template — falling back to plain concatenation")
        return buildString {
            for (message in messages) {
                append(message.role.uppercase()).append(":\n").append(message.content).append("\n\n")
            }
            append("ASSISTANT:\n")
        }
    }

    private fun resolveModel(): File? = modelFile ?: ModelStore.locate(appContext)

    companion object {
        private const val TAG = "LocalLlamaEngine"

        /**
         * Fixed, so two responders asking the same question of the same board get the same
         * answer. Reproducibility is worth more here than variety; the advisor is run at a
         * low temperature for the same reason.
         */
        private const val SEED = 20260831

        /** Model families whose GGUF understands [NO_THINK]. Names, because there is no flag. */
        private val REASONING_MODELS = listOf("qwen3", "deepseek-r1", "qwq")

        private const val NO_THINK = "/no_think"
    }
}
