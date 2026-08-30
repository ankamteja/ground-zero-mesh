package org.groundzero.mesh.llm

import org.groundzero.mesh.agent.AgentState
import org.groundzero.mesh.power.BatteryState
import org.groundzero.mesh.power.SlmPowerGate
import org.groundzero.mesh.power.SlmVerdict

/**
 * One advisory, and an honest account of where it came from.
 *
 * [grounded] false means no model answered and this is the deterministic brief — the panel
 * must say so rather than presenting the two as the same thing. [note] carries the reason.
 */
data class Advisory(
    val text: String,
    val grounded: Boolean,
    val model: String?,
    val sources: List<String>,
    val tookMs: Long,
    val note: String? = null,
    /**
     * What the battery gate decided, when there was one.
     *
     * Present on both paths on purpose. A skipped model needs to be visibly *a decision* —
     * "23% charge, deterministic brief only" is information a responder can act on, where a
     * silently missing advisory is indistinguishable from a crash. On the allowed path it
     * carries the shape the answer was generated at, so a short answer is explained rather
     * than mysterious.
     */
    val power: SlmVerdict? = null,
)

/** What the advisor can do right now, for the panel's status line. */
data class AdvisorStatus(
    val ollamaUp: Boolean,
    val model: String?,
    val models: List<String>,
    val passages: Int,
    val sources: List<String>,
    /**
     * Where the model runs, as a human-readable label — `ollama @ http://localhost:11434`, or
     * `on-device (llama.cpp)`. Still called `baseUrl` because the dashboard's health JSON has
     * shipped with that key; it is the engine's name now, not necessarily a URL.
     */
    val baseUrl: String,
    /** The last power verdict, when this advisor is gated. Null on a laptop. */
    val power: SlmVerdict? = null,
)

/**
 * Retrieval-augmented advisory over the responder board.
 *
 * ### What it does, in order
 *
 * 1. Build a retrieval query from the responder's question and the board itself.
 * 2. Retrieve the top passages from the local corpus ([Retriever] — lexical, deterministic).
 * 3. Prompt a local model with the board facts, those passages, and the rules.
 * 4. Return the answer with its citations — or, on any failure at all, the deterministic
 *    brief with [Advisory.grounded] false and a note saying what went wrong.
 *
 * ### Failure is a first-class path, not an error case
 *
 * The model server is a laptop process that may not be running; the model is several
 * gigabytes that may not be pulled; a 7B on CPU at a flooded perimeter may take longer than
 * anyone will wait. Every one of those ends at the deterministic brief, which needs no
 * model, no network and no corpus. Nothing about the board's function depends on any of
 * this succeeding — that is the whole reason the advisory sits behind a seam that returns
 * text.
 */
class LlmAdvisor(
    private val engine: ChatEngine = OllamaClient(),
    val knowledge: KnowledgeBase = KnowledgeBase.bundled(),
    /** Pin a model by name. Null lets [MODEL_PREFERENCE] choose from what the server holds. */
    private val preferredModel: String? = null,
    private val passageLimit: Int = AdvisorPrompt.PASSAGE_LIMIT,
    /**
     * The battery gate, when the model runs on the device whose battery is at stake.
     *
     * Null on a responder's laptop, where there is nothing to conserve and gating would be
     * theatre. Non-null on a phone, where it is the difference between an advisory and a
     * radio that is still alive at 03:00.
     */
    private val gate: SlmPowerGate? = null,
    /** Current battery, read fresh per request. Null means "this device cannot say". */
    private val power: () -> BatteryState? = { null },
) {

    private val retriever = Retriever(knowledge)

    @Volatile private var cachedModels: List<ModelInfo> = emptyList()
    @Volatile private var cachedAt: Long = 0

    fun status(): AdvisorStatus {
        val models = catalogue(force = true)
        return AdvisorStatus(
            ollamaUp = models.isNotEmpty() || engine.available(),
            model = choose(models.map { it.name }),
            models = models.map { it.name },
            passages = knowledge.size,
            sources = knowledge.sources,
            baseUrl = engine.name,
            power = gate?.let { g -> power()?.let { g.evaluate(it) } },
        )
    }

    /** Retrieval on its own, for a caller that wants to show what would be cited. */
    fun retrieve(board: BoardView, question: String? = null): List<Retrieved> =
        retriever.search(AdvisorPrompt.query(board, question), passageLimit)

    /**
     * Answer, if the board, the corpus, the engine and the battery all allow it.
     *
     * ### The order, which is the whole point
     *
     * By the time this is called the deterministic work is already done and already sent:
     * [org.groundzero.mesh.agent.MathEngine] projected the feature vector,
     * [org.groundzero.mesh.agent.DangerScore] smoothed it, and the envelope went out over the
     * mesh. Nothing below can suppress any of that. This method decides only whether a
     * language model *also* gets to comment, and it asks the battery first.
     *
     * A refusal is not an error. It returns the deterministic brief with the gate's own
     * sentence attached, so the panel reads "23% charge, deterministic brief only" rather
     * than going quiet.
     *
     * @param state the agent's posture from the score that has already been computed. Only
     *   [AgentState.ALARM] unlocks the gate's escalation path.
     */
    fun advise(
        board: BoardView,
        question: String? = null,
        state: AgentState = AgentState.CALM,
    ): Advisory {
        val startedAt = System.currentTimeMillis()

        // Retrieval first, and outside the gate: it is lexical, deterministic, costs a
        // string scan, and its citations are worth showing even when the model is skipped.
        val hits = retrieve(board, question)

        // The battery decision, before a single token is generated.
        var verdict: SlmVerdict? = null
        if (gate != null) {
            val battery = power()
            if (battery != null) {
                verdict = gate.evaluate(battery, state)
                if (!verdict.allowed) {
                    return fallback(board, question, startedAt, verdict.reason, verdict, gated = true)
                }
            }
        }

        val catalogue = catalogue(force = false)
        val model = choose(catalogue.map { it.name })
            ?: return fallback(board, question, startedAt, "no model available on ${engine.name}", verdict)

        val options = ChatOptions(
            // A reasoning model spends most of its wall time on a monologue that is
            // stripped before anyone sees it. Measured on one RTX 4060 with qwen3:8b and
            // a real board: 33s with reasoning, 1.6s without, same answer quality against
            // this prompt. That is the difference between a panel a responder uses and
            // one they stop waiting for.
            disableThinking = catalogue.firstOrNull { it.name == model }?.thinks == true,
        ).let { base -> verdict?.let { base.withBudget(it.budget) } ?: base }

        return try {
            // Recorded before the call, not after: the cooldown is meant to space out the
            // *starts* of expensive runs, and a generation that times out after ninety
            // seconds is exactly the one that must not be retried immediately.
            gate?.recordRun()
            val reply = engine.chat(model = model, messages = AdvisorPrompt.messages(board, question, hits), options = options)
            Advisory(
                text = reply.content,
                grounded = true,
                model = reply.model,
                sources = hits.map { it.passage.citation },
                tookMs = System.currentTimeMillis() - startedAt,
                power = verdict,
            )
        } catch (e: Exception) {
            // Any failure at all — server down, model missing, timeout, empty generation.
            // The board still gets an advisory; it is simply the one that needs no model.
            fallback(board, question, startedAt, e.message ?: e.javaClass.simpleName, verdict)
        }
    }

    private fun fallback(
        board: BoardView,
        question: String?,
        startedAt: Long,
        why: String,
        verdict: SlmVerdict? = null,
        gated: Boolean = false,
    ): Advisory {
        // A gate refusal reads differently from a failure, and must: one is the system
        // working as designed, the other is something being broken. Saying "no model
        // answered" about a deliberate power decision would send a responder looking for a
        // fault that is not there.
        val note = when {
            gated && question.isNullOrBlank() -> "model skipped to protect the radio: $why"
            gated -> "model skipped to protect the radio: $why — this is the deterministic brief, not an answer to the question"
            question.isNullOrBlank() -> "no model answered ($why) — deterministic brief shown instead"
            // Saying "here is a brief" in answer to a question the brief cannot address is
            // the failure mode worth being loud about: it looks like an answer.
            else -> "no model answered ($why) — this is the deterministic brief, not an answer to the question"
        }
        return Advisory(
            text = board.deterministicBrief(),
            grounded = false,
            model = null,
            sources = emptyList(),
            tookMs = System.currentTimeMillis() - startedAt,
            note = note,
            power = verdict,
        )
    }

    private fun catalogue(force: Boolean): List<ModelInfo> {
        val now = System.currentTimeMillis()
        if (force || now - cachedAt > MODEL_CACHE_MS || cachedModels.isEmpty()) {
            cachedModels = engine.catalogue()
            cachedAt = now
        }
        return cachedModels
    }

    /**
     * Pinned name if it is actually there, else the first [MODEL_PREFERENCE] entry the server
     * holds, else whatever it does hold. A pinned name that is absent falls through rather
     * than failing every request: an advisory from the second-choice model beats none.
     */
    fun choose(available: List<String>): String? {
        if (available.isEmpty()) return null
        preferredModel?.let { pin ->
            available.firstOrNull { it == pin || it.startsWith("$pin:") }?.let { return it }
        }
        for (family in MODEL_PREFERENCE) {
            available.firstOrNull { it.lowercase().contains(family) }?.let { return it }
        }
        return available.first()
    }

    companion object {
        private const val MODEL_CACHE_MS = 30_000L

        /**
         * Preference order, most-wanted first — set by measurement, not by parameter count.
         *
         * Both local candidates were run against a real eight-row board on one RTX 4060,
         * same prompt, same question:
         *
         * - `qwen3:8b` with reasoning switched off — 1.6s, held the format, cited its
         *   passages, and did not restate the board as its own ranking.
         * - `mistral:7b-instruct` — 55s, ignored the length limit, hit the token ceiling
         *   mid-sentence, and enumerated its own "first / second / third priority" list,
         *   which is the one behaviour the prompt explicitly forbids. It cannot actually
         *   reorder anything (see [BoardView]), but a responder reading a model's priority
         *   list beside the real board is exactly the confusion this system is built to
         *   avoid.
         *
         * So the instruction-following model leads, and reasoning is turned off per-request
         * for any model that advertises it. Ordering after the first two is a guess about
         * models nobody here has run; revisit it by measuring rather than by reputation.
         */
        val MODEL_PREFERENCE = listOf("qwen3", "qwen2.5", "llama3", "mistral", "gemma", "phi")

        /**
         * The second round, for the model that ships *inside the APK*.
         *
         * Same method as above and a different question: not "which model is best" but
         * "which model under a gigabyte can be trusted with this board". Five candidates,
         * one identical three-incident board (drowning-imminent first-hand at rank 1, a
         * trapped uncorroborated report at 2, a second-hand injury below the first-hand
         * floor at 3), the same question, CPU only.
         *
         * | model | size | wall | what it did |
         * |---|---|---|---|
         * | `gemma3:270m` | 292 MB | — | returned an **empty** answer every time |
         * | `qwen2.5:0.5b-instruct` | 398 MB | 12.4 s | **fabricated** |
         * | `qwen3:0.6b` | 523 MB | 4.1 s | correct, concise, cited |
         * | `llama3.2:1b-instruct` | 808 MB | 28.8 s | echoed the board row verbatim |
         * | `qwen2.5:1.5b-instruct` | 986 MB | 26.0 s | correct, and explained rank 2 as well |
         *
         * Two disqualifications are worth writing down rather than summarising:
         *
         * - `qwen2.5:0.5b` attributed rank 2's evidence (pinned, enclosed, structural crack)
         *   to rank 1, and invented "a voice-like spectral match near the device" that
         *   appears nowhere on the board. It also emitted its own numbered priority list,
         *   which is the exact behaviour that disqualified `mistral:7b` above. A model that
         *   invents evidence is worse than no model, because the deterministic brief it
         *   replaces was true.
         * - `gemma3:270m` is the smallest thing that could have shipped and it never
         *   produced a token against this prompt. Worth recording so nobody re-tries it on
         *   size alone.
         *
         * **`qwen3:0.6b` ships.** It is not the most fluent — `qwen2.5:1.5b` is — but it is
         * correct, it is six times faster, and at half the size it leaves room on a phone
         * that may be holding a person's photographs. `qwen2.5:1.5b` is the sideload
         * upgrade: `ModelStore` prefers a pushed `.gguf` over the bundled one precisely so
         * that a field team can carry the bigger model without a new APK.
         *
         * Throughput on the same laptop CPU, for calibrating
         * [org.groundzero.mesh.power.PowerPolicy.ASSUMED_TOKENS_PER_SECOND]:
         * qwen3:0.6b **45 tok/s**, qwen2.5:0.5b 29 tok/s, qwen2.5:1.5b 18 tok/s. A phone is
         * several times slower than this, which is why that constant is set to 8.
         *
         * Measured 2026-08-31. **Not measured on a phone** — see `TODO.md`.
         */
        val BUNDLED_MODEL_PREFERENCE = listOf("qwen3-0.6b", "qwen3", "qwen2.5-1.5b", "qwen2.5")
    }
}
