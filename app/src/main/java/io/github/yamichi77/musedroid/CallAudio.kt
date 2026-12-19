// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import java.util.concurrent.CountDownLatch
import kotlin.math.sqrt

/** Where captured audio comes from. [read] may return a short read; a negative result is a failure. */
interface CaptureSource {
    /** Rate returned by [read] after [start]. The capture loop decimates 48000 and interpolates other rates. */
    val sampleRate: Int
    fun start(): Boolean
    fun read(into: ShortArray): Int
    fun stop()
}

/**
 * The microphone. Prefers VOICE_COMMUNICATION and falls back to MIC; prefers [rate] and falls back
 * to 48 kHz. The AudioRecord is created in
 * [start], so building one on a device with no microphone is harmless.
 */
class MicCapture(
    private val rate: Int = 24000,
    private val source: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
) : CaptureSource {
    override var sampleRate: Int = rate
        private set
    @Volatile private var record: AudioRecord? = null

    @Suppress("MissingPermission")
    override fun start(): Boolean {
        if (record != null) return true
        val sources = listOf(source, MediaRecorder.AudioSource.MIC).distinct()
        val rates = if (rate == 24000) listOf(24000, 48000) else listOf(rate)
        for (src in sources) for (r in rates) {
            val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val buffer = maxOf(min, r / 5 * 2)
            val ar = try {
                AudioRecord(src, r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer)
            } catch (e: Exception) { // SecurityException without the permission, IllegalArgumentException
                Log.w(TAG, "AudioRecord source=$src rate=$r refused: ${e.javaClass.simpleName}")
                continue
            }
            if (ar.state != AudioRecord.STATE_INITIALIZED) { ar.release(); continue }
            try {
                ar.startRecording()
            } catch (_: RuntimeException) { ar.release(); continue }
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) { ar.release(); continue }
            sampleRate = r
            record = ar
            Log.i(TAG, "microphone open: source=$src rate=$r")
            return true
        }
        return false
    }

    override fun read(into: ShortArray): Int = record?.read(into, 0, into.size) ?: -1

    override fun stop() {
        val ar = record ?: return
        record = null
        try { ar.stop() } catch (_: IllegalStateException) {}
        ar.release()
    }

    private companion object { const val TAG = "MicCapture" }
}

/**
 * Bounded 24 kHz capture and playback for a live call; the counterpart of upstream's LiveAudio.
 * Capture keeps the newest 8 frames (320 ms). Playback queues at most 8 frames (15360 bytes) for the
 * playback thread, on top of the few frames the speaker buffer holds. One thread each; every method is safe to call from any thread and none
 * of them throw after [close].
 */
class CallAudio(
    context: Context,
    private val capture: CaptureSource = MicCapture(),
    private val playbackRate: Int = 24000,
) {
    private val appAudio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    /**
     * Why the call audio stopped: capture_failed (the microphone could not start or died),
     * playback_failed (the speaker could not start or died), focus_lost (another app took audio
     * focus for good) or closed. The first reason wins.
     */
    @Volatile var stopReason: String? = null
        private set

    /** Frames evicted from the full capture queue since the last [clearCapture]. */
    @Volatile var captureDropped: Int = 0
        private set

    /** Total bytes handed to the speaker. */
    @Volatile var playbackBytes: Long = 0
        private set

    private enum class State { NEW, RUNNING, STOPPED }

    private val lock = Object()
    private var state = State.NEW
    private val devicesReleased = CountDownLatch(1)
    @Volatile private var closed = false

    // Capture side (guarded by lock).
    private val captured = ArrayDeque<ByteArray>()
    private var captureStarted = false
    private var captureEpoch = 0
    @Volatile private var lastLevel = 0f

    // Playback side (guarded by lock).
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var trackWritten = 0L
    private var headBase = 0
    private var epoch = 0
    private var track: AudioTrack? = null

    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var playbackThread: Thread? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) stop("focus_lost")
    }

    fun start(): Boolean {
        synchronized(lock) {
            if (state != State.NEW || closed) return false
            state = State.RUNNING
        }
        // Best effort: Android 15 refuses focus to an app that is not in the foreground, and a call
        // that cannot get focus is still better than no call. Without it, focus_lost never fires.
        if (!requestFocus()) Log.i(TAG, "audio focus not granted; continuing without it")
        // close() or a focus loss can run on another thread at any point in here. After every
        // acquisition, check that the call is still wanted and undo the acquisition if not.
        if (!running()) return abort(null)
        val t = try { buildTrack() } catch (e: Exception) {
            Log.w(TAG, "AudioTrack failed: ${e.javaClass.simpleName}")
            return abort("playback_failed")
        }
        val keep = try {
            synchronized(lock) {
                if (state != State.RUNNING) false else {
                    headBase = t.playbackHeadPosition
                    t.play()
                    track = t
                    true
                }
            }
        } catch (_: IllegalStateException) { false }
        if (!keep) {
            try { t.release() } catch (_: Exception) {}
            return abort("playback_failed")
        }
        if (!running()) return abort(null)
        val captureOk = try { capture.start() } catch (e: Exception) { false }
        synchronized(lock) {
            if (captureOk && state == State.RUNNING) {
                captureStarted = true
                captureThread = Thread({ captureLoop() }, "call-capture")
                playbackThread = Thread({ playbackLoop() }, "call-playback")
                captureThread!!.start()
                playbackThread!!.start()
                return true
            }
        }
        // A close during acquisition cannot release a recorder which has not opened yet.
        // The starter owns it until the hand-off to stop() above.
        try { capture.stop() } catch (_: Exception) {}
        return abort(if (captureOk) null else "capture_failed")
    }

    private fun running(): Boolean = synchronized(lock) { state == State.RUNNING && !closed }

    /** start() did not complete: stop with [reason] (if still running) and release whatever it took. */
    private fun abort(reason: String?): Boolean {
        if (reason != null) stop(reason)
        abandonFocus()
        return false
    }

    /** Next 40 ms frame (960 samples, 1920 bytes of PCM16LE at 24 kHz), or null. Never blocks. */
    fun readFrame(): ByteArray? = synchronized(lock) { if (closed) null else captured.removeFirstOrNull() }

    /**
     * Captured bytes waiting for [readFrame]; 0 after close. The call reads this as upstream's `backlog_bytes`, so it
     * paces against the wall clock and catches up instead of falling behind the microphone by every send's cost.
     */
    fun queuedCaptureBytes(): Int = synchronized(lock) { if (closed) 0 else captured.size * FRAME_BYTES }

    /** Drop queued, partial and in-flight pre-admission audio, and reset [captureDropped]. */
    fun clearCapture() {
        synchronized(lock) {
            captureEpoch++
            captured.clear()
            captureDropped = 0
            lastLevel = 0f
        }
    }

    /**
     * Queue 1 to 1920 bytes (even) for playback. Returns the bytes still waiting to be heard (queued
     * plus written to the speaker but not yet played), or -1 when the queue would exceed 8 frames or the
     * call is no longer active.
     */
    fun write(pcm: ByteArray): Int {
        synchronized(lock) {
            if (closed || state != State.RUNNING) return -1
            if (pcm.isEmpty() || pcm.size > FRAME_BYTES || pcm.size % 2 != 0) {
                throw IllegalArgumentException("playback needs 1 to 960 PCM16 samples")
            }
            val pending = pendingLocked()
            if (queuedBytes + pcm.size > MAX_QUEUE) return -1
            queue.addLast(pcm.copyOf())
            queuedBytes += pcm.size
            lock.notifyAll()
            return pending + pcm.size
        }
    }

    /** Discard what has not been heard yet; returns how many bytes that was. */
    fun flush(): Int {
        val discarded: Int
        var failed = false
        synchronized(lock) {
            if (state != State.RUNNING) return 0
            discarded = pendingLocked()
            queue.clear()
            queuedBytes = 0
            trackWritten = 0
            epoch++
            // Keep the queue reset and the speaker reset atomic with respect to write().
            val t = track
            if (t != null) try {
                t.pause()
                t.flush()
                headBase = t.playbackHeadPosition
                t.play()
            } catch (_: IllegalStateException) { failed = true }
        }
        if (failed) stop("playback_failed")
        return discarded
    }

    fun isActive(): Boolean = synchronized(lock) { !closed && state == State.RUNNING }

    /** Bytes queued or written to the speaker but not yet played; 0 after close. Read-only. */
    fun pendingPlayback(): Int = synchronized(lock) { if (closed) 0 else pendingLocked() }

    /** RMS of the most recent captured frame, 0 to 1. */
    fun level(): Float = if (closed) 0f else lastLevel

    /** Stops everything and releases the microphone and speaker. Safe to call more than once. */
    fun close() {
        stop("closed")
        // The engine can finish while a hang-up worker is still releasing the recorder.
        // Joining the capture thread alone cannot establish that the device is free.
        devicesReleased.await()
        val me = Thread.currentThread()
        for (t in listOf(captureThread, playbackThread)) {
            if (t != null && t !== me) t.join(1500)
        }
        synchronized(lock) {
            closed = true
            captured.clear()
            queue.clear()
            queuedBytes = 0
        }
        lastLevel = 0f
    }

    private fun stop(reason: String) {
        val t: AudioTrack?
        val stopCapture: Boolean
        synchronized(lock) {
            if (state == State.STOPPED) {
                if (reason == "closed") closed = true
                return
            }
            state = State.STOPPED
            if (stopReason == null) stopReason = reason
            if (reason == "closed") closed = true
            captured.clear()
            lastLevel = 0f
            queue.clear()
            queuedBytes = 0
            trackWritten = 0
            epoch++
            // Once detached, no writer or concurrent close can use or release this track.
            t = track
            track = null
            stopCapture = captureStarted
            lock.notifyAll()
        }
        val release = Runnable {
            try {
                Log.i(TAG, "stopped: ${stopReason}")
                if (stopCapture) try { capture.stop() } catch (_: Exception) {}
                if (t != null) {
                    try { t.pause(); t.flush() } catch (_: IllegalStateException) {}
                    try { t.release() } catch (_: Exception) {}
                }
                abandonFocus()
            } finally {
                devicesReleased.countDown()
            }
        }
        // Android delivers focus changes on the main looper. Device teardown can block.
        if (reason == "focus_lost") Thread(release, "call-focus-release").start() else release.run()
    }

    private fun pendingLocked(): Int {
        val t = track ?: return queuedBytes
        val played = try {
            ((t.playbackHeadPosition - headBase).toLong() and 0xFFFFFFFFL) * 2
        } catch (_: IllegalStateException) { 0L }
        val onTrack = (trackWritten - played).coerceAtLeast(0)
        return queuedBytes + onTrack.toInt()
    }

    private fun buildTrack(): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(playbackRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val min = AudioTrack.getMinBufferSize(playbackRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack(attrs, format, maxOf(min, TRACK_BUFFER), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); throw IllegalStateException("AudioTrack not initialized") }
        return t
    }

    private fun requestFocus(): Boolean {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        if (appAudio.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        // Publish only after the system grants focus. A concurrent stop during the
        // request is caught by the running() check in start().
        synchronized(lock) { focusRequest = req }
        return true
    }

    private fun abandonFocus() {
        val req = synchronized(lock) { focusRequest.also { focusRequest = null } } ?: return
        try { appAudio.abandonAudioFocusRequest(req) } catch (_: RuntimeException) {}
    }

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = capture.sampleRate
        val buf = ShortArray(FRAME_SAMPLES * rate / 24000)
        var decimator = if (rate == 48000) Downsampler48to24() else null
        val downsampled = if (decimator != null) ShortArray(FRAME_SAMPLES) else null
        val frame = ShortArray(FRAME_SAMPLES)
        var filled = 0
        var readEpoch = 0
        while (true) {
            val current = synchronized(lock) {
                if (state != State.RUNNING) return
                captureEpoch
            }
            if (current != readEpoch) {
                // Also discard FIR history and a partial frame spanning the old capture.
                if (rate == 48000) decimator = Downsampler48to24()
                filled = 0
                readEpoch = current
            }
            val n = try { capture.read(buf) } catch (e: Exception) { -1 }
            if (n < 0 || n > buf.size) {
                if (isActive()) stop("capture_failed")
                break
            }
            if (n == 0) { Thread.sleep(2); continue }
            val samples: ShortArray
            val count: Int
            when {
                rate == 24000 -> { samples = buf; count = n }
                decimator != null -> {
                    samples = checkNotNull(downsampled)
                    count = decimator.processInto(buf, n, samples)
                }
                else -> {
                    samples = Resample.linear(if (n == buf.size) buf else buf.copyOf(n), rate, 24000)
                    count = samples.size
                }
            }
            if (filled == 0 && count == FRAME_SAMPLES) {
                deliver(samples, readEpoch)
                continue
            }
            var at = 0
            while (at < count) {
                val take = minOf(count - at, FRAME_SAMPLES - filled)
                samples.copyInto(frame, filled, at, at + take)
                filled += take
                at += take
                if (filled == FRAME_SAMPLES) {
                    deliver(frame, readEpoch)
                    filled = 0
                }
            }
        }
    }

    private fun deliver(frame: ShortArray, readEpoch: Int) {
        var sum = 0.0
        // Only the queued PCM payload needs its own lifetime. The capture arrays are reused.
        val bytes = ByteArray(FRAME_BYTES)
        var offset = 0
        for (s in frame) {
            sum += s.toDouble() * s
            bytes[offset++] = s.toByte()
            bytes[offset++] = (s.toInt() shr 8).toByte()
        }
        val level = (sqrt(sum / frame.size) / 32768.0).toFloat().coerceIn(0f, 1f)
        synchronized(lock) {
            if (state != State.RUNNING || readEpoch != captureEpoch) return
            lastLevel = level
            if (captured.size >= MAX_CAPTURE_FRAMES) {
                captured.removeFirst()
                captureDropped++
            }
            captured.addLast(bytes)
        }
    }

    private fun playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            while (true) {
                val frame: ByteArray
                val myEpoch: Int
                val t: AudioTrack
                synchronized(lock) {
                    while (queue.isEmpty() && state == State.RUNNING) lock.wait()
                    if (state != State.RUNNING) return
                    frame = queue.removeFirst()
                    myEpoch = epoch
                    t = track ?: return
                }
                var off = 0
                while (off < frame.size) {
                    // Check before writing, not just afterwards. A flush that has returned must
                    // never be followed by a piece of the interrupted response. Never block on
                    // speaker capacity while holding the queue lock.
                    val n = synchronized(lock) {
                        if (myEpoch != epoch || state != State.RUNNING) return@synchronized null
                        val count = try {
                            t.write(frame, off, frame.size - off, AudioTrack.WRITE_NON_BLOCKING)
                        } catch (_: IllegalStateException) { -1 }
                        if (count > 0) {
                            queuedBytes -= count
                            trackWritten += count
                            playbackBytes += count
                        }
                        count
                    } ?: break
                    if (n < 0) {
                        if (isActive()) { Log.w(TAG, "AudioTrack write failed: $n"); stop("playback_failed") }
                        return
                    }
                    off += n
                    if (n == 0) Thread.sleep(10) // A full speaker buffer must not spin at urgent priority.
                }
            }
        } finally {
            if (isActive()) stop("playback_failed")
        }
    }

    private companion object {
        const val TAG = "CallAudio"
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val MAX_CAPTURE_FRAMES = 8
        const val MAX_QUEUE = 8 * FRAME_BYTES
        const val TRACK_BUFFER = 4 * FRAME_BYTES
    }
}
