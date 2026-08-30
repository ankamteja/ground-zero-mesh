package org.groundzero.mesh.app.node

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.groundzero.mesh.app.advisor.OnDeviceAdvisor
import org.groundzero.mesh.app.gateway.GatewayController
import org.groundzero.mesh.app.gateway.GatewayServer
import org.groundzero.mesh.app.mesh.MeshStack
import org.groundzero.mesh.app.power.BatteryBridge
import org.groundzero.mesh.app.sensors.VoiceBridge
import org.groundzero.mesh.llm.Advisory

/**
 * The responder's phone at the perimeter. It serves the board; the responder reads it on a
 * laptop joined to this phone's hotspot.
 *
 * The server is deliberately **not** stopped when this screen leaves composition. Composition
 * ends on a rotation or when the Activity is backgrounded, and a responder whose board dies
 * because they put their phone in a pocket has lost the incident view mid-rescue. Stopping is
 * tied to leaving the gateway *role* instead — see [NodeScreen].
 */
@Composable
fun ResponderScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var running by remember { mutableStateOf(GatewayController.isRunning) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Serving the responder board. This phone does not raise an SOS or sense.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Button(
            onClick = {
                if (running) {
                    GatewayController.stop()
                } else {
                    GatewayController.start(context, clusterSource = MeshStack::rankedBoard)
                }
                running = GatewayController.isRunning
                // Recorded so the board comes back by itself if Android reclaims this
                // process mid-incident — see GatewayStore.
                GatewayStore.setServing(context, running)
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (running) "Stop responder server" else "Start responder server")
        }

        if (running) {
            Label("Dashboard")
            // The board is served by this phone, so this phone can read it. That matters
            // more than it sounds: without this the only way to see the ranked board and the
            // 3D view — the whole output of the system — is a second device joined to a
            // hotspot. One person holding one phone could not see their own board.
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("http://127.0.0.1:${GatewayServer.DEFAULT_PORT}/"),
                            ),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Open the board on this phone") }

            val addresses = remember(running) { LocalAddresses.ipv4() }
            if (addresses.isEmpty()) {
                Text(
                    "No network address yet — open this phone's hotspot, then a laptop that " +
                        "joins it can browse to port ${GatewayServer.DEFAULT_PORT}.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                // The literal "<this-phone-ip>" used to sit here, leaving the responder to go
                // and find their own address in Settings while the incident ran.
                Text(
                    "From a laptop on this phone's hotspot, browse to:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                addresses.forEach { address ->
                    Text(
                        "http://$address:${GatewayServer.DEFAULT_PORT}/",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        } else {
            Text(
                "The board is not being served.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        AdvisorPanel()
    }
}

/**
 * Ask the on-device model about the board, out loud or with one press.
 *
 * ### Why this is on the phone at all
 *
 * The advisor used to require a responder's laptop running `ollama`. That was the one part of
 * this system that still needed infrastructure, in a system built for its absence. The model
 * is now in the APK and answers here, in this process, with the radios off.
 *
 * ### What the panel is careful to distinguish
 *
 * Three different things can come back and they must not look alike:
 *
 * - a **grounded** answer, from the model, with citations;
 * - the **deterministic brief**, because no model was available or one failed;
 * - the deterministic brief because the **battery gate declined to spend the charge**.
 *
 * The third is the system working correctly, and saying so — "23% charge, deterministic brief
 * only" — is what stops a responder hunting for a fault that is not there.
 */
@Composable
private fun AdvisorPanel() {
    val context = LocalContext.current
    val battery = remember { BatteryBridge(context) }
    val advisor = remember { OnDeviceAdvisor(context) { battery.read() } }
    val voice = remember { VoiceBridge(context) }

    var advisory by remember { mutableStateOf<Advisory?>(null) }
    var thinking by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        // Page the weights in while the responder is still reading the screen, rather than in
        // front of them after they have asked something.
        advisor.warmUp()
        onDispose {
            advisor.cancel()
            advisor.close()
            voice.shutdown()
        }
    }

    // Runs whenever a question is set — by voice or by the plain "brief me" press. Off the
    // main thread: a generation is tens of seconds of native work.
    LaunchedEffect(question) {
        val asked = question ?: return@LaunchedEffect
        thinking = true
        val result = withContext(Dispatchers.Default) {
            advisor.advise(MeshStack.rankedBoard(), asked.ifBlank { null })
        }
        advisory = result
        thinking = false
        voice.speak(result.text)
    }

    Label("Advisor")

    if (!advisor.ready()) {
        Text(
            "No on-device model in this build. The deterministic brief still works, and a " +
                "model can be added by pushing a .gguf into the app's models folder.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    Text(
        "Running on this phone: ${advisor.modelName()}. No laptop, no network.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = {
                listening = true
                voice.listen(
                    onResult = { heard -> listening = false; question = heard },
                    onError = { why -> listening = false; voice.speak(why) },
                )
            },
            enabled = !thinking && !listening,
            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
        ) { Text(if (listening) "Listening…" else "Ask out loud") }

        Button(
            onClick = { question = "" },
            enabled = !thinking,
            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
        ) { Text("Brief me") }
    }

    if (thinking) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            CircularProgressIndicator(Modifier.heightIn(max = 22.dp))
            Text("Thinking on this device…", style = MaterialTheme.typography.bodySmall)
        }
    }

    advisory?.let { result ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (result.grounded) "MODEL ANSWER" else "DETERMINISTIC BRIEF",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(result.text, style = MaterialTheme.typography.bodyMedium)
                result.note?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                result.power?.let { verdict ->
                    Text(
                        "battery: " + verdict.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (result.sources.isNotEmpty()) {
                    Text(
                        "sources: " + result.sources.joinToString("; "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "${result.tookMs} ms" + (result.model?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
