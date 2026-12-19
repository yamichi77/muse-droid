package io.github.yamichi77.musedroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** UI state lives on the main looper. Serialise potentially blocking calls per Android engine. */
internal class SpeechPlayback(
    private val context: Context,
    private val canSpeak: () -> Boolean,
    private val enginePackage: String? = null,
    private val requiredVoice: String? = null,
    private val progressTimeoutMs: Long? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Engine? = null
    @Volatile private var request = 0L
    @Volatile var state = "not_initialized"
        private set
    private var pending: String? = null
    private var playbackLimit = 0L
    private val timeout = Runnable { finish(if (pending != null) "unavailable" else "failed") }
    private val expiry = Runnable { stopIfRevoked() }
    private var source: Source? = null

    // Local tests have no source. A new connection must never authorize an old utterance.
    class Source(val alive: AtomicBoolean, val until: Long = Long.MAX_VALUE) {
        fun valid() = alive.get() && DeviceBridge.now() < until
    }

    fun stopIfRevoked() {
        if (source?.valid() == false) stop()
    }

    fun say(text: String, from: Source? = null) {
        main.removeCallbacks(expiry)
        source = from
        if (!canSpeak() || from?.valid() == false) return stop()
        if (from != null && from.until != Long.MAX_VALUE)
            main.postDelayed(expiry, (from.until - DeviceBridge.now()).coerceAtLeast(0))
        if (pending != null) {
            pending = text // QUEUE_FLUSH applies during binding too. Keep the original deadline.
            return
        }
        current?.let { queue(it, text); return }
        pending = text
        state = "initializing"
        main.postDelayed(timeout, 10_000)
        val engine = Engine()
        current = engine
        engine.bind()
    }

    fun stop() = finish("stopped")

    private fun queue(engine: Engine, text: String) {
        if (!canSpeak() || source?.valid() == false) return stop()
        main.removeCallbacks(timeout)
        pending = null
        if (state == "speaking") GadgetService.playbackActive(false, "tts")
        state = "initializing"
        playbackLimit = progressTimeoutMs ?: maxOf(30_000L, 10_000L + 400L * text.length)
        // Covers an engine which accepts a request but never calls onStart.
        main.postDelayed(timeout, progressTimeoutMs ?: 15_000L)
        engine.submit(text, ++request, source)
    }

    private fun finish(result: String) {
        request++ // Ignore late success, error and stop callbacks, even on a reused engine.
        main.removeCallbacks(timeout)
        main.removeCallbacks(expiry)
        source = null
        pending = null
        if (result != "completed") {
            val engine = current
            current = null
            engine?.close()
        }
        if (state == "speaking") GadgetService.playbackActive(false, "tts")
        state = result
    }

    private fun online(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private inner class Engine : UtteranceProgressListener() {
        // A stalled old engine must not block the next attempt. Idle workers exit,
        // but a late onInit can still enqueue shutdown on this same serial executor.
        private val worker = ThreadPoolExecutor(0, 1, 2, TimeUnit.SECONDS, LinkedBlockingQueue()) {
            Thread(it, "muse-speech")
        }
        private var tts: TextToSpeech? = null
        private var needsNetwork = false

        fun bind() = worker.execute {
            if (current !== this) return@execute
            try {
                // Android may call onInit before returning from the constructor.
                tts = TextToSpeech(context, { status -> worker.execute { ready(status) } }, enginePackage)
            } catch (_: RuntimeException) {
                main.post { if (current === this) finish("unavailable") }
            }
        }

        private fun ready(status: Int) {
            if (current !== this) {
                close()
                return
            }
            val error = try {
                val speaker = checkNotNull(tts)
                if (status != TextToSpeech.SUCCESS) "unavailable"
                else {
                    val voice = japaneseVoice(speaker.voices.orEmpty(), speaker.voice?.name)
                    when {
                        voice == null || requiredVoice != null && voice.name != requiredVoice -> "missing_japanese_voice"
                        voice.isNetworkConnectionRequired && !online() -> "missing_japanese_voice"
                        speaker.setVoice(voice) != TextToSpeech.SUCCESS -> "missing_japanese_voice"
                        speaker.setOnUtteranceProgressListener(this) != TextToSpeech.SUCCESS -> "unavailable"
                        else -> { needsNetwork = voice.isNetworkConnectionRequired; null }
                    }
                }
            } catch (_: RuntimeException) { "unavailable" }
            main.post {
                if (current !== this) return@post
                if (error != null) finish(error) else pending?.let { queue(this, it) }
            }
        }

        fun submit(text: String, id: Long, from: Source?) = worker.execute {
            if (current !== this || request != id) return@execute
            val result = try {
                when {
                    needsNetwork && !online() -> "missing_japanese_voice"
                    current !== this || request != id -> return@execute
                    from?.valid() == false -> "stopped"
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id.toString()) == TextToSpeech.SUCCESS -> "queued"
                    else -> "failed"
                }
            } catch (_: RuntimeException) { "failed" }
            main.post {
                if (current !== this || request != id) return@post
                // Some engines report progress before speak() returns.
                if (result != "queued") finish(result)
                else if (state == "initializing") state = result
            }
        }

        fun close() = worker.execute { runCatching { tts?.shutdown() } }

        private fun update(id: String, result: String) {
            main.post {
                if (current !== this || id != request.toString()) return@post
                if (result != "speaking") finish(result)
                else if (!canSpeak() || source?.valid() == false) stop()
                else if (state != "speaking") {
                    state = result
                    main.removeCallbacks(timeout)
                    main.postDelayed(timeout, playbackLimit)
                    GadgetService.playbackActive(true, "tts")
                }
            }
        }

        override fun onStart(utteranceId: String) = update(utteranceId, "speaking")
        override fun onDone(utteranceId: String) = update(utteranceId, "completed")
        @Deprecated("Android legacy callback")
        override fun onError(utteranceId: String) = update(utteranceId, "failed")
        override fun onError(utteranceId: String, errorCode: Int) =
            update(utteranceId, if (errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET) "missing_japanese_voice" else "failed")
        override fun onStop(utteranceId: String, interrupted: Boolean) = update(utteranceId, "stopped")
    }

    companion object {
        internal fun japaneseVoice(voices: Set<Voice>, preferred: String?): Voice? = voices
            .filter { it.locale.language == Locale.JAPANESE.language &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
            .minWithOrNull(compareBy<Voice> { it.isNetworkConnectionRequired }
                .thenBy { it.name != preferred }.thenByDescending { it.quality }.thenBy { it.latency }.thenBy { it.name })
    }
}
