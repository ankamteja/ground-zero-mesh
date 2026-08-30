package org.groundzero.mesh.app.advisor

import android.content.Context
import android.util.Log
import org.groundzero.mesh.agent.AgentState
import org.groundzero.mesh.gateway.DigitalTwin
import org.groundzero.mesh.gateway.RankedIncident
import org.groundzero.mesh.llm.Advisory
import org.groundzero.mesh.llm.BoardView
import org.groundzero.mesh.llm.KnowledgeBase
import org.groundzero.mesh.llm.LlmAdvisor
import org.groundzero.mesh.power.BatteryState
import org.groundzero.mesh.power.SlmPowerGate
import org.groundzero.mesh.slm.LocalLlamaEngine
import org.groundzero.mesh.slm.ModelStore

/**
 * The advisor, running entirely on this phone.
 *
 * ### What changed, and why it is the whole point
 *
 * Until now the advisory needed a responder's laptop on the same network running `ollama` and
 * `:core:runAdvisor`. That was always the weakest claim in a system whose premise is that
 * infrastructure is gone: everything else survived the network dying, and the one component
 * that explained the board to a human did not. This class removes the laptop. The model is in
 * the APK, it runs in this process, and it works in a basement with the radios off.
 *
 * ### The order of operations, which is not negotiable
 *
 * 1. `MathEngine` projects the feature vector and `DangerScore` smooths it — every sensing
 *    tick, on every phone, costing nothing measurable.
 * 2. The envelope goes out over the mesh. **Nothing in this class can prevent that.**
 * 3. Only then is [SlmPowerGate] asked whether this battery can afford to have a language
 *    model comment on the result.
 *
 * A denial is not a failure. [LlmAdvisor] returns the deterministic brief with the gate's own
 * sentence attached, so the panel says "23% charge, deterministic brief only" instead of
 * going quiet. The brief needs no model, no corpus and no network, so there is always
 * something true to show.
 *
 * ### Two engines, one seam
 *
 * The laptop path still exists and is still better when it is there — a 8B model on a GPU
 * beats a 0.6B on a phone CPU every time. Both sit behind `ChatEngine`, so which one answers
 * is a constructor argument rather than a fork in the design.
 */
class OnDeviceAdvisor(
    context: Context,
    private val battery: () -> BatteryState,
) {

    private val appContext = context.applicationContext

    private val engine = LocalLlamaEngine(appContext)

    private val gate = SlmPowerGate()

    private val advisor = LlmAdvisor(
        engine = engine,
        knowledge = KnowledgeBase.bundled(),
        gate = gate,
        power = { battery() },
    )

    /** True when this build has a model and a runtime for it. Cheap; safe on the main thread. */
    fun ready(): Boolean = engine.available()

    /** The model file in use, for a status line. Null when there is none. */
    fun modelName(): String? = ModelStore.locate(appContext)?.name

    /**
     * Answer a question about the board.
     *
     * **Blocking, for tens of seconds.** Call it off the main thread. It is not `suspend`
     * because the engine underneath is a native call that cannot be cancelled cooperatively;
     * [cancel] is the honest way to stop it and it works from any thread.
     */
    fun advise(
        incidents: List<RankedIncident>,
        question: String? = null,
        state: AgentState = AgentState.CALM,
    ): Advisory {
        val nowMs = System.currentTimeMillis()
        // The same two calls GatewayServer.payload() makes, so the model is asked about
        // exactly the board the dashboard would have drawn — not a second, slightly
        // different one assembled for its benefit.
        val board = BoardView.of(incidents, DigitalTwin.snapshot(incidents, nowMs), nowMs)
        return advisor.advise(board, question, state)
    }

    /** Stop a generation in flight — a responder who left the panel is not waiting for it. */
    fun cancel() = engine.cancel()

    /**
     * Page the weights in now.
     *
     * Half a gigabyte of mmapped file faults in on first decode, and paying that in front of
     * someone waiting for an answer is the difference between "slow" and "broken". Best
     * effort, and deliberately *not* gated: a warm-up is a read, not a generation, and
     * refusing to load the model at 20% would only move the same cost to the question that
     * mattered enough to ask at 20%.
     */
    fun warmUp() {
        val model = modelName() ?: return
        Thread({
            val ok = engine.warmUp(model)
            Log.i(TAG, if (ok) "model $model resident" else "model $model not preloaded")
        }, "mesh-slm-warmup").apply { isDaemon = true }.start()
    }

    fun close() = engine.close()

    companion object {
        private const val TAG = "OnDeviceAdvisor"
    }
}
