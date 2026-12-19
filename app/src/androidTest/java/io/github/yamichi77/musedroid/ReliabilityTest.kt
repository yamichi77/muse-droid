package io.github.yamichi77.musedroid

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class ReliabilityTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext

    private fun requireBlankEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualLifecycle") == "true")
        check(isTestEmulator() && DeviceBridge.current == null)
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(!File(ctx.filesDir, "musegadget/sdk_token").exists())
    }

    private fun waitFor(ready: () -> Boolean) {
        val deadline = DeviceBridge.now() + 12_000
        while (!ready()) {
            check(DeviceBridge.now() < deadline) { "Timed out in ${GadgetService.lastState}" }
            Thread.sleep(30)
        }
    }

    private fun running(test: (DeviceBridge) -> Unit) {
        requireBlankEmulator()
        val screen = driver.startActivitySync(Intent(ctx, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" }
            test(checkNotNull(DeviceBridge.current))
        } finally {
            driver.runOnMainSync {
                GadgetService.stop(ctx)
                screen.finish()
            }
            waitFor { DeviceBridge.current == null }
            driver.waitForIdleSync()
        }
    }

    @Test fun revokedPermissionDoesNotRestoreAutomation() {
        val settings = ctx.getSharedPreferences("permissions-test", Context.MODE_PRIVATE)
        val device = object : ContextWrapper(ctx) {
            var granted = false
            override fun checkSelfPermission(permission: String) =
                if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            override fun getSharedPreferences(name: String, mode: Int) = settings
        }
        try {
            for (kind in AutoShare.kinds) {
                settings.edit().putBoolean(kind, true).apply()
                device.granted = false
                check(!AutoShare.enabled(device, kind))
                check(!settings.contains(kind))
                device.granted = true
                check(!AutoShare.enabled(device, kind))
            }
        } finally {
            settings.edit().clear().apply()
        }
    }

    @Test fun failedOptOutIsVisibleAndRetryKeepsLatestSelection() = running {
        val real = ctx.getSharedPreferences("save-failure-test", Context.MODE_PRIVATE)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fail = AtomicBoolean(true)
        val prefs = object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val editor = real.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        blocked.countDown()
                        return release.await(3, TimeUnit.SECONDS) && !fail.get() && editor.commit()
                    }
                }
            }
        }
        val screen = checkNotNull(DeviceBridge.dashboard.get())
        fun saveButton(): Button? {
            screen.refresh()
            val views = arrayListOf<View>()
            screen.window.decorView.findViewsWithText(views, "現在の設定を再保存", View.FIND_VIEWS_WITH_TEXT)
            return views.filterIsInstance<Button>().singleOrNull()
        }
        try {
            check(real.edit().putBoolean("camera", true).commit())
            driver.runOnMainSync { SharingSettings.save(prefs) { putBoolean("camera", false) } }
            check(blocked.await(2, TimeUnit.SECONDS) && !real.getBoolean("camera", true))
            release.countDown()
            waitFor { SharingSettings.saveFailed }
            driver.runOnMainSync {
                val retry = checkNotNull(saveButton())
                SharingSettings.save(prefs) { putBoolean("camera", true) }
                SharingSettings.save(prefs) { putBoolean("camera", false) }
                fail.set(false)
                check(retry.performClick())
            }
            waitFor { !SharingSettings.saveFailed }
            check(!real.getBoolean("camera", true))
            driver.runOnMainSync { check(saveButton() == null) }
        } finally {
            fail.set(false)
            release.countDown()
            SharingSettings.save(prefs) { clear() }
            waitFor { !SharingSettings.saveFailed }
        }
    }

    @Test fun invalidOrStalePositionsStayPrivate() {
        val fix = Location("test").apply {
            latitude = 12.345
            longitude = -45.678
            accuracy = 4f
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        check(checkNotNull(AutoShare.approximate(fix)).contains("1000 m"))
        for (bad in listOf(Double.NaN, 91.0, -91.0)) {
            check(AutoShare.approximate(Location(fix).apply { latitude = bad }) == null)
        }
        check(AutoShare.approximate(Location(fix).apply { longitude = 181.0 }) == null)
        check(AutoShare.approximate(Location(fix).apply { accuracy = Float.POSITIVE_INFINITY }) == null)
        check(AutoShare.approximate(Location(fix).apply { elapsedRealtimeNanos -= 301_000_000_000L }) == null)
        check(AutoShare.approximate(Location(fix).apply { elapsedRealtimeNanos += 30_000_000_000L }) == null)
    }

    @Test fun refusesOnlyTheUnavailableForegroundType() {
        assumeTrue(Build.VERSION.SDK_INT >= 30 && InstrumentationRegistry.getArguments().getString("virtualTypes") == "true")
        val original = GadgetService.startForegroundTyped
        running { b ->
            try {
                driver.runOnMainSync {
                    for (refused in AutoShare.kinds) {
                        val keep = AutoShare.kinds.single { it != refused }
                        val flag = AutoShare.flag(refused)
                        GadgetService.startForegroundTyped = { service, id, note, types ->
                            if (types and flag != 0) throw SecurityException("denied $refused")
                            original(service, id, note, types)
                        }
                        AutoShare.set(ctx, refused, true)
                        AutoShare.set(ctx, keep, true)
                        check(GadgetService.readyFor(keep) && !GadgetService.readyFor(refused))
                        check(DeviceBridge.current === b && GadgetService.lastState == "unpaired")
                        AutoShare.set(ctx, refused, false)
                        AutoShare.set(ctx, keep, false)
                    }
                }
            } finally {
                driver.runOnMainSync {
                    GadgetService.startForegroundTyped = original
                    AutoShare.kinds.forEach { AutoShare.set(ctx, it, false) }
                }
            }
        }
    }

    @Test fun disconnectRejectsReviewedMessageAfterReconnect() = running { b ->
        b.updateState("connected")
        driver.waitForIdleSync()
        val old = b.review
        check(b.canShare(old))
        b.linkClosed()
        b.updateState("connected")
        driver.waitForIdleSync()
        check(!b.canShare(old) && b.canShare(b.review))
        val result = CompletableFuture<Boolean>()
        driver.runOnMainSync { b.post(old, "expired review") { result.complete(it) } }
        check(!result.get(2, TimeUnit.SECONDS))
    }

    @Test fun remoteUnpairDiscardsOldSharingAndCard() = running { b ->
        val settings = ctx.getSharedPreferences("auto_share", Context.MODE_PRIVATE)
        b.updateState("connected")
        driver.waitForIdleSync()
        try {
            driver.runOnMainSync {
                b.card = Message("test", "temporary", true)
                settings.edit().putBoolean("camera", true).apply()
                b.linkClosed()
            }
            driver.waitForIdleSync()
            check(b.card != null && GadgetService.lastState == "reconnecting")
            b.updateState("unpaired")
            driver.waitForIdleSync()
            check(GadgetService.lastState == "unpaired" && b.card == null)
            check(!settings.contains("camera"))
        } finally {
            AutoShare.reset(ctx)
        }
    }

    @Test fun unpairRemovesPreviousOwnersNotifications() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualShare") == "true")
        running { b ->
            val manager = ctx.getSystemService(NotificationManager::class.java)
            check(manager.areNotificationsEnabled())
            fun visible() = manager.activeNotifications.map { it.id }.filter { it in 3..8 }.toSet()
            try {
                b.updateState("connected")
                driver.waitForIdleSync()
                val note = Notification.Builder(ctx, "requests").setSmallIcon(R.drawable.note_icon)
                    .setContentTitle("自動送信の通知テスト").setOnlyAlertOnce(true).build()
                manager.notify(7, note)
                manager.notify(8, note)
                waitFor { visible() == setOf(7, 8) }
                DeviceBridge.clearNotices(ctx, removeReceipt = false)
                waitFor { visible() == setOf(8) }
                b.linkClosed()
                driver.waitForIdleSync()
                check(visible() == setOf(8))
                b.updateState("unpaired")
                waitFor { visible().isEmpty() }
            } finally {
                manager.cancel(7)
                manager.cancel(8)
            }
        }
    }

    @Test fun immediateStopCannotBeOvertakenByQueuedPreview() = running { b ->
        val activity = checkNotNull(DeviceBridge.dashboard.get())
        fun click(title: String) {
            val views = arrayListOf<View>()
            activity.window.decorView.findViewsWithText(views, title, View.FIND_VIEWS_WITH_TEXT)
            check(views.single { it.isClickable && (it as? android.widget.TextView)?.text?.toString() == title }.performClick())
        }
        var accepted = false
        driver.runOnMainSync {
            click("端末操作")
            click("音声を許可")
            click("読み上げテスト")
            accepted = b.speechState == "initializing"
            // Stop before the engine can finish binding or queue any audio.
            click("音声を停止")
            b.allowAudio = false
        }
        driver.waitForIdleSync()
        check(accepted && b.speechState == "stopped") { "Preview was still queued when stopped" }
    }

    @Test fun connectionLostAfterPostingToAndroid() = running { rejectStaleCommand(it, false) }
    @Test fun pcReauthorizationCannotReviveQueuedWork() = running { rejectStaleCommand(it, true) }

    private fun rejectStaleCommand(b: DeviceBridge, pc: Boolean) {
        val answer = CompletableFuture<String>()
        val link = if (pc) null else AtomicBoolean(true)
        driver.runOnMainSync {
            val deadline = DeviceBridge.now() + DeviceBridge.SESSION
            if (pc) b.adbUntil = deadline
            val caller = Thread {
                answer.complete(b.execute("screen.show", """{"text":"expired"}""", 5000, pc, link))
            }
            caller.start()
            val until = DeviceBridge.now() + 1000
            while (caller.state != Thread.State.TIMED_WAITING && !answer.isDone && DeviceBridge.now() < until)
                Thread.sleep(1)
            if (pc) {
                b.adbUntil = 0
                b.adbUntil = deadline
            } else checkNotNull(link).set(false)
            check(caller.state == Thread.State.TIMED_WAITING)
        }
        val result = JSONObject(answer.get(2, TimeUnit.SECONDS))
        check(!result.getBoolean("ok") && result.getString("error").contains("inactive") && b.card == null)
        if (pc) check(JSONObject(b.execute("device.status", "{}", 2000, true)).getBoolean("ok"))
    }

    @Test fun closingSetupDuringSaveCannotUndoErase() {
        requireBlankEmulator()
        Startup.ensurePython(ctx)
        val py = Python.getInstance()
        val module = py.getModule("androidtv.pairing")
        val builtins = py.getModule("builtins")
        val scope = builtins.callAttr("dict")
        val save = checkNotNull(module["save_sdk_token"])
        val reset = checkNotNull(module["reset_pairing"])
        val marker = File(ctx.filesDir, "musegadget/sdk_token")
        marker.parentFile!!.mkdirs()
        // Only an empty marker. Pause at the point where the screen can be closed
        // while the original save is still in progress.
        builtins.callAttr("exec", """
            from pathlib import Path
            from threading import Event
            started, resume, erased = Event(), Event(), Event()
            def save(files, text):
                assert not text
                started.set()
                assert resume.wait(10)
                (Path(files) / "musegadget" / "sdk_token").touch(exist_ok=False)
            def reset(files):
                if (Path(files) / "musegadget" / "sdk_token").is_file():
                    erased.set()
        """.trimIndent(), scope)
        fun event(name: String) = checkNotNull(scope.callAttr("get", name))
        val screen = driver.startActivitySync(Intent(ctx, PairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun click(id: Int) {
            val views = ArrayList<View>()
            screen.window.decorView.findViewsWithText(views, ctx.getString(id), View.FIND_VIEWS_WITH_TEXT)
            check(views.filterIsInstance<Button>().single().performClick())
        }
        try {
            module.put("save_sdk_token", event("save"))
            module.put("reset_pairing", event("reset"))
            driver.runOnMainSync { click(R.string.pair_save_token) }
            check(event("started").callAttr("wait", 5)!!.toBoolean())
            driver.runOnMainSync {
                click(R.string.pair_cancel)
                check(GadgetService.forgetRegistration(ctx))
                check(!GadgetService.queueRegistration { error("save during erase") })
            }
            event("resume").callAttr("set")
            waitFor {
                var ready = false
                driver.runOnMainSync { ready = !GadgetService.clearingRegistration }
                ready
            }
            check(event("erased").callAttr("is_set")!!.toBoolean() && !marker.exists())
        } finally {
            event("resume").callAttr("set")
            module.put("save_sdk_token", save)
            module.put("reset_pairing", reset)
            if (marker.exists() && marker.length() == 0L) check(marker.delete())
            driver.runOnMainSync { if (!screen.isFinishing) screen.finish() }
        }
    }

    @Test fun clearingRegistrationBlocksStartupAndKeepsNotes() {
        requireBlankEmulator()
        val folder = File(ctx.filesDir, "shared_notes")
        val notes = SharedNotes(folder)
        val name = "keep-${UUID.randomUUID()}.txt"
        notes.create(name, "残す🌕") {}
        try {
            driver.runOnMainSync {
                check(GadgetService.forgetRegistration(ctx))
                check(GadgetService.clearingRegistration)
                check(!GadgetService.forgetRegistration(ctx))
                check(!GadgetService.start(ctx))
            }
            waitFor {
                var ready = false
                driver.runOnMainSync { ready = !GadgetService.clearingRegistration }
                ready
            }
            check(DeviceBridge.current == null && GadgetService.lastState == "stopped")
            check(notes.read(name) == "残す🌕")
        } finally {
            check(File(folder, name).delete())
        }
    }
}
