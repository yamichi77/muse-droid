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
import com.chaquo.python.Python
import java.lang.ref.WeakReference

/** One in-process runtime with observable connection state and a graceful stop. */
class GadgetService : Service() {
    companion object {
        private const val CHANNEL = "gadget"
        private const val NOTIFICATION_ID = 1
        private var instance = WeakReference<GadgetService>(null)
        @Volatile private var runner: Thread? = null
        @Volatile var lastState = "stopped"
            private set

        fun start(context: Context): Boolean = try {
            val intent = Intent(context, GadgetService::class.java)
            context.startForegroundService(intent)
            true
        } catch (_: RuntimeException) {
            Toast.makeText(context, R.string.service_start_failed, Toast.LENGTH_LONG).show()
            false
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

        /** Adds the microphone type and the in-call notification while a call runs, and removes them after. */
        fun microphoneActive(active: Boolean) {
            Handler(Looper.getMainLooper()).post { apply(active) }
        }

        /** Level-triggered: reads the call's state when it runs, so a stale "off" cannot undo a newer call. */
        internal fun callStateChanged() {
            Handler(Looper.getMainLooper()).post { apply(CallSession.isLive()) }
        }

        private fun apply(active: Boolean) {
            instance.get()?.let {
                if (it.inCall == active) return@let
                it.inCall = active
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
            Handler(Looper.getMainLooper()).post {
                instance.get()?.let {
                    if (active) it.playing.add(source) else it.playing.remove(source)
                    it.foreground()
                }
            }
        }
    }
    private var bridge: DeviceBridge? = null
    private var state = "starting"
    private val playing = mutableSetOf<String>()
    private var inCall = false
    private var lastType = -1
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        lastState = "starting"
        foreground()
        if (!destroyed && runner?.isAlive != true) bridge = DeviceBridge(application)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_HANG_UP) {
            CallSession.hangUp()
            return START_NOT_STICKY
        }
        if (bridge == null) {
            setState("stopping")
            Handler(Looper.getMainLooper()).postDelayed({
                if (!destroyed) {
                    if (runner?.isAlive == true) onStartCommand(intent, flags, startId)
                    else { bridge = DeviceBridge(application); onStartCommand(intent, flags, startId) }
                }
            }, 250)
            return START_NOT_STICKY
        }
        if (runner?.isAlive != true) {
            runner = Thread({ runLoop(startId) }, "musegadget").apply { start() }
        } else if (DeviceBridge.current !== bridge) {
            setState("stopping")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    private fun runLoop(startId: Int) {
        try {
            Startup.ensurePython(applicationContext)
            if (destroyed) return
            val module = Python.getInstance().getModule("androidtv.service")
            module.callAttr("prepare_start")
            if (destroyed) { module.callAttr("stop"); return }
            val (proxy, noProxy) = ProxyEnv.current(applicationContext)
            module.callAttr("main", filesDir.absolutePath, cacheDir.absolutePath,
                "MuseDroid · ${Build.MODEL}", bridge, proxy, noProxy)
        } catch (e: Exception) {
            if (destroyed) return
            state = "error"
            lastState = "error"
            // Stack traces can embed command parameters. Report the class only.
            Log.e("GadgetService", "Runtime stopped: ${e.javaClass.simpleName}")
            Handler(Looper.getMainLooper()).post { setState("error") }
        } finally {
            stopSelf(startId)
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
            val note = buildNotification()
            run {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    if (playing.isEmpty()) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (Build.VERSION.SDK_INT >= 30 && inCall && !micRefused) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                val base = type
                for (kind in AutoShare.kinds) if (AutoShare.enabled(this, kind)) type = type or AutoShare.flag(kind)
                if (type == lastType) {
                    // Same type set: only the text changed. Asking again could be refused while in the background.
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, note)
                } else {
                    try {
                        startForegroundTyped(this, NOTIFICATION_ID, note, type)
                        lastType = type
                    } catch (e: RuntimeException) {
                        if (type != base && (lastType < 0 || (lastType and (type xor base)) != (type xor base))) {
                            // A missing while-in-use privilege must not stop the Muse connection.
                            startForegroundTyped(this, NOTIFICATION_ID, note, base)
                            lastType = base
                            return
                        }
                        val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                        if (type and mic != 0) {
                            // The system refuses the microphone type when the app is not visible or lacks the permission.
                            // That must not take the service down: carry on without it, and let the screen know so a
                            // phone hangs up when it is left, as a TV does.
                            Log.w("GadgetService", "Microphone service type refused: ${e.javaClass.simpleName}")
                            micRefused = true
                            val without = type and mic.inv()
                            startForegroundTyped(this, NOTIFICATION_ID, note, without)
                            lastType = without
                        } else if (lastType >= 0 && lastType and mic != 0) {
                            // Dropping the microphone type after a call can be refused too while the app is in the
                            // background. The service is still in the foreground with its old type: keep it running,
                            // show the new text, and let the next refresh try the type again.
                            Log.w("GadgetService", "Service type change refused: ${e.javaClass.simpleName}")
                            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, note)
                        } else throw e
                    }
                }
            }
        } catch (_: RuntimeException) {
            state = "error"
            lastState = "error"
            destroyed = true
            Toast.makeText(this, R.string.service_start_failed, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }
    private fun buildNotification(): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val title = getString(R.string.notif_channel)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        @Suppress("DEPRECATION")
        val builder = Notification.Builder(this, CHANNEL)
        MuseAvatar.image?.let { builder.setLargeIcon(MuseAvatar.iconBitmap(it)) }
        val sharing = AutoShare.kinds.filter { AutoShare.enabled(this, it) }.joinToString("・") { AutoShare.label(it) }
        if (sharing.isNotEmpty()) builder.setSubText("依頼時に自動送信：$sharing")
        val label = when (state) {
            "connected" -> R.string.notif_connected
            "unpaired" -> R.string.service_unpaired
            "reconnecting" -> R.string.service_reconnecting
            "error" -> R.string.service_error
            "stopped", "stopping" -> R.string.service_stopped
            else -> R.string.service_connecting
        }
        if (inCall) {
            val open = PendingIntent.getActivity(this, 1, Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val hang = PendingIntent.getService(this, 2, Intent(this, GadgetService::class.java).setAction(ACTION_HANG_UP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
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
        try { if (bridge != null && Python.isStarted()) Python.getInstance().getModule("androidtv.service").callAttr("stop") } catch (_: Exception) { }
        bridge?.close()
        bridge = null
        if (instance.get() === this) instance.clear()
        super.onDestroy()
    }
}
