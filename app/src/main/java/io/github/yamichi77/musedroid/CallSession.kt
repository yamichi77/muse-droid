// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Python calls [onEvent] with one JSON event at a time (state, response, transcript, transcript_done, working, flushed). */
fun interface CallListener { fun onEvent(json: String) }

/** Runs one call to the end. Tests swap in a fake so nothing connects to Muse. */
interface CallEngine {
    /** A stale call screen must not open the microphone while its service is disconnected. */
    fun available(): Boolean = true
    /** Blocks until the call ends; returns {"ok":true,"reason":r} or {"ok":false,"error":e}. Worker thread only. */
    fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject
    /** Ask the running call to end; true once the engine took the request. Never call from the main thread. */
    fun hangUp(): Boolean
}

object PythonCallEngine : CallEngine {
    override fun available(): Boolean = GadgetService.lastState == "connected"
    private fun voice() = Python.getInstance().getModule("androidtv.voice")

    /** Set once Python is up (inside [run]); until then there is nothing to stop and Python must not be touched. */
    @Volatile private var started = false

    override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
        Startup.ensurePython(GadgetApplication.app)
        started = true
        return JSONObject(voice().callAttr("start", audio, listener, optionsJson).toString())
    }

    override fun hangUp(): Boolean {
        if (!started) return false
        return try { voice().callAttr("hang_up").toBoolean() } catch (_: Exception) { false }
    }
}

/**
 * The call, held outside any Activity so a rotation or a recreated screen does not end it.
 * Only one engine run exists at a time: [start] refuses while a previous run is still on its worker.
 */
object CallSession {
    @Volatile var engine: CallEngine = PythonCallEngine
    @Volatile var audioFactory: (Context) -> CallAudio = { CallAudio(it) }
    @Volatile var permissionCheck: (Context) -> Boolean =
        { it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }

    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var state: String = "idle"; private set
    @Volatile var endMessage: String? = null; private set
    /** A remote, timeout or local stop reason; no_mic or not_connected on a refused start; error on failure. */
    @Volatile var endReason: String? = null; private set
    @Volatile var transcript: String = ""; private set

    // All below guarded by lock.
    private var runActive = false
    private var generation = ""
    private var ready = false
    private var working = false
    private var localReason: String? = null
    private var audio: CallAudio? = null
    private var appContext: Context? = null
    private var poller: Thread? = null
    private val responses = LinkedHashMap<String, StringBuilder>()

    /** Ends the call when an input goes away and no microphone is left. Registered for the length of a call. */
    internal val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val app = synchronized(lock) { if (runActive) appContext else null } ?: return
            if (!Hardware.micAvailable(app)) hangUp("mic_lost")
        }
    }
    private var watching = false

    /** A notification can outlive the process, so a counter starting at one would be unsafe on restart. */
    internal fun liveCallId(): String? = synchronized(lock) { generation.takeIf { runActive && localReason == null } }

    /** Level-triggered: the posted block reads the state when it runs, so a stale "off" cannot undo a newer call. */
    private fun watchDevices(app: Context) {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        main.post {
            val on = liveCallId() != null
            if (on == watching) return@post
            watching = on
            if (on) audio.registerAudioDeviceCallback(deviceCallback, main) else audio.unregisterAudioDeviceCallback(deviceCallback)
        }
    }

    fun observe(listener: () -> Unit) { observers.add(listener) }
    fun unobserve(listener: () -> Unit) { observers.remove(listener) }

    /** Microphone level of the running call, 0 to 1. */
    fun level(): Float = synchronized(lock) { audio }?.level() ?: 0f

    fun isActive(): Boolean = synchronized(lock) { runActive }

    private val refreshPending = AtomicBoolean()
    private fun changed() {
        if (observers.isEmpty() || !refreshPending.compareAndSet(false, true)) return
        main.post {
            refreshPending.set(false)
            observers.forEach { it() }
        }
    }

    /**
     * Start a call. False when one is in progress (or its engine run has not finished), the microphone is not allowed, or
     * no microphone is available or the service has disconnected while the screen was open.
     */
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        if (!permissionCheck(app)) return false
        val target = engine
        val refusal = when {
            !Hardware.micAvailable(app) -> "no_mic" to R.string.chat_call_needs_mic
            !target.available() -> "not_connected" to R.string.call_start_service_hint
            else -> null
        }
        if (refusal != null) {
            synchronized(lock) {
                if (runActive) return false
                endReason = refusal.first
                endMessage = app.getString(refusal.second)
                state = "ended"
            }
            changed()
            return false
        }
        val fullDuplex = false
        val options = JSONObject().put("full_duplex", fullDuplex).toString()
        val token = UUID.randomUUID().toString()
        synchronized(lock) {
            if (runActive) return false
            runActive = true
            generation = token
            appContext = app
            ready = false; working = false; localReason = null; audio = null
            responses.clear()
            transcript = ""; endMessage = null; endReason = null
            state = "connecting"
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
        Thread({ runCall(app, options, token, target) }, "muse-call").start()
        return true
    }

    /**
     * End the call now. Returns at once: the reason and the "ended" state are recorded here, and the
     * microphone is released and the engine asked to stop on other threads. The first local reason wins.
     */
    fun hangUp(reason: String = "hung_up", expectedCallId: String? = null) {
        val a: CallAudio?
        val app: Context
        synchronized(lock) {
            if (!runActive || localReason != null || (expectedCallId != null && expectedCallId != generation)) return
            localReason = reason
            a = audio
            app = appContext ?: return
            endReason = reason
            endMessage = messageFor(app, reason)
            state = "ended"
            lock.notifyAll()
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
        // close() releases the microphone first; it can take a moment joining the audio threads.
        if (a != null) Thread({ try { a.close() } catch (_: Throwable) { } }, "muse-call-close").start()
    }

    private fun runCall(app: Context, options: String, token: String, target: CallEngine) {
        val poll = Thread({ pollLoop(target) }, "muse-call-poll").apply { isDaemon = true }
        var result: JSONObject? = null
        var a: CallAudio? = null
        try {
            a = audioFactory(app)
            val skip = synchronized(lock) { audio = a; localReason != null }
            if (!skip && !a.start()) {
                result = JSONObject().put("ok", false).put("error", app.getString(R.string.call_audio_failed))
            } else if (synchronized(lock) {
                if (localReason == null && a.isActive()) poller = poll
                poller === poll
            }) {
                poll.start()
                result = target.run(a, CallListener { handle(it, token) }, options)
            }
        } catch (e: Throwable) {
            android.util.Log.w("CallSession", "call failed: ${e.javaClass.simpleName}")   // the class name only, never its message
            result = JSONObject().put("ok", false)
                .put("error", "通話に失敗しました")   // never the exception's class name
        } finally {
            synchronized(lock) { poller = null; lock.notifyAll() }
            try { a?.close() } catch (_: Throwable) { }
            // The engine's hang-up targets its current call. Never let a delayed request
            // from this call reach the next one. Only this worker waits, never the UI.
            poll.join()
        }
        finish(app, result, token)
    }

    private fun finish(app: Context, result: JSONObject?, token: String) {
        synchronized(lock) {
            if (token != generation) return
            val local = localReason
            val reason: String
            val message: String
            if (local != null) {
                reason = local; message = messageFor(app, local)
            } else if (result != null && result.optBoolean("ok")) {
                reason = result.optString("reason", "hung_up").ifEmpty { "hung_up" }
                message = messageFor(app, reason)
            } else {
                val error = result?.optString("error")
                reason = "error"
                message = when (error) {
                    "Not connected to Muse" -> app.getString(R.string.call_start_service_hint)
                    "Microphone stopped" -> app.getString(R.string.call_end_mic_lost)
                    app.getString(R.string.call_audio_failed) -> error
                    "A call is already in progress" -> "すでに通話中です"
                    "Muse didn't pick up in time" -> "時間内に応答がありませんでした"
                    else -> "通話できませんでした。Muse の接続とマイクを確認してください。"
                }
            }
            endReason = reason
            endMessage = message
            state = "ended"
            runActive = false
            audio = null
        }
        changed()
        watchDevices(app)
        GadgetService.callStateChanged()
    }

    private fun messageFor(app: Context, reason: String): String = app.getString(when (reason) {
        "remote_end", "remote_stop" -> R.string.call_end_remote
        "idle_timeout" -> R.string.call_end_idle
        "overall_timeout" -> R.string.call_end_limit
        "mic_lost", "capture_failed" -> R.string.call_end_mic_lost
        "playback_failed" -> R.string.call_audio_failed
        "service_stopped" -> R.string.call_end_service_stopped
        else -> R.string.call_state_ended
    })

    private fun handle(json: String, token: String) {
        val e = try { JSONObject(json) } catch (_: Exception) { return }
        synchronized(lock) {
            if (token != generation || !runActive || localReason != null) return
            val type = e.optString("type")
            when (type) {
                "state" -> if (e.optString("state") == "ready") ready = true
                "response" -> responses.getOrPut(e.optString("response_id")) { StringBuilder() }
                "transcript" -> responses.getOrPut(e.optString("response_id")) { StringBuilder() }.append(e.optString("text"))
                "transcript_done" -> responses[e.optString("response_id")] = StringBuilder(e.optString("text"))
                "working" -> working = e.optBoolean("working")
                else -> return
            }
            val next = derive(audio?.pendingPlayback() ?: 0)
            if (type == "transcript" || type == "transcript_done") {
                transcript = responses.values.asSequence().map { it.toString().trim() }
                    .filter { it.isNotEmpty() }.joinToString("\n\n")
            } else if (next == state) return
            state = next
        }
        changed()
    }

    private fun derive(pending: Int): String = when {
        !ready -> "connecting"
        pending > 0 -> "speaking"
        working -> "thinking"
        else -> "listening"
    }

    /** Monitor audio even while the engine is connecting and has not begun reading frames. */
    private fun pollLoop(target: CallEngine) {
        while (true) {
            var failure: String? = null
            var update = false
            val send = synchronized(lock) {
                if (poller !== Thread.currentThread()) return
                if (localReason == null) {
                    failure = audio?.stopReason
                    if (failure == null) {
                        val next = derive(audio?.pendingPlayback() ?: 0)
                        update = next != state
                        state = next
                    }
                }
                localReason != null
            }
            if (update) changed()
            failure?.let { hangUp(it) }
            if (send && try { target.hangUp() } catch (_: Exception) { false }) return
            synchronized(lock) {
                if (poller !== Thread.currentThread()) return
                // Wake immediately for the first hang-up. If the engine is not ready,
                // retry at the playback monitor cadence.
                if (send || localReason == null) lock.wait(100)
            }
        }
    }
}

