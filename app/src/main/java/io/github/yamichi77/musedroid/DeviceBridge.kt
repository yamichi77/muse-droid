package io.github.yamichi77.musedroid

import android.app.*
import android.content.*
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.os.*
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

class GadgetApplication : Application() {
    companion object {
        lateinit var app: Application
            private set
    }
    override fun onCreate() {
        super.onCreate()
        app = this
        val paired = File(filesDir, "musegadget/pairing.json").isFile
        DeviceBridge.clearNotices(this, removeReceipt = !paired)
        if (paired) AutoShare.kinds.forEach { AutoShare.enabled(this, it) }
        else AutoShare.ownerRemoved(this)
        MuseAvatar.loadAsync(this)
    }
}

data class Message(val title: String, val text: String, var shown: Boolean = false)

fun obj(vararg items: Pair<String, Any?>) = JSONObject().apply { items.forEach { put(it.first, it.second) } }
fun active() = when (GadgetService.lastState) {
    "connected", "unpaired", "reconnecting" -> true
    else -> false
}

class DeviceBridge(private val ctx: Application) {
    companion object {
        @Volatile var current: DeviceBridge? = null
            private set
        var dashboard = WeakReference<ControlActivity>(null)
        const val SESSION = 600_000L
        fun now() = SystemClock.elapsedRealtime()

        // Cards and pending requests are in memory only. Keep the last sharing
        // receipt across service restarts, but never across a change of owner.
        internal fun clearNotices(ctx: Context, removeReceipt: Boolean) {
            val manager = ctx.getSystemService(NotificationManager::class.java)
            val last = if (removeReceipt) 8 else 7
            for (id in 3..last) runCatching { manager.cancel(id) }
        }
    }
    private val avatarRefresh = java.util.concurrent.atomic.AtomicBoolean(false)
    fun requestAvatar() { avatarRefresh.set(true) }
    fun takeAvatarRefresh() = avatarRefresh.getAndSet(false)
    fun avatarRevision() = MuseAvatar.revision
    fun avatarStatus(state: String) { if (current === this) MuseAvatar.status = state }
    fun acceptAvatar(bytes: ByteArray, rev: String) = MuseAvatar.store(ctx,this,bytes,rev)
    private val main = Handler(Looper.getMainLooper())
    private val reader = Executors.newSingleThreadExecutor { Thread(it, "muse-reader") }
    private val pendingRead = AtomicReference<Future<*>?>()
    private val notices = ctx.getSystemService(NotificationManager::class.java)
    private val sensors = SensorHub(ctx) { kind, _ ->
        if (kind == "battery.low" && batteryAlert) post("端末のバッテリーが15%以下になりました。")
    }
    var batteryAlert = false
    var notificationAlert = false
    var notified = 0
    private var lastNotice = -60_000L
    var selected = ""
        private set
    private val prefs = ctx.getSharedPreferences("screen", Context.MODE_PRIVATE)
    var showEffects: Boolean
        get() = prefs.getBoolean("show_effects", true)
        set(value) {
            prefs.edit().putBoolean("show_effects", value).apply()
            if (!value) ScreenAccess.connected?.hideEffects()
        }
    val mode get() = prefs.getString("mode", "control") ?: "control"
    val sharing get() = mode != "off" && ScreenAccess.connected != null
    fun setMode(value: String) {
        SharingSettings.save(prefs) { putString("mode", value) }
        ScreenAccess.connected?.invalidateFrame()
    }
    // Reauthorizing the same PC must never revive a write held by the previous grant.
    internal class PcGrant(val until: Long) {
        val alive = AtomicBoolean(until > 0)
        val id: String = java.util.UUID.randomUUID().toString()
    }
    @Volatile internal var pcGrant = PcGrant(0)
        private set
    var adbUntil: Long
        get() = pcGrant.until
        set(value) {
            pcGrant.alive.set(false)
            pcGrant = PcGrant(value)
            speech.stopIfRevoked()
        }
    var allowAudio = false
    var card: Message? = null
    var request = ""
    // A dialog or a permission callback may outlive its original connection.
    internal class Review
    @Volatile internal var review = Review()
        private set
    internal fun canShare(ticket: Review) = ticket === review && current === this &&
        GadgetService.lastState == "connected" && unlocked
    @Volatile private var capture: AutoShare? = null
    @Volatile var autoState = "idle"
        private set
    fun cancelCapture(kind: String? = null) {
        val activeCapture = capture ?: return
        if (kind != null && activeCapture.kind != kind) return
        capture = null
        activeCapture.cancel()
        notices.cancel(7)
        autoState = if (autoState == "sending") "unconfirmed" else "cancelled"
    }
    private fun automatic(kind: String, session: AtomicBoolean?, checkActive: () -> Unit): JSONObject {
        requireAccess(unlocked && GadgetService.lastState == "connected", "unlock and connect first")
        requireAccess(GadgetService.readyFor(kind), "open MuseDroid and check permissions")
        val label = AutoShare.label(kind)
        val ticket = review
        val task = AutoShare(ctx) { canShare(ticket) && session?.get() != false }
        requireAccess(notifyOwner(7, "$label を取得中", "Muse の依頼で自動送信します", stop = true), "enable notifications")
        // Notification and permission checks may outlive the command. Once accepted,
        // acquisition has its own deadline but remains bound to this connection.
        try {
            requireAccess(task.authorized(), "device locked or disconnected")
            checkActive()
        } catch (e: Exception) {
            notices.cancel(7)
            throw e
        }
        capture = task
        autoState = "acquiring"
        fun finish(ok: Boolean) {
            if (capture !== task) return
            capture = null
            autoState = if (ok) "sent" else "unconfirmed"
            notices.cancel(7)
            notifyOwner(8, "$label の自動送信", if (ok) "Muse が受け付けました" else "送信を確認できませんでした")
        }
        task.start(kind) { text, jpeg ->
            if (capture === task) {
                if (text == null || !unlocked || current !== this || !AutoShare.enabled(ctx,kind) ||
                    GadgetService.lastState != "connected" || !notifyOwner(7, "$label を送信中", "送信先：Muse", stop = true) ||
                    !task.inTime()) {
                    finish(false)
                } else {
                    autoState = "sending"
                    send(text, jpeg, task, ticket, ::finish)
                }
            }
        }
        return obj("state" to autoState, "next" to "device.status")
    }
    var brightness = -1f
    @Volatile var lastResult = ""
    private val speech = SpeechPlayback(ctx, canSpeak = { current === this && allowAudio && unlocked })
    val speechState get() = speech.state
    private val notes = SharedNotes(File(ctx.filesDir, "shared_notes"))
    private val keyguard = ctx.getSystemService(KeyguardManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val unlocked get() = power.isInteractive && !keyguard.isDeviceLocked

    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                MuseAvatar.expireExportIfNeeded()
                return
            }
            ScreenAccess.connected?.invalidateFrame()
            adbUntil = 0
            stopSpeech()
            review = Review()
            cancelCapture()
            request = ""
            notices.cancel(4)
            notices.cancel(6)
        }
    }

    init {
        notices.createNotificationChannel(NotificationChannel("requests", "Museからのリクエスト", NotificationManager.IMPORTANCE_DEFAULT))
        ctx.registerReceiver(sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
        current = this
        sensors.sample()
    }

    fun selectApp(pkg: String) {
        ScreenAccess.connected?.invalidateFrame()
        notices.cancel(6)
        selected = pkg
        notified = 0
        notificationAlert = false
    }

    internal data class Launcher(val pkg: String, val label: String)

    // Loading another app's label can involve disk and Binder. Resolve once per package on a worker.
    internal fun launchers(userAppsOnly: Boolean = false): Sequence<Launcher> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .asSequence()
            .filter { it.activityInfo.packageName != ctx.packageName &&
                (!userAppsOnly || it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0) }
            .distinctBy { it.activityInfo.packageName }
            .map {
                if (Thread.currentThread().isInterrupted || current !== this) throw Denied("cancelled")
                Launcher(it.activityInfo.packageName, it.loadLabel(pm).toString())
            }
    }

    fun notificationPosted(pkg: String) {
        if (!notificationAlert || pkg != selected || current !== this) return
        notified++
        if (now() - lastNotice >= 60_000) {
            lastNotice = now()
            post("端末イベントです。選択したアプリ（$pkg）に新着通知がありました。本文は共有していません。")
        }
    }

    fun linkClosed() {
        main.post {
            if (current !== this) return@post
            speech.stopIfRevoked()
            if (GadgetService.lastState == "connected") changeState("reconnecting")
        }
    }

    fun updateState(state: String) {
        main.post {
            if (current === this) changeState(state)
        }
    }

    private fun changeState(state: String) {
        val previous = GadgetService.lastState
        if (previous == "connected" && state != "connected") {
            ScreenAccess.connected?.invalidateFrame()
            review = Review()
            cancelCapture()
            request = ""
            notices.cancel(4)
            notices.cancel(6)
            notificationAlert = false
            batteryAlert = false
        }
        if (state == "unpaired" && previous != state) {
            AutoShare.ownerRemoved(ctx)
            // A temporary disconnect keeps the portrait. A remote unpair removes it,
            // even if the owner never opens the local registration screen.
            if (MuseAvatar.image != null) MuseAvatar.loadAsync(ctx)
            if (previous == "connected" || previous == "reconnecting") {
                stopSpeech()
                CallSession.hangUp("service_stopped")
                card = null
                clearNotices(ctx, removeReceipt = true)
            }
        }
        GadgetService.connectionChanged(state)
        dashboard.get()?.refresh()
    }

    private fun post(text: String) = send(text, null, null, null) {}
    internal fun post(ticket: Review, text: String, jpeg: ByteArray? = null, done: (Boolean) -> Unit) =
        send(text, jpeg, null, ticket, done)

    private fun send(text: String, jpeg: ByteArray?, task: AutoShare?, ticket: Review?, done: (Boolean) -> Unit) {
        if (current !== this || GadgetService.lastState != "connected") { done(false); return }
        val session = review
        val allowed = BooleanSupplier {
            current === this && GadgetService.lastState == "connected" && session === review &&
                (ticket == null || canShare(ticket)) &&
                (task == null || (capture === task && AutoShare.enabled(ctx, checkNotNull(task.kind)) &&
                    GadgetService.notificationsVisible(ctx) && notices.getNotificationChannel("requests")?.importance != 0 &&
                    task.authorized()))
        }
        Thread({
            val accepted = runCatching {
                val module = Python.getInstance().getModule("androidtv.service")
                allowed.asBoolean && module.callAttr("post", text, jpeg, allowed).toBoolean()
            }.getOrDefault(false)
            main.post { if (current === this) done(accepted) }
        }, "muse-send").start()
    }

    private fun <T> await(end: Long, job: Future<T>, interrupt: Boolean): T {
        return try { job.get((end-now()).coerceAtLeast(1),TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? Exception ?: e) }
        catch (_: Exception) { job.cancel(interrupt); throw Denied("timeout, inspect state before retry") }
    }

    private fun <T> onMain(end: Long, action: () -> T): T {
        val job = FutureTask {
            if (now() >= end) throw Denied("expired")
            action()
        }
        main.post(job)
        return await(end, job, interrupt = false)
    }

    private fun <T> readWithin(end: Long, action: () -> T): T {
        val job = FutureTask(action)
        if (!pendingRead.compareAndSet(null, job)) throw Denied("device busy")
        try {
            if (current !== this) throw Denied("inactive or expired")
            reader.execute(job)
            return await(end, job, interrupt = true)
        } finally {
            pendingRead.compareAndSet(job, null)
        }
    }

    private fun runScreen(op: ScreenAccess.Operation, end: Long): JSONObject {
        return try {
            // Binder calls into a slow foreground app must not freeze our own stop controls.
            readWithin(end) {
                var response: JSONObject? = null
                while (response == null) {
                    if (end - now() <= op.delayMs + 25)
                        throw Denied(if (op.awaitingReadback) "readback deadline" else "lookup deadline")
                    if (op.delayMs > 0) Thread.sleep(op.delayMs)
                    response = op.advance(op.sample())
                }
                response
            }
        } catch (e: Exception) {
            // Android can still be dispatching even the first tap when our budget expires.
            if (!op.needsReadback) throw e
            op.unavailable(if (e is Denied) e.message ?: "denied" else "readback failed")
        }
    }

    @JvmOverloads
    fun execute(name: String, args: String, budget: Int, pc: Boolean, link: AtomicBoolean? = null): String {
        val end = now() + budget
        val session = link ?: if (pc) pcGrant.alive else null
        var operation: ScreenAccess.Operation? = null
        fun checkActive() {
            if (current !== this || !active() || session?.get() == false || now() >= end ||
                (pc && (session !== pcGrant.alive || now() >= adbUntil)))
                throw Denied("inactive or expired")
        }
        return try {
            val params = JSONObject(args)
            val first = if (name.startsWith("note.")) readWithin(end) {
                fun guard() {
                    checkActive()
                    requireAccess(unlocked, "unlock and wake the device first")
                }
                guard()
                when (name) {
                    "note.list" -> obj("names" to JSONArray(notes.names())).also { guard() }
                    "note.read" -> obj("text" to notes.read(params.getString("name"))).also { guard() }
                    "note.create" -> {
                        notes.create(params.getString("name"), params.getString("text"), ::guard)
                        obj("created" to params.getString("name"))
                    }
                    else -> throw Denied("unsupported")
                }
            } else if (name == "apps.list") readWithin(end) {
                fun guard() {
                    checkActive()
                    requireAccess(unlocked && sharing, "enable screen access and unlock the device")
                }
                guard()
                val entries = JSONArray()
                for (app in launchers()) entries.put(obj("package" to app.pkg, "name" to app.label.preview(80)))
                guard()
                obj("apps" to entries)
            } else onMain(end) {
                checkActive()
                if (name.startsWith("ui.") || name=="apps.open") {
                    val access = ScreenAccess.connected ?: throw Denied("enable screen access in MuseDroid")
                    val initialState = GadgetService.lastState
                    val guard = {
                        checkActive()
                        val permission = mode
                        requireAccess(unlocked && ScreenAccess.connected === access && permission != "off" &&
                            GadgetService.lastState == initialState && (name == "ui.read" || permission == "control"),
                            "screen access changed or device locked")
                    }
                    guard()
                    if (name == "apps.open") openApp(params.getString("package"), access, guard)
                    val op = access.Operation(name, params, { commit -> onMain(end, commit) }, guard)
                    operation = op
                    if (name == "apps.open") op.opened() else null
                } else {
                    if (pc && !unlocked) throw Denied("inactive or expired")
                    dispatch(name, params, pc, session, ::checkActive)
                }
            }
            val payload = first ?: runScreen(checkNotNull(operation), end)
            lastResult = if (name == "ui.batch") {
                val state = if (payload.optString("state") == "stopped") "途中停止" else "受付済み"
                "$name  ·  $state  ${payload.optInt("dispatched")}/${payload.optInt("total")}"
            } else "$name  ·  受付済み"
            obj("ok" to true,"payload" to payload).toString()
        } catch (e: Exception) {
            lastResult = "$name  ·  実行不可"
            failure(if (e is Denied || e is SharedNotes.Rejected) e.message ?: "denied"
                else "Android could not complete this command. Check device state.")
        }
    }

    private fun openApp(pkg: String, access: ScreenAccess, guard: () -> Unit) {
        val pm = ctx.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        requireAccess(pkg != ctx.packageName && pm.queryIntentActivities(query,0).any { it.activityInfo.packageName == pkg },
            "app unavailable")
        val i = pm.getLaunchIntentForPackage(pkg) ?: throw Denied("app unavailable")
        guard()
        access.invalidateFrame()
        val home = dashboard.get()
        if (home?.homeVisible == true) home.startActivity(i)
        else access.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    open class Denied(message: String) : Exception(message)
    private fun failure(message: String) = obj("ok" to false, "error" to message).toString()
    private fun requireAccess(condition: Boolean, message: String) { if (!condition) throw Denied(message) }

    private fun dispatch(name: String, p: JSONObject, pc: Boolean, session: AtomicBoolean?, checkActive: () -> Unit): JSONObject {
        val home = dashboard.get()
        val audio = ctx.getSystemService(AudioManager::class.java)
        val interactive = unlocked
        checkActive()
        if (!interactive && name !in setOf("device.status", "sensors.read", "speech.stop", "screen.clear", "screen.status", "speech.status", "screen.show", "location.request", "camera.request"))
            throw Denied("unlock and wake the device first")
        return when (name) {
            "device.status" -> sensors.snapshot().apply {
                val uiAllowed = interactive && sharing
                put("connection", GadgetService.lastState)
                put("free_mib", StatFs(ctx.filesDir.path).availableBytes / 1048576)
                put("audio_enabled", allowAudio)
                put("app", selected)
                put("auto_share_state", autoState)
                for (kind in AutoShare.kinds) put(kind + "_auto", AutoShare.enabled(ctx,kind) && GadgetService.readyFor(kind))
                put("ui_read", uiAllowed)
                put("ui_write", uiAllowed && mode == "control")
                put("ui_mode", mode)
                put("accessibility", ScreenAccess.connected != null)
                put("interactive", interactive)
                put("last_command", lastResult)
            }
            "sensors.read" -> { sensors.sample(); sensors.snapshot() }
            "screen.show" -> {
                val msg = Message(p.optString("title", "Museから"), p.getString("text"))
                card = msg
                if (!unlocked || home == null || !home.showCard(msg)) {
                    val sent = notifyOwner(3, "Museからメッセージ", "タップしてMuseDroidを開く")
                    obj("state" to if (sent) "notification_requested" else "waiting_for_dashboard")
                } else obj("state" to "render_requested")
            }
            "screen.status" -> obj("rendered" to (card?.shown == true), "pending" to (card != null && card?.shown == false))
            "screen.clear" -> { card = null; notices.cancel(3); home?.refresh(); obj("cleared" to true) }
            "screen.brightness" -> {
                requireAccess(home != null, "dashboard not visible")
                brightness = p.getInt("percent") / 100f
                home!!.window.attributes = home.window.attributes.apply { screenBrightness = brightness }
                obj("requested_percent" to p.getInt("percent"))
            }
            "media.volume" -> {
                requireAccess(allowAudio && !audio.isVolumeFixed, "audio disabled or fixed")
                val stream = AudioManager.STREAM_MUSIC
                val max = audio.getStreamMaxVolume(stream)
                checkActive()
                audio.setStreamVolume(stream, max * p.getInt("percent") / 100, 0)
                obj("level" to audio.getStreamVolume(stream), "max" to max)
            }
            "speech.say" -> {
                requireAccess(allowAudio, "enable audio on device first")
                val source = session?.let { SpeechPlayback.Source(it, if (pc) adbUntil else Long.MAX_VALUE) }
                speech.say(p.getString("text"), source)
                obj("state" to speechState)
            }
            "speech.status" -> obj("state" to speechState)
            "speech.stop" -> { stopSpeech(); obj("state" to speechState) }
            "notifications.status" -> obj("enabled" to notificationAlert, "posts" to notified, "app" to selected)
            "location.request", "camera.request" -> {
                requireAccess(request.isEmpty() && capture == null, "another request is pending")
                val kind = name.substringBefore('.')
                if (!pc && AutoShare.enabled(ctx,kind)) return automatic(kind, session, checkActive)
                checkActive()
                request = name.substringBefore('.')
                home?.refresh()
                if (!unlocked || home == null || !home.homeVisible) notifyOwner(4, "Museから確認のお願い", "内容を確認してから共有してください")
                obj("state" to "waiting_for_owner")
            }
            else -> throw Denied("unsupported")
        }
    }

    private fun notifyOwner(id: Int, title: String, text: String,
                            intent: Intent = Intent(ctx, ControlActivity::class.java), stop: Boolean = false): Boolean {
        if (!GadgetService.notificationsVisible(ctx) || notices.getNotificationChannel("requests")?.importance == 0) return false
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val b = Notification.Builder(ctx, "requests").setContentTitle(title).setContentText(text)
            .setSmallIcon(R.drawable.note_icon).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(stop).setAutoCancel(!stop).setContentIntent(PendingIntent.getActivity(ctx, id, intent, flags))
        MuseAvatar.icon?.let { b.setLargeIcon(it) }
        if (stop) {
            // A killed process cannot call finish(). Acquisition and sending
            // have their own 20 s and 40 s deadlines.
            b.setTimeoutAfter(90_000)
            val off = PendingIntent.getService(ctx, 3, Intent(ctx, GadgetService::class.java).setAction("stop"), flags)
            b.addAction(Notification.Action.Builder(null, "すべて停止", off).build())
        }
        return runCatching { notices.notify(id, b.build()) }.isSuccess
    }

    // Keep the two dashboard buttons in tap order. Engine startup itself stays off main.
    fun previewSpeech(): Boolean {
        if (current !== this || !active() || !allowAudio || !unlocked) return false
        speech.say("こんにちは。音声の読み上げテストです。")
        return true
    }

    fun stopSpeech() = speech.stop()

    fun close() {
        pcGrant.alive.set(false)
        if (current === this) {
            MuseAvatar.status = "offline"
            current = null
        }
        pendingRead.getAndSet(null)?.cancel(true)
        reader.shutdownNow()
        cancelCapture()
        // Queued onMain jobs must wake their waiting worker. Every callback checks current.
        ctx.unregisterReceiver(sleepReceiver)
        sensors.close()
        stopSpeech()
        ScreenAccess.connected?.invalidateFrame()
        clearNotices(ctx, removeReceipt = false)
    }
}
