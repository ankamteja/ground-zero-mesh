package org.groundzero.mesh.app.node

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.groundzero.mesh.app.permissions.MeshPermissions
import org.groundzero.mesh.app.sensors.CameraBridge
import org.groundzero.mesh.app.sensors.VoiceBridge
import org.groundzero.mesh.app.service.MeshForegroundService
import org.groundzero.mesh.propagation.Severity

/**
 * The victim's phone. One thing to do, and it is by far the largest thing on the screen.
 *
 * ### There is no text field anywhere on this screen, and that is the design
 *
 * A person under a slab does not type. Neither does someone with a cracked screen, wet
 * hands, gloves, or the shaking that comes with adrenaline. Every way of adding information
 * here is a press or a spoken sentence: three severity tiles, one enormous button, and — once
 * the SOS is out — two optional controls that record what is around them.
 *
 * That is also the honest comparison to make against a prototype that asks a casualty to
 * describe their situation into a form. A keyboard is a device for calm people with two
 * working hands, and every field is one more thing between a person and help.
 *
 * ### What the layout is arranged around
 *
 * The button is [SOS_BUTTON_HEIGHT] tall — nearly four times Android's 48dp minimum — because
 * the target is someone who cannot aim. Everything a developer used to read on this screen
 * (the EMA, the "why" panel, the sensory slider) is still here, behind a disclosure that is
 * closed by default: a person deciding whether to press is not reading a moving average, and
 * anything competing for that attention is a cost paid at the worst possible moment.
 *
 * ### Colour is never the only signal
 *
 * Every state carries a word as well as a hue. The band at the top says MESH LIVE or MESH
 * DOWN in text; the confirmation says SENT or NOT SENT. A red-green colour-blind user holding
 * a phone in the dark through a cracked protector must not have to read a colour.
 */
@Composable
fun VictimScreen(vm: NodeViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // One instance per composition, disposed with it. Neither bridge holds the camera or the
    // recogniser open; both are opened for the moment they are used and released.
    val camera = remember { CameraBridge(context) }
    val voice = remember { VoiceBridge(context) }
    DisposableEffect(Unit) {
        onDispose {
            camera.stop()
            voice.shutdown()
        }
    }

    var permissionTick by remember { mutableStateOf(0) }
    val grantAll = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionTick++
        // The service may already be running with its optional bridges dormant. Nudging it
        // is what gives GpsBridge, AudioBridge and the camera type another look — see
        // MeshForegroundService.onStartCommand.
        MeshForegroundService.start(context)
    }

    // Read once per tick rather than per recomposition: these are IPC calls, and the tick is
    // bumped by the only thing that can change them.
    val missing = remember(permissionTick) { MeshPermissions.missingAny(context) }
    val micOn = remember(permissionTick) { MeshPermissions.microphoneGranted(context) }
    val cameraOn = remember(permissionTick) { MeshPermissions.cameraGranted(context) }
    val gpsOn = remember(permissionTick) { MeshPermissions.locationGranted(context) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {

        MeshBand(live = vm.lastSos == null || vm.lastSosBroadcast)

        Label("What is happening")
        SeverityTiles(selected = vm.selectedSeverity, onSelect = vm::selectSeverity)

        Button(
            onClick = vm::raiseSos,
            modifier = Modifier
                .fillMaxWidth()
                .height(SOS_BUTTON_HEIGHT)
                .semantics {
                    contentDescription =
                        "Send S O S. Reports ${vm.selectedSeverity.name.lowercase().replace('_', ' ')} to every phone nearby."
                },
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
        ) {
            Text(
                "SEND SOS",
                style = MaterialTheme.typography.displayLarge,
                textAlign = TextAlign.Center,
            )
        }

        vm.lastSos?.let { sos -> SosReceipt(sos.severity, vm.lastSosBroadcast) }

        // Only after an SOS. Before one, these two controls would be clutter competing with
        // the button; after one, they are the only useful things left to do while waiting.
        if (vm.lastSos != null) {
            Label("Add evidence, without typing")
            EvidenceRow(
                cameraOn = cameraOn,
                micOn = micOn,
                recording = camera.isRecording,
                onRecord = {
                    if (camera.isRecording) camera.stopRecording()
                    else camera.startRecording(lifecycleOwner)
                },
                onSpeak = {
                    voice.listen(
                        onResult = { heard -> voice.speak("Recorded: $heard") },
                        onError = { why -> voice.speak(why) },
                    )
                },
            )
        }

        if (missing.isNotEmpty()) {
            PermissionCard(
                missingCount = missing.size,
                onGrant = { grantAll.launch(missing.toTypedArray()) },
            )
        }

        SensorLine(gpsOn = gpsOn, micOn = micOn, cameraOn = cameraOn)

        HorizontalDivider()

        var showDetails by remember { mutableStateOf(false) }
        TextButton(
            onClick = { showDetails = !showDetails },
            modifier = Modifier.heightIn(min = MIN_TOUCH),
        ) {
            Text(if (showDetails) "Hide details" else "Show details")
        }

        if (showDetails) {
            val ex = vm.currentExplanation()
            Label("Status")
            Text("${ex.state.name}  ·  ${pct(ex.score)}", fontWeight = FontWeight.Bold)

            Label("Why")
            Text(ex.reason, style = MaterialTheme.typography.bodyMedium)
            MetricRow("score", pct(ex.score))
            MetricRow("baseline", pct(ex.baseline))
            MetricRow("last signal", pct(ex.lastSignal))
            Text(
                "no AI at this layer — a moving average and two thresholds",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Label("Sensory signal (demo)")
            var value by remember { mutableFloatStateOf(0f) }
            Slider(
                value = value,
                onValueChange = { value = it; vm.feedSignal(it.toDouble()) },
                valueRange = 0f..1f,
            )
        }
    }
}

/**
 * The one line that says whether this phone is actually part of a mesh.
 *
 * It is at the top and it is large because the alternative — a user who believes help was
 * called when nothing left the phone — is the worst failure this screen can have.
 */
@Composable
private fun MeshBand(live: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (live) scheme.surfaceVariant else scheme.error)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            if (live) "MESH LIVE" else "MESH DOWN — nothing is being sent",
            style = MaterialTheme.typography.titleMedium,
            color = if (live) scheme.onSurfaceVariant else scheme.onError,
        )
    }
}

/**
 * Three tiles instead of a row of small radio buttons.
 *
 * Each is [SEVERITY_TILE_HEIGHT] tall and they are separated by a real gap, because adjacent
 * targets that are only just large enough are still a mis-tap waiting to happen. The chosen
 * one is filled *and* prefixed with a marker — never colour alone.
 */
@Composable
private fun SeverityTiles(selected: Severity, onSelect: (Severity) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for ((severity, label) in severityChoices) {
            val chosen = severity == selected
            val scheme = MaterialTheme.colorScheme
            Button(
                onClick = { onSelect(severity) },
                modifier = Modifier
                    .weight(1f)
                    .height(SEVERITY_TILE_HEIGHT)
                    .semantics { contentDescription = if (chosen) "$label, selected" else label },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (chosen) scheme.primary else scheme.surfaceVariant,
                    contentColor = if (chosen) scheme.onPrimary else scheme.onSurfaceVariant,
                ),
            ) {
                Text(
                    if (chosen) "• $label" else label,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** What actually happened, in words, at a size that can be read at arm's length. */
@Composable
private fun SosReceipt(severity: Severity, broadcast: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (broadcast) scheme.surfaceVariant else scheme.error,
            contentColor = if (broadcast) scheme.onSurfaceVariant else scheme.onError,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (broadcast) "SENT" else "NOT SENT",
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                if (broadcast) {
                    "${severity.name.lowercase().replace('_', ' ')} — every phone in range is relaying it"
                } else {
                    "the mesh service is not running, so nothing left this phone"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * Two controls, both of which take a press and no words.
 *
 * A disabled control still says why it is disabled. "Camera off" with a permission prompt
 * behind it is information; a greyed-out button with no explanation is a dead end.
 */
@Composable
private fun EvidenceRow(
    cameraOn: Boolean,
    micOn: Boolean,
    recording: Boolean,
    onRecord: () -> Unit,
    onSpeak: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = onRecord,
            enabled = cameraOn,
            modifier = Modifier.weight(1f).height(EVIDENCE_BUTTON_HEIGHT),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(
                when {
                    !cameraOn -> "Camera off"
                    recording -> "Stop recording"
                    else -> "Record"
                },
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
        OutlinedButton(
            onClick = onSpeak,
            enabled = micOn,
            modifier = Modifier.weight(1f).height(EVIDENCE_BUTTON_HEIGHT),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(
                if (micOn) "Speak" else "Mic off",
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * One prompt for everything still ungranted, rather than three separate nags.
 *
 * The wording is deliberate about what declining costs. Nothing in this list is required to
 * send an SOS, and telling someone that up front is what makes the ask reasonable — see
 * [MeshPermissions.allOptionalPermissions].
 */
@Composable
private fun PermissionCard(missingCount: Int, onGrant: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Turn on $missingCount more sensor${if (missingCount == 1) "" else "s"}", style = MaterialTheme.typography.titleMedium)
            Text(
                "Location, microphone and camera each add evidence to a report. " +
                    "None of them is needed to send one.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onGrant,
                modifier = Modifier.fillMaxWidth().heightIn(min = MIN_TOUCH),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("Turn them on", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** A single honest line about which sensors are contributing, instead of three prompt rows. */
@Composable
private fun SensorLine(gpsOn: Boolean, micOn: Boolean, cameraOn: Boolean) {
    val on = buildList {
        if (gpsOn) add("GPS")
        if (micOn) add("microphone")
        if (cameraOn) add("camera")
    }
    Text(
        if (on.isEmpty()) {
            "No optional sensors on. An SOS still sends, carrying severity and hop distance."
        } else {
            "Adding evidence: " + on.joinToString(", ") + "."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MetricRow(key: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        Arrangement.SpaceBetween,
        Alignment.CenterVertically,
    ) {
        Text(key, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
    }
}

/** Nearly four times Android's 48dp minimum: the target is someone who cannot aim. */
private val SOS_BUTTON_HEIGHT = 180.dp

private val SEVERITY_TILE_HEIGHT = 72.dp
private val EVIDENCE_BUTTON_HEIGHT = 64.dp

/** Android's documented floor. Nothing tappable on this screen is smaller. */
private val MIN_TOUCH = 48.dp

private val severityChoices = listOf(
    Severity.DROWNING_IMMINENT to "drowning",
    Severity.STRUCTURAL_ENTRAPMENT to "trapped",
    Severity.OTHER to "other",
)
