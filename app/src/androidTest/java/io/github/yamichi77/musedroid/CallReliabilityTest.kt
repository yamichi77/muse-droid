package io.github.yamichi77.musedroid

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic PCM and a local call engine only. No microphone, pairing or remote calls. */
@RunWith(AndroidJUnit4::class)
class CallReliabilityTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext
    private val oldFactory = CallSession.audioFactory
    private val oldEngine = CallSession.engine
    private val oldCheck = CallSession.permissionCheck
    private val oldMic = Hardware.micOverride
    private var installed = false

    @Before fun install() {
        Assume.assumeTrue(isTestEmulator())
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(!CallSession.isActive() && DeviceBridge.current == null)
        installed = true
        Hardware.micOverride = true
        CallSession.permissionCheck = { true }
        CallSession.audioFactory = { CallAudio(it, Source()) }
        CallSession.engine = Engine()
    }

    @After fun restore() {
        if (!installed) return
        try {
            CallSession.hangUp()
            waitFor { !CallSession.isActive() }
            driver.waitForIdleSync()
        } finally {
            Hardware.micOverride = oldMic
            CallSession.permissionCheck = oldCheck
            CallSession.audioFactory = oldFactory
            CallSession.engine = oldEngine
        }
    }

    private open class Source(override val sampleRate: Int = 24000) : CaptureSource {
        val stops = AtomicInteger()
        override fun start() = true
        override fun read(into: ShortArray): Int { Thread.sleep(10); return 0 }
        override fun stop() { stops.incrementAndGet() }
    }

    private open class Engine : CallEngine {
        override fun hangUp() = true
        override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject =
            obj("ok" to true, "reason" to "hung_up")
    }

    private fun waitFor(condition: () -> Boolean) {
        repeat(300) {
            if (condition()) return
            Thread.sleep(10)
        }
        error("call did not reach the expected state")
    }

    @Test fun admissionDropsPartialAndInFlightAudio() {
        for (rate in listOf(24000, 48000)) {
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val source = object : Source(rate) {
                var read = 0
                override fun read(into: ShortArray): Int = when (read++) {
                    0 -> { into.fill(31); 299 }
                    1 -> {
                        reading.countDown()
                        check(release.await(4, TimeUnit.SECONDS))
                        into.fill(61)
                        301
                    }
                    2 -> { into.fill(127); into.size }
                    else -> 0
                }
            }
            val audio = CallAudio(ctx, source)
            try {
                check(audio.start() && reading.await(3, TimeUnit.SECONDS))
                audio.clearCapture()
                release.countDown()
                waitFor { audio.queuedCaptureBytes() == 1920 }
                val frame = ByteBuffer.wrap(checkNotNull(audio.readFrame())).order(ByteOrder.LITTLE_ENDIAN)
                val expected = if (rate == 24000) ShortArray(960) { 127 } else
                    Resample.down48to24(ShortArray(1920) { 127 })
                for (sample in expected) check(frame.short == sample)
                check(!frame.hasRemaining() && audio.captureDropped == 0)
            } finally {
                release.countDown()
                audio.close()
            }
        }
    }

    @Test fun closingDuringAcquisitionReleasesSourceOnce() {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = object : Source() {
            override fun start(): Boolean {
                opening.countDown()
                return release.await(4, TimeUnit.SECONDS)
            }
        }
        val audio = CallAudio(ctx, source)
        val result = java.util.concurrent.FutureTask { audio.start() }
        Thread(result).start()
        try {
            check(opening.await(3, TimeUnit.SECONDS))
            audio.close()
            release.countDown()
            check(!result.get(3, TimeUnit.SECONDS))
            check(source.stops.get() == 1 && !audio.isActive() && audio.stopReason == "closed")
        } finally {
            release.countDown()
            audio.close()
        }
    }

    @Test fun playbackResumesAfterInterruption() {
        val audio = CallAudio(ctx, Source())
        try {
            check(audio.start())
            val frame = ByteArray(1920)
            repeat(5) { check(audio.write(frame) >= 0) }
            waitFor { audio.playbackBytes > 0 }
            audio.flush()
            val previous = audio.playbackBytes
            check(audio.pendingPlayback() == 0)
            check(audio.write(frame) == frame.size)
            waitFor { audio.playbackBytes == previous + frame.size }
        } finally { audio.close() }
        check(audio.pendingPlayback() == 0 && audio.write(ByteArray(2)) == -1)
    }

    @Test fun captureFailureEndsConnectingCall() {
        val connecting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val source = object : Source() {
            override fun read(into: ShortArray): Int {
                check(connecting.await(4, TimeUnit.SECONDS))
                return -1
            }
        }
        CallSession.audioFactory = { CallAudio(it, source) }
        CallSession.engine = object : Engine() {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                connecting.countDown()
                cancelled.await(4, TimeUnit.SECONDS)
                return super.run(audio, listener, optionsJson)
            }
            override fun hangUp(): Boolean { cancelled.countDown(); return true }
        }
        try {
            check(CallSession.start(ctx))
            check(cancelled.await(3, TimeUnit.SECONDS))
            waitFor { !CallSession.isActive() }
            check(CallSession.endReason == "capture_failed" && source.stops.get() == 1)
        } finally { cancelled.countDown() }
    }

    @Test fun redialWaitsForOutstandingCancellation() {
        val started = CountDownLatch(1)
        val cancelling = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returning = CountDownLatch(1)
        lateinit var worker: Thread
        CallSession.engine = object : Engine() {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                worker = Thread.currentThread()
                started.countDown()
                check(cancelling.await(4, TimeUnit.SECONDS))
                returning.countDown()
                return super.run(audio, listener, optionsJson)
            }
            override fun hangUp(): Boolean {
                cancelling.countDown()
                release.await(4, TimeUnit.SECONDS)
                return true
            }
        }
        try {
            check(CallSession.start(ctx) && started.await(3, TimeUnit.SECONDS))
            CallSession.hangUp()
            check(returning.await(3, TimeUnit.SECONDS))
            waitFor { !worker.isAlive || worker.state == Thread.State.WAITING }
            check(CallSession.isActive() && !CallSession.start(ctx))
            check(CallSession.state == "ended")
        } finally { release.countDown() }
        waitFor { !CallSession.isActive() }
        check(CallSession.endReason == "hung_up")
    }

    @Test fun redialWaitsForMicrophoneRelease() {
        val started = CountDownLatch(1)
        val stopping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returning = CountDownLatch(1)
        lateinit var worker: Thread
        val source = object : Source() {
            override fun stop() {
                super.stop()
                stopping.countDown()
                release.await(6, TimeUnit.SECONDS)
            }
        }
        CallSession.audioFactory = { CallAudio(it, source) }
        CallSession.engine = object : Engine() {
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                worker = Thread.currentThread()
                started.countDown()
                // Let hang-up claim the recorder, then return before its stop() completes.
                check(stopping.await(4, TimeUnit.SECONDS))
                returning.countDown()
                return super.run(audio, listener, optionsJson)
            }
        }
        try {
            check(CallSession.start(ctx) && started.await(3, TimeUnit.SECONDS))
            CallSession.hangUp()
            check(returning.await(3, TimeUnit.SECONDS))
            waitFor { !worker.isAlive || worker.state == Thread.State.WAITING }
            check(CallSession.state == "ended" && CallSession.isActive())
            check(!CallSession.start(ctx))
        } finally { release.countDown() }
        waitFor { !CallSession.isActive() }
        check(source.stops.get() == 1 && CallSession.endReason == "hung_up")
        CallSession.audioFactory = { CallAudio(it, Source()) }
        CallSession.engine = Engine()
        check(CallSession.start(ctx))
        waitFor { !CallSession.isActive() }
        check(CallSession.endReason == "hung_up")
    }

    @Test fun staleNotificationCannotHangUpNextCall() {
        class WaitingEngine : Engine() {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val cancellations = AtomicInteger()
            override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): JSONObject {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return obj("ok" to true, "reason" to "remote_end")
            }
            override fun hangUp(): Boolean {
                cancellations.incrementAndGet()
                release.countDown()
                return true
            }
        }
        fun dial(engine: WaitingEngine): Intent {
            CallSession.engine = engine
            check(CallSession.start(ctx) && engine.started.await(3, TimeUnit.SECONDS))
            return GadgetService.hangUpIntent(ctx, checkNotNull(CallSession.liveCallId()))
        }
        val first = WaitingEngine()
        val second = WaitingEngine()
        try {
            val old = dial(first)
            first.release.countDown()
            waitFor { !CallSession.isActive() }
            check(GadgetService.handleHangUp(old))
            check(CallSession.liveCallId() == null && CallSession.endReason == "remote_end")

            val current = dial(second)
            check(!old.filterEquals(current))
            val a = checkNotNull(PendingIntent.getService(ctx, 2, old, PendingIntent.FLAG_IMMUTABLE))
            val b = checkNotNull(PendingIntent.getService(ctx, 2, current, PendingIntent.FLAG_IMMUTABLE))
            try { check(a != b) } finally { a.cancel(); b.cancel() }

            // Exercise the same handler as the notification button and the swipe-to-dismiss intent.
            check(GadgetService.handleHangUp(old))
            check(GadgetService.handleHangUp(Intent(old).setIdentifier(null)))
            check(GadgetService.handleHangUp(Intent(old).setIdentifier("1")))
            check(!GadgetService.handleHangUp(Intent(current).setAction("stop")))
            check(CallSession.liveCallId() == current.identifier && second.cancellations.get() == 0)
            check(GadgetService.handleHangUp(current))
            check(GadgetService.handleHangUp(current))
            waitFor { !CallSession.isActive() }
            check(CallSession.endReason == "hung_up" && second.cancellations.get() == 1)
        } finally {
            first.release.countDown()
            second.release.countDown()
        }
    }

    @Test fun disconnectedServiceDoesNotOpenAudio() {
        check(GadgetService.lastState != "connected")
        CallSession.engine = PythonCallEngine
        CallSession.audioFactory = { error("must refuse before opening audio") }
        check(!CallSession.start(ctx))
        check(CallSession.endReason == "not_connected")
    }

    @Test fun hangUpDuringConnectionReleasesTheCall() {
        Startup.ensurePython(ctx)
        val py = com.chaquo.python.Python.getInstance().getModule("builtins")
        val scope = py.callAttr("dict")
        val checks = driver.context.assets.open("call_checks.py").bufferedReader().use { it.readText() }
        py.callAttr("exec", checks, scope)
        requireNotNull(scope.callAttr("get", "run_checks")).call()
    }

    @Test fun stalePermissionCallbackDoesNotDial() {
        val screen = driver.startActivitySync(Intent(ctx, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as CallActivity
        try {
            val previous = CallSession.state
            driver.runOnMainSync {
                screen.onRequestPermissionsResult(CallActivity.REQUEST_MIC, arrayOf(Manifest.permission.RECORD_AUDIO),
                    intArrayOf(PackageManager.PERMISSION_GRANTED))
                check(CallSession.state == previous && !CallSession.isActive())
            }
        } finally { driver.runOnMainSync { screen.finish() } }
    }
}
