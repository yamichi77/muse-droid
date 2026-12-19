// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/** One in-process runtime with observable connection state and a graceful stop. */
class GadgetService : Service() {
    companion object {
        private const val CHANNEL = "gadget"
        private const val NOTIFICATION_ID = 1
        private var instance = WeakReference<GadgetService>(null)
        // A new service can be created while the previous Python loop is still unwinding.
        private val runs = Executors.newSingleThreadExecutor { Thread(it, "musegadget") }
        private val main = Handler(Looper.getMainLooper())
        @Volatile var lastState = "stopped"
            private set
        var clearingRegistration = false
            private set
        private var setupTransport: BleTransport? = null

        private fun canEditRegistration() = !clearingRegistration && instance.get() == null &&
            DeviceBridge.current == null && lastState in setOf("stopped", "error")

        // Enqueue on the main thread, alongside service starts and forgetRegistration.
        // A slow save must finish before a later erase, even after the setup screen closes.
        internal fun queueRegistration(ble: BleTransport? = null, work: () -> Unit): Boolean {
            if (!canEditRegistration()) return false
            setupTransport?.cancel()
            setupTransport = ble
            runs.execute {
                try {
                    work()
                } finally {
                    if (ble != null) main.post { if (setupTransport === ble) setupTransport = null }
                }
            }
            return true
        }

        // Serialize unpairing with the previous Python loop, even after Android has
        // destroyed the service. A recreated dashboard sees the same in-progress state.
        fun forgetRegistration(context: Context): Boolean {
            if (!canEditRegistration()) return false
            val app = context.applicationContext
            clearingRegistration = true
            setupTransport?.cancel()
            runs.execute {
                val ok = runCatching {
                    DeviceBridge.clearNotices(app, removeReceipt = true)
                    AutoShare.reset(app)
                    Startup.ensurePython(app)
                    Python.getInstance().getModule("androidtv.pairing").callAttr("reset_pairing", app.filesDir.absolutePath)
                    MuseAvatar.clear(app)
                    val key = File(app.filesDir, "musegadget/sdk_token")
                    (!key.exists() || key.delete()) && !File(app.filesDir, "musegadget/pairing.json").exists()
                }.getOrDefault(false)
                main.post {
                    clearingRegistration = false
                    if (ok) lastState = "stopped"
                    DeviceBridge.dashboard.get()?.refresh()
                    Toast.makeText(app, if (ok) "端末の登録情報を消去しました" else "登録情報を消去できませんでした。状態を確認してください", Toast.LENGTH_LONG).show()
                }
            }
            return true
        }

        fun start(context: Context): Boolean {
            if (clearingRegistration) return false
            return try {
                val intent = Intent(context, GadgetService::class.java)
                context.startForegroundService(intent)
                true
            } catch (_: RuntimeException) {
                Toast.makeText(context, R.string.service_start_failed, Toast.LENGTH_LONG).show()
                false
            }
        }
        fun stop(context: Context) { context.stopService(Intent(context, GadgetService::class.java)) }
        fun refreshSharing() { instance.get()?.foreground() }
        fun readyFor(kind: String): Boolean {
            val service = instance.get() ?: return false
            val flag = AutoShare.flag(kind)
            return !service.destroyed && service.lastType >= 0 && service.lastType and flag == flag
        }
        fun connectionChanged(state: String) { instance.get()?.setState(state) }
        const val ACTION_HANG_UP = "io.github.yamichi77.musedroid.action.HANG_UP"

        // PendingIntent identity includes the identifier. An extra alone could be overwritten on redial.
        internal fun hangUpIntent(context: Context, callId: String): Intent =
            Intent(context, GadgetService::class.java).setAction(ACTION_HANG_UP).setIdentifier(callId)

        internal fun handleHangUp(intent: Intent?): Boolean {
            if (intent?.action != ACTION_HANG_UP) return false
            // Also consume old, unscoped notifications without starting the service or ending a call.
            intent.identifier?.let { CallSession.hangUp(expectedCallId = it) }
            return true
        }

        /** Adds the microphone type and the in-call notification while a call runs, and removes them after. */
        fun microphoneActive(active: Boolean) {
            main.post { apply(active, if (active) CallSession.liveCallId() else null) }
        }

        /** Level-triggered: reads the call's state when it runs, so a stale "off" cannot undo a newer call. */
        internal fun callStateChanged() {
            main.post {
                val id = CallSession.liveCallId()
                apply(id != null, id)
            }
        }

        private fun apply(active: Boolean, id: String?) {
            instance.get()?.let {
                // A remote end and a redial can both precede this main-thread update.
                if (it.inCall == active && it.callId == id) return@let
                it.inCall = active
                it.callId = id
                if (active) micRefused = false
                it.foreground()
            }
        }

        /** The system refused the microphone service type during the current call. */
        @Volatile var micRefused = false
            private set

        /** True when the in-call notification can actually be seen: notifications allowed and its channel not blocked. */
        fun notificationsVisible(context: Context): Boolean = notificationCheck(context)

        /** Tests only: revoking the permission restarts the app's process, so a test swaps the answer instead. */
        @Volatile internal var notificationCheck: (Context) -> Boolean = ::systemNotificationsVisible

        private fun systemNotificationsVisible(context: Context): Boolean {
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (!manager.areNotificationsEnabled()) return false
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            return true
        }

        /** The system's startForeground with a type (API 29+); tests swap it to make the system refuse a type change. */
        @Volatile internal var startForegroundTyped: (GadgetService, Int, Notification, Int) -> Unit =
            { s, id, n, t -> s.startForeground(id, n, t) }
        /** Tests only: the foreground type last given to the system, or -1 when the service is not running. */
        internal fun foregroundTypeForTest(): Int {
            val service = instance.get() ?: return -1
            return service.foregroundServiceType
        }
        fun playbackActive(active: Boolean, source: String = "media") {
            main.post {
                instance.get()?.let {
                    val changed = if (active) it.playing.add(source) else it.playing.remove(source)
                    if (changed) it.foreground()
                }
            }
        }
    }
    private var bridge: DeviceBridge? = null
    private var state = "starting"
    private val playing = mutableSetOf<String>()
    private var inCall = false
    private var callId: String? = null
    private var lastType = -1
    @Volatile private var destroyed = false
    @Volatile private var runtime: PyObject? = null

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        lastState = "starting"
        foreground()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        if (clearingRegistration || intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (handleHangUp(intent)) {
            if (bridge == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (bridge == null) {
            setupTransport?.cancel()
            val device = DeviceBridge(application)
            bridge = device
            runs.execute { runLoop(device) }
        }
        return START_NOT_STICKY
    }
    private fun runLoop(device: DeviceBridge) {
        var failed = false
        try {
            if (destroyed) return
            Startup.ensurePython(applicationContext)
            if (destroyed) return
            val module = Python.getInstance().getModule("androidtv.service")
            module.callAttr("prepare_start")
            runtime = module
            if (destroyed) return
            val (proxy, noProxy) = ProxyEnv.current(applicationContext)
            if (destroyed) return
            module.callAttr("main", filesDir.absolutePath, cacheDir.absolutePath,
                "MuseDroid · ${Build.MODEL}", device, proxy, noProxy)
        } catch (e: Exception) {
            if (destroyed) return
            failed = true
            // Stack traces can embed command parameters. Report the class only.
            Log.e("GadgetService", "Runtime stopped: ${e.javaClass.simpleName}")
        } finally {
            runtime = null
            main.post {
                if (destroyed || bridge !== device) return@post
                if (failed) setState("error")
                // All start IDs on this instance share one runtime. Its first ID can be stale.
                stopSelf()
            }
        }
    }
    private fun setState(value: String) {
        if (state == value || destroyed) return
        state = value
        lastState = value
        foreground()
    }
    private fun foreground() {
        if (destroyed) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            if (lastType < 0) manager.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
            val required = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                if (playing.isEmpty()) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            val requestedMic = if (inCall && !micRefused) mic else 0
            val enabled = AutoShare.kinds.filter { AutoShare.enabled(this, it) }
            val sharing = enabled.fold(0) { flags, kind -> flags or AutoShare.flag(kind) }
            val retained = if (lastType < 0) 0 else lastType and sharing

            // Android may refuse several while-in-use types at once. Keep the existing grants
            // where possible, then fall back to the connection without the refused capabilities.
            val subsets = linkedSetOf(sharing, retained)
            enabled.mapTo(subsets) { AutoShare.flag(it) }
            subsets.remove(0)
            subsets.add(0)
            val options = linkedSetOf<Int>()
            if (requestedMic != 0) subsets.mapTo(options) { requestedMic or it }
            options.addAll(subsets)
            for (extra in options) {
                val type = required or extra
                val note = buildNotification(enabled.filter { type and AutoShare.flag(it) == AutoShare.flag(it) })
                if (type == lastType) {
                    manager.notify(NOTIFICATION_ID, note)
                } else {
                    try {
                        startForegroundTyped(this, NOTIFICATION_ID, note, type)
                        lastType = type
                    } catch (e: RuntimeException) {
                        if (extra != 0) continue
                        // Even dropping the mic after a call can be refused in the background.
                        // The old foreground service is still running. Retry on its next refresh.
                        if (lastType < 0 || lastType and mic == 0) throw e
                        manager.notify(NOTIFICATION_ID, note)
                    }
                }
                if (requestedMic != 0 && type and mic == 0) micRefused = true
                return
            }
        } catch (_: RuntimeException) {
            state = "error"
            lastState = "error"
            destroyed = true
            Toast.makeText(this, R.string.service_start_failed, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }
    private fun buildNotification(enabled: List<String>): Notification {
        val title = getString(R.string.notif_channel)
        @Suppress("DEPRECATION")
        val builder = Notification.Builder(this, CHANNEL)
        MuseAvatar.icon?.let { builder.setLargeIcon(it) }
        val sharing = enabled.joinToString("・") { AutoShare.label(it) }
        if (sharing.isNotEmpty()) builder.setSubText("依頼時に自動送信：$sharing")
        val label = when (state) {
            "connected" -> R.string.notif_connected
            "unpaired" -> R.string.service_unpaired
            "reconnecting" -> R.string.service_reconnecting
            "error" -> R.string.service_error
            "stopped", "stopping" -> R.string.service_stopped
            else -> R.string.service_connecting
        }
        val id = callId
        if (id != null) {
            val open = PendingIntent.getActivity(this, 1, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val hang = PendingIntent.getService(this, 2, hangUpIntent(this, id), PendingIntent.FLAG_IMMUTABLE)
            // Android 14+ lets the user swipe this away while the microphone stays open: that hangs up, as Hang up does.
            return builder.setContentTitle(title).setContentText(getString(R.string.notif_in_call)).setContentIntent(open).setDeleteIntent(hang)
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), getString(R.string.call_hang_up), hang).build())
                .setSmallIcon(R.drawable.note_icon).setOngoing(true).build()
        }
        val pending = PendingIntent.getActivity(this, 0, Intent(this, ControlActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 3, Intent(this, GadgetService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_delete), "停止", stop).build())
            .setContentTitle(title).setContentText(getString(label)).setContentIntent(pending)
            .setSmallIcon(R.drawable.note_icon).setOngoing(true).build()
    }
    override fun onDestroy() {
        CallSession.hangUp("service_stopped")
        destroyed = true
        if (state != "error") lastState = "stopped"
        try { runtime?.callAttr("stop") } catch (_: Exception) { }
        bridge?.close()
        bridge = null
        if (instance.get() === this) instance.clear()
        super.onDestroy()
    }
}
