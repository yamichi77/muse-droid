package io.github.yamichi77.musedroid

import android.app.*
import android.content.*
import android.media.AudioManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class GadgetApplication : Application() {
    companion object {
        lateinit var app: Application
            private set
    }
    override fun onCreate() { super.onCreate(); app = this; MuseAvatar.load(this) }
}

data class Message(val title: String, val text: String, var shown: Boolean = false)

fun obj(vararg items: Pair<String, Any?>) = JSONObject().apply { items.forEach { put(it.first, it.second) } }
fun active() = GadgetService.lastState !in setOf("stopped", "error", "stopping", "starting")

class DeviceBridge(private val ctx: Application) {
    companion object {
        @Volatile var current: DeviceBridge? = null
            private set
        var dashboard = WeakReference<ControlActivity>(null)
        const val SESSION = 600_000L
        fun now() = SystemClock.elapsedRealtime()
    }
    private val avatarRefresh = java.util.concurrent.atomic.AtomicBoolean(false)
    fun requestAvatar() { avatarRefresh.set(true) }
    fun takeAvatarRefresh() = avatarRefresh.getAndSet(false)
    fun avatarRevision() = MuseAvatar.revision
    fun avatarStatus(state: String) { if (current === this) MuseAvatar.status = state }
    fun acceptAvatar(bytes: ByteArray, rev: String) = MuseAvatar.store(ctx,this,bytes,rev)
    private val main = Handler(Looper.getMainLooper())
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
        prefs.edit().putString("mode", value).apply()
        ScreenAccess.connected?.invalidateFrame()
    }
    @Volatile var adbUntil = 0L
    var allowAudio = false
    var card: Message? = null
    var request = ""
    private var capture: AutoShare? = null
    @Volatile var autoState = "idle"
        private set
    fun cancelCapture() {
        val activeCapture = capture ?: return
        capture = null
        activeCapture.cancel()
        notices.cancel(7)
        autoState = "cancelled"
    }
    private fun automatic(kind: String): JSONObject {
        requireAccess(unlocked && GadgetService.lastState == "connected", "unlock and connect first")
        requireAccess(GadgetService.readyFor(kind), "open MuseDroid and check permissions")
        val label = AutoShare.label(kind)
        requireAccess(notifyOwner(7, "$label を取得中", "Muse の依頼で自動送信します", stop = true), "enable notifications")
        val task = AutoShare(ctx)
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
                    GadgetService.lastState != "connected" || !notifyOwner(7, "$label を送信中", "送信先：Muse", stop = true)) {
                    finish(false)
                } else {
                    autoState = "sending"
                    post(text,jpeg,::finish)
                }
            }
        }
        return obj("state" to autoState, "next" to "device.status")
    }
    var brightness = -1f
    @Volatile var lastResult = ""
    private var tts: TextToSpeech? = null
    var speechState = "not_initialized"
        private set
    private var utterance = 0L
    private val notes = File(ctx.filesDir, "shared_notes")
    private val unlocked get() = !ctx.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        ctx.getSystemService(PowerManager::class.java).isInteractive

    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            ScreenAccess.connected?.invalidateFrame()
            adbUntil = 0
            cancelCapture()
            request = ""
            notices.cancel(4)
            notices.cancel(6)
        }
    }

    init {
        notices.createNotificationChannel(NotificationChannel("requests", "Museからのリクエスト", NotificationManager.IMPORTANCE_DEFAULT))
        ctx.registerReceiver(sleepReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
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

    private fun launchers() = ctx.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
    ).filter { it.activityInfo.packageName != ctx.packageName }.distinctBy { it.activityInfo.packageName }

    fun notificationPosted(pkg: String) {
        if (!notificationAlert || pkg != selected || current !== this) return
        notified++
        if (now() - lastNotice >= 60_000) {
            lastNotice = now()
            post("端末イベントです。選択したアプリ（$pkg）に新着通知がありました。本文は共有していません。")
        }
    }

    fun updateState(state: String) {
        main.post {
            if (current !== this) return@post
            if (GadgetService.lastState == "connected" && state != "connected") {
                ScreenAccess.connected?.invalidateFrame()
                cancelCapture()
                notices.cancel(6)
                notificationAlert = false
                batteryAlert = false
            }
            GadgetService.connectionChanged(state)
            dashboard.get()?.refresh()
        }
    }

    fun post(text: String, jpeg: ByteArray? = null, done: (Boolean) -> Unit = {}) {
        if (current !== this || GadgetService.lastState != "connected") { done(false); return }
        Thread({
            val accepted = runCatching {
                current === this && Python.getInstance().getModule("androidtv.service").callAttr("post", text, jpeg).toBoolean()
            }.getOrDefault(false)
            main.post { if (current === this) done(accepted) }
        }, "muse-send").start()
    }

    // Only the SDK worker waits between readback passes. Android's main looper stays available.
    private fun <T> onMain(end: Long, action: () -> T): T {
        val job = FutureTask {
            if (now() >= end) throw Denied("expired")
            action()
        }
        main.post(job)
        return try { job.get((end-now()).coerceAtLeast(1),TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? Exception ?: e) }
        catch (_: Exception) { job.cancel(false); throw Denied("timeout, inspect state before retry") }
    }

    fun execute(name: String, args: String, budget: Int, pc: Boolean): String {
        val end = now() + budget
        var operation: ScreenAccess.Operation? = null
        fun checkActive() {
            if (current !== this || !active() || now() >= end || (pc && (now() >= adbUntil || !unlocked)))
                throw Denied("inactive or expired")
        }
        return try {
            val params = JSONObject(args)
            val first = onMain(end) {
                checkActive()
                if (name.startsWith("ui.") || name=="apps.open") {
                    val access = ScreenAccess.connected ?: throw Denied("enable screen access in MuseDroid")
                    val initialState = GadgetService.lastState
                    val guard = {
                        checkActive()
                        requireAccess(unlocked && ScreenAccess.connected === access && sharing &&
                            GadgetService.lastState == initialState && (name == "ui.read" || mode == "control"),
                            "screen access changed or device locked")
                    }
                    guard()
                    if (name == "apps.open") openApp(params.getString("package"),access)
                    val op = access.Operation(name,params,guard)
                    operation = op
                    op.start()
                } else dispatch(name,params,pc)
            }
            val op = operation
            val payload = if (op == null || !op.needsRead) first else {
                try {
                    var response: JSONObject? = null
                    while (response == null) {
                        if (end-now() <= op.delayMs+25) throw Denied("readback deadline")
                        if (op.delayMs > 0) Thread.sleep(op.delayMs)
                        response = onMain(end) { op.observe() }
                    }
                    response
                } catch (e: Exception) {
                    op.unavailable(if (e is Denied) e.message ?: "denied" else "readback failed")
                }
            }
            lastResult = if (name == "ui.batch") {
                val state = if (payload.optString("state") == "stopped") "途中停止" else "受付済み"
                "$name  ·  $state  ${payload.optInt("dispatched")}/${payload.optInt("total")}"
            } else "$name  ·  受付済み"
            obj("ok" to true,"payload" to payload).toString()
        } catch (e: Exception) {
            lastResult = "$name  ·  実行不可"
            failure(if (e is Denied) e.message ?: "denied" else "Android could not complete this command. Check device state.")
        }
    }

    private fun openApp(pkg: String, access: ScreenAccess) {
        val pm = ctx.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        requireAccess(pkg != ctx.packageName && pm.queryIntentActivities(query,0).any { it.activityInfo.packageName == pkg },
            "app unavailable")
        val i = pm.getLaunchIntentForPackage(pkg) ?: throw Denied("app unavailable")
        access.invalidateFrame()
        val home = dashboard.get()
        if (home?.homeVisible == true) home.startActivity(i)
        else access.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    class Denied(message: String) : Exception(message)
    private fun failure(message: String) = obj("ok" to false, "error" to message).toString()
    private fun requireAccess(condition: Boolean, message: String) { if (!condition) throw Denied(message) }

    private fun dispatch(name: String, p: JSONObject, pc: Boolean): JSONObject {
        val home = dashboard.get()
        val audio = ctx.getSystemService(AudioManager::class.java)
        val uiAllowed = unlocked && sharing
        if (!unlocked && name !in setOf("device.status", "sensors.read", "speech.stop", "screen.clear", "screen.status", "speech.status", "screen.show", "location.request", "camera.request"))
            throw Denied("unlock and wake the device first")
        return when (name) {
            "device.status" -> sensors.snapshot().apply {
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
                put("interactive", unlocked)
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
                audio.setStreamVolume(stream, max * p.getInt("percent") / 100, 0)
                obj("level" to audio.getStreamVolume(stream), "max" to max)
            }
            "speech.say" -> {
                requireAccess(allowAudio, "enable audio on device first")
                speak(p.getString("text"))
                obj("state" to speechState)
            }
            "speech.status" -> obj("state" to speechState)
            "speech.stop" -> { stopSpeech(); obj("state" to speechState) }
            "apps.list" -> {
                requireAccess(uiAllowed, "enable screen access in MuseDroid")
                val entries = JSONArray()
                for (app in launchers()) entries.put(obj("package" to app.activityInfo.packageName,
                    "name" to app.loadLabel(ctx.packageManager).toString().take(80)))
                obj("apps" to entries)
            }
            "notifications.status" -> obj("enabled" to notificationAlert, "posts" to notified, "app" to selected)
            "location.request", "camera.request" -> {
                requireAccess(request.isEmpty() && capture == null, "another request is pending")
                val kind = name.substringBefore('.')
                if (!pc && AutoShare.enabled(ctx,kind)) return automatic(kind)
                request = name.substringBefore('.')
                home?.refresh()
                if (!unlocked || home == null || !home.homeVisible) notifyOwner(4, "Museから確認のお願い", "内容を確認してから共有してください")
                obj("state" to "waiting_for_owner")
            }
            "note.list", "note.create", "note.read" -> notebook(name, p)
            else -> throw Denied("unsupported")
        }
    }

    private fun notebook(name: String, p: JSONObject): JSONObject {
        val files = notes.list().orEmpty()
        if (name == "note.list") return obj("names" to JSONArray(files.sorted()))
        val key = p.getString("name")
        requireAccess(Regex("""[\p{L}\p{N} _-]{1,52}\.txt""").matches(key), "invalid txt filename")
        val file = File(notes, key)
        if (name == "note.read") {
            requireAccess(file.isFile && file.length() <= 16384, "unknown or oversized note")
            return obj("text" to file.readText())
        }
        notes.mkdirs()
        requireAccess(files.size < 60 && file.createNewFile(), "already exists or notebook full")
        file.writeText(p.getString("text"))
        return obj("created" to key)
    }

    private fun notifyOwner(id: Int, title: String, text: String,
                            intent: Intent = Intent(ctx, ControlActivity::class.java), stop: Boolean = false): Boolean {
        if (!GadgetService.notificationsVisible(ctx) || notices.getNotificationChannel("requests")?.importance == 0) return false
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val b = Notification.Builder(ctx, "requests").setContentTitle(title).setContentText(text)
            .setSmallIcon(R.drawable.note_icon).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(stop).setAutoCancel(!stop).setContentIntent(PendingIntent.getActivity(ctx, id, intent, flags))
        MuseAvatar.image?.let { b.setLargeIcon(MuseAvatar.iconBitmap(it)) }
        if (stop) {
            val off = PendingIntent.getService(ctx, 3, Intent(ctx, GadgetService::class.java).setAction("stop"), flags)
            b.addAction(Notification.Action.Builder(null, "すべて停止", off).build())
        }
        notices.notify(id, b.build())
        return true
    }

    private fun speak(text: String) {
        stopSpeech()
        val id = utterance.toString()
        speechState = "initializing"
        fun play() {
            if (id != utterance.toString() || current !== this) return
            val engine = tts ?: return
            if (engine.setLanguage(Locale.JAPANESE) < 0) { speechState = "missing_japanese_voice"; return }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                private fun state(value: String) { main.post {
                    if (current === this@DeviceBridge && utterance.toString() == id) {
                        speechState = value
                        GadgetService.playbackActive(value == "speaking", "tts")
                    }
                } }
                override fun onStart(utteranceId: String) = state("speaking")
                override fun onDone(utteranceId: String) = state("completed")
                override fun onError(utteranceId: String) = state("failed")
            })
            speechState = if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS) "queued" else "failed"
        }
        tts = TextToSpeech(ctx) { status -> main.post {
            if (id == utterance.toString() && current === this) {
                if (status == TextToSpeech.SUCCESS) play() else speechState = "unavailable"
            }
        } }
    }

    fun stopSpeech() {
        utterance++
        tts?.stop()
        tts?.shutdown()
        tts = null
        speechState = "stopped"
        GadgetService.playbackActive(false, "tts")
    }

    fun close() {
        if (current === this) current = null
        cancelCapture()
        main.removeCallbacksAndMessages(null)
        ctx.unregisterReceiver(sleepReceiver)
        sensors.close()
        stopSpeech()
        ScreenAccess.connected?.invalidateFrame()
        for (id in 3..6) notices.cancel(id)
    }
}
