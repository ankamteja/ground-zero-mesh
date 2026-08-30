package org.groundzero.mesh.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.LifecycleService
import org.groundzero.mesh.agent.NodeAgent
import org.groundzero.mesh.app.NodeIdStore
import org.groundzero.mesh.app.gateway.GatewayController
import org.groundzero.mesh.app.mesh.MeshStack
import org.groundzero.mesh.app.transport.GossipOriginTransport
import org.groundzero.mesh.app.transport.LanRelayTransport
import org.groundzero.mesh.app.transport.NearbyTransport
import org.groundzero.mesh.app.transport.RadioTransport
import org.groundzero.mesh.app.node.MeshRole
import org.groundzero.mesh.app.node.RelayHostStore
import org.groundzero.mesh.app.node.GatewayStore
import org.groundzero.mesh.app.node.RoleStore
import org.groundzero.mesh.app.permissions.MeshPermissions
import org.groundzero.mesh.app.power.BatteryBridge
import org.groundzero.mesh.app.sensors.AudioBridge
import org.groundzero.mesh.app.sensors.CameraBridge
import org.groundzero.mesh.app.sensors.GpsBridge
import org.groundzero.mesh.app.sensors.SensorBridge
import org.groundzero.mesh.app.transport.StoreAndForward
import org.groundzero.mesh.propagation.Envelope
import org.groundzero.mesh.propagation.Gossip
import org.groundzero.mesh.power.PowerPolicy
import org.groundzero.mesh.propagation.NodeId
import org.groundzero.mesh.transport.TcpTransport

/**
 * Keeps the mesh alive with the screen off.
 *
 * A phone that stops advertising/scanning when it sleeps is invisible to the mesh. This
 * service runs foreground (see [enterForeground] — the `microphone` and `location` types are
 * what let [AudioBridge] and [GpsBridge] keep delivering with the app in the background) and
 * holds a partial wake lock so the radios keep working. On OEM-throttled devices, also keep the app in the foreground
 * during a demo — the wake lock is necessary, not always sufficient.
 *
 * It also owns the mesh stack: the transport, [Gossip], and the [NodeAgent] wired together
 * and published through [MeshStack] for the UI and the gateway server to borrow.
 *
 * **Known gap:** [NodeAgent.livenessTick] is not driven. It expects a
 * `MutableMap<NodeId, Peer>`, and the app keeps peers in [org.groundzero.mesh.app.transport.PeerTable]
 * instead; that table's own `decayTick` runs in [maintenance], so peers still decay and go
 * SILENT on time. The agent's copy of that concern is simply unused here.
 */
class MeshForegroundService : LifecycleService() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var transport: RadioTransport? = null
    private var sensors: SensorBridge? = null
    private var gps: GpsBridge? = null
    private var audio: AudioBridge? = null
    private var camera: CameraBridge? = null
    private var battery: BatteryBridge? = null
    val storeAndForward = StoreAndForward()

    private val maintenance = object : Runnable {
        override fun run() {
            transport?.peers?.decayTick()
            storeAndForward.sweep()
            handler.postDelayed(this, MAINTENANCE_INTERVAL_MS)
        }
    }

    /**
     * The agent's own cadence. Separate from [maintenance] on purpose — sensing, talking and
     * peer upkeep are independently tunable in [NodeAgent], and merging them here would
     * rebuild the lockstep loop that class exists to avoid.
     *
     * A calm node's heartbeat emits nothing, so this ticker is nearly free when there is
     * nothing to say.
     */
    private val heartbeat = object : Runnable {
        override fun run() {
            MeshStack.heartbeatTick()
            handler.postDelayed(this, NodeAgent.HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        enterForeground()

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false); acquire() }

        val localId = NodeIdStore.get(this)
        val radio = buildRadio(localId)
        transport = radio

        val clock = { System.currentTimeMillis() }
        val gossip = Gossip(radio, clockMs = clock)
        val agent = NodeAgent(
            nodeId = localId,
            saltFingerprint = NodeIdStore.saltFingerprint(localId),
            // TODO: a responder-entered zone. Localisation is not solved, and a fabricated
            // coordinate here would read as solved on the dashboard.
            addressZone = Envelope.UNSET_ZONE,
            transport = GossipOriginTransport(radio, gossip) { envelope, frame ->
                storeAndForward.offer(envelope.addressZone, envelope.dedupKey, frame)
            },
            clockMs = clock,
        )
        MeshStack.install(gossip, agent, clock, storeAndForward, radio.peers)

        radio.onReceive { from, frame -> MeshStack.ingest(frame, from) }
        radio.onPeerConnected { peer -> replayTo(radio, peer) }
        radio.start()

        // Built before the sensor bridge because the bridge pulls from both on every tick.
        val microphone = AudioBridge(this)
        audio = microphone

        val batteryReader = BatteryBridge(this)
        battery = batteryReader

        // The camera's own power rule, and it is stricter than the model's: the camera draws
        // several times what a generation does per second it is open, and unlike the model it
        // cannot be made shorter. Below the hard floor, on a fatal battery, or when the
        // platform is throttling, the burst simply does not happen and the vision slots stay
        // zero — which the vector already treats as "no claim" rather than "nothing there".
        val lens = CameraBridge(this) {
            val now = batteryReader.read()
            !now.health.fatal &&
                (now.thermalSeverity ?: 0) < PowerPolicy.THERMAL_DENY_AT &&
                (now.temperatureC ?: 0.0) < PowerPolicy.THERMAL_DENY_C &&
                (now.charging || now.percent >= PowerPolicy.HARD_FLOOR_PERCENT)
        }
        camera = lens

        sensors = SensorBridge(
            context = this,
            handler = handler,
            audio = { microphone.latest },
            vision = { lens.latest },
            // A window opening is the one moment a frame is worth the battery. `this` is the
            // LifecycleOwner: the burst is bound to the service's lifecycle, so it survives
            // the screen going off and dies with the service rather than with a screen.
            onWindowOpened = { lens.captureBurst(this) },
        )
        gps = GpsBridge(this) { lat, lon -> MeshStack.updateGpsFix(lat, lon) }
        // Restore the role the responder had picked before this instance existed — MeshStack
        // otherwise comes up as NODE regardless of what the (possibly still-running) UI shows.
        MeshStack.setRole(RoleStore.get(this))
        MeshStack.onRoleChange { applyRole(it) }
        applyRole(MeshStack.currentRole())

        handler.postDelayed(maintenance, MAINTENANCE_INTERVAL_MS)
        handler.postDelayed(heartbeat, NodeAgent.HEARTBEAT_INTERVAL_MS)
        Log.i(TAG, "mesh service up as $localId")
    }

    /**
     * [NearbyTransport], or — when [RelayHostStore] holds a host — [LanRelayTransport]
     * pointed at a laptop running `:core:runRelay` instead. The two are interchangeable
     * from here down: everything else in this class only ever holds a [RadioTransport].
     */
    private fun buildRadio(localId: NodeId): RadioTransport {
        val relayHost = RelayHostStore.get(this)
        if (relayHost.isBlank()) return NearbyTransport(this, localId)
        val (host, port) = parseRelayHost(relayHost)
        Log.i(TAG, "LAN relay mode: connecting to $host:$port instead of Nearby")
        return LanRelayTransport(TcpTransport(host, port, localId))
    }

    /** `host` or `host:port`; an unparseable or missing port falls back to
     *  [RelayHostStore.DEFAULT_PORT] rather than refusing to start. */
    private fun parseRelayHost(raw: String): Pair<String, Int> {
        val colon = raw.lastIndexOf(':')
        val port = if (colon >= 0) raw.substring(colon + 1).toIntOrNull() else null
        return if (port == null) raw to RelayHostStore.DEFAULT_PORT
        else raw.substring(0, colon) to port
    }

    /**
     * Hand a reconnected peer what it missed.
     *
     * The peer cannot ask for this: it does not know what it did not hear. The receiver's
     * gossip layer drops anything it already holds, so an over-generous replay costs one
     * frame per report rather than a flood.
     */
    private fun replayTo(radio: RadioTransport, peer: NodeId) {
        val frames = MeshStack.bufferedFrames()
        if (frames.isEmpty()) return
        frames.forEach { runCatching { radio.send(it, peer) } }
        Log.i(TAG, "replayed ${frames.size} buffered frame(s) to $peer")
    }

    /**
     * Start and stop what the role actually needs.
     *
     * Only a NODE senses: a RELAY left in a stairwell should spend its battery carrying other
     * people's reports, and a GATEWAY is a responder's phone at the perimeter rather than a
     * casualty's. Gossip keeps running in every role — a phone that stops relaying has left
     * the mesh.
     */
    private fun applyRole(role: MeshRole) {
        if (role == MeshRole.NODE) {
            audio?.start()
            sensors?.start()
            gps?.start()
        } else {
            sensors?.stop()
            gps?.stop()
            // A relay in a stairwell has no business holding the microphone open: it cannot
            // originate a report, so nothing downstream could ever read what it heard.
            audio?.stop()
            // Same argument, and it matters more here: a camera left bound in a relay role
            // would be the largest draw in the app, spent on frames nothing reads.
            camera?.stop()
        }
        // The board is part of the gateway role, not just of a screen someone is looking at.
        // GatewayController.start used to be reachable only from ResponderScreen's button, so
        // a reclaimed process came back relaying but serving nothing while the phone still
        // read "responder" — see GatewayStore.
        if (role == MeshRole.GATEWAY && GatewayStore.isServing(this)) {
            GatewayController.start(this, clusterSource = MeshStack::rankedBoard)
        } else if (role != MeshRole.GATEWAY) {
            // Intent is deliberately not cleared: returning to the role resumes serving
            // rather than making the responder ask for the board twice.
            GatewayController.stop()
        }
        RoleStore.set(this, role)
        Log.i(TAG, "role is now $role")
    }

    /**
     * Also the retry point for a GPS permission granted after the service was already
     * running — and, since the microphone landed, for a `RECORD_AUDIO` grant too:
     * [GpsBridge.start] and [AudioBridge.start] both silently do nothing the first time if
     * their permission is missing, and `MeshForegroundService.start(context)` is what the victim
     * screen's own permission-grant callback calls (mirroring the same nudge
     * `MainActivity` already does for the Nearby permissions) — so `onStartCommand` runs
     * again and gets another shot at it. Cheap: [GpsBridge.start] no-ops if already running.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Re-promote *before* starting the bridges. A grant that arrived after onCreate
        // widens the type mask, and on 14+ the mask — not the permission on its own — is what
        // decides whether location and audio keep being delivered once the app is no longer
        // in front. Starting the bridge without widening the mask first is exactly the
        // failure this method is supposed to repair. Re-calling startForeground on an already
        // foreground service is the documented way to change its type; it is otherwise a
        // no-op that refreshes the same notification.
        enterForeground()
        if (MeshStack.currentRole() == MeshRole.NODE) {
            gps?.start()
            // Same retry path, same reason: the victim screen can grant the microphone after
            // the service is already up, and both bridges no-op when already running.
            audio?.start()
        }
        return START_STICKY
    }

    /**
     * Go foreground with the types this device has actually granted.
     *
     * `connectedDevice` is unconditional — it is the mesh itself, and without it there is no
     * reason for this service to exist. `microphone` and `location` are added only when their
     * runtime permission is held, because on 14+ promoting with a type whose permission is
     * missing throws `SecurityException` and takes the whole service down with it. Both are
     * optional features by design (see [MeshPermissions.LOCATION_PERMISSION]), so a declined
     * grant must cost exactly that feature and nothing else.
     *
     * Below 14 the two-argument call applies the manifest's declared types and enforces no
     * permission at promotion time, so the union there is both correct and safe.
     */
    private fun enterForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification)
            return
        }
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (MeshPermissions.microphoneGranted(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (MeshPermissions.locationGranted(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        if (MeshPermissions.cameraGranted(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        startForeground(NOTIF_ID, notification, types)
    }

    override fun onDestroy() {
        handler.removeCallbacks(maintenance)
        handler.removeCallbacks(heartbeat)
        sensors?.stop()
        sensors = null
        gps?.stop()
        gps = null
        audio?.stop()
        audio = null
        camera?.stop()
        camera = null
        battery = null
        MeshStack.onRoleChange(null)
        MeshStack.clear()
        transport?.stop()
        transport = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Mesh", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Keeps offline peer discovery running"
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Ground-Zero Mesh")
            .setContentText("Discovering nearby nodes")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "MeshService"
        private const val CHANNEL_ID = "mesh"
        private const val NOTIF_ID = 1
        private const val WAKE_LOCK_TAG = "groundzero:mesh"
        private const val MAINTENANCE_INTERVAL_MS = 30_000L

        fun start(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MeshForegroundService::class.java))
        }
    }
}
