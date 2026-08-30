package org.groundzero.mesh.llm

import org.groundzero.mesh.power.SlmBudget

/**
 * How large a generation is allowed to be, per request.
 *
 * These used to be defaults baked into [OllamaClient.chat]. They are a parameter now because
 * the battery gate decides them: a phone at 20% gets a shorter answer in a smaller context on
 * fewer threads, and the only way for that decision to reach the engine is for the engine to
 * take it as input. See [org.groundzero.mesh.power.SlmPowerGate].
 *
 * @param threads CPU threads. Meaningless to a remote server and honoured by an on-device
 *   engine, which is why it is carried here rather than in an engine-specific config: the
 *   advisor must be able to hand the same options object to either.
 */
data class ChatOptions(
    val temperature: Double = 0.2,
    val maxTokens: Int = 260,
    val contextTokens: Int = 8_192,
    val threads: Int = 4,
    /**
     * Send `think: false`. Only ever true for a model that advertises the capability —
     * see [ModelInfo.thinks].
     */
    val disableThinking: Boolean = false,
) {
    init {
        require(temperature.isFinite() && temperature >= 0.0) { "temperature must be finite and >= 0, got $temperature" }
        require(maxTokens > 0) { "maxTokens must be positive, got $maxTokens" }
        require(contextTokens > 0) { "contextTokens must be positive, got $contextTokens" }
        require(threads > 0) { "threads must be positive, got $threads" }
    }

    /** Apply a gate's decision, keeping this object's temperature and thinking flag. */
    fun withBudget(budget: SlmBudget): ChatOptions = copy(
        maxTokens = budget.maxTokens,
        contextTokens = budget.contextTokens,
        threads = budget.threads,
    )
}

/**
 * Something that can answer a chat prompt. The seam between the advisor and where the model
 * actually runs.
 *
 * There are two implementations and they are deliberately interchangeable:
 *
 * - [OllamaClient] — a model server over HTTP. A responder's laptop, or a phone on the LAN.
 * - `LocalLlamaEngine` (`:slm`) — llama.cpp in this process, on this phone, with no server
 *   and no network at all.
 *
 * [LlmAdvisor] holds this interface and not either class, which is what makes "the model
 * moved onto the device" a constructor argument rather than a rewrite. It is also what keeps
 * `core` free of any Android dependency: the JNI engine lives in its own module and core
 * never sees it.
 *
 * ### Every method may fail, and that is the contract
 *
 * An engine that cannot answer throws. It does not return a plausible-looking answer, and it
 * does not return an empty one. [LlmAdvisor] catches and degrades to the deterministic brief,
 * marked as such. Nothing in this system is allowed to make "no model" look like "a model
 * said so".
 */
interface ChatEngine {

    /** Where answers come from, phrased for a status line: `ollama @ localhost:11434`, `on-device`. */
    val name: String

    /** True when this engine could answer right now. Cheap; called for status lines. */
    fun available(): Boolean

    /** What this engine can run, with capabilities. Empty when it can run nothing. */
    fun catalogue(): List<ModelInfo>

    /**
     * One non-streaming completion.
     *
     * @throws java.io.IOException when the engine is unreachable, the model is missing, or
     *   the reply carried no content.
     */
    fun chat(model: String, messages: List<ChatMessage>, options: ChatOptions = ChatOptions()): ChatReply

    /** Best-effort preload, so the first real question does not pay for it. */
    fun warmUp(model: String): Boolean = false

    /** Release whatever the engine holds. A no-op for a client that holds nothing. */
    fun close() {}
}
