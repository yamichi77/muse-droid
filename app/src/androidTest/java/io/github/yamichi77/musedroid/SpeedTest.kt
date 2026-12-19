package io.github.yamichi77.musedroid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import org.junit.*
import org.junit.runner.RunWith
import java.io.File
import org.json.JSONObject

/** Explicit opt-in. Operates only on the disposable companion app on a blank emulator. */
@RunWith(AndroidJUnit4::class)
class SpeedTest {
    @Test fun measure() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("speed")
        Assume.assumeTrue(mode in listOf("base","fast","checks","batch","previous","batch_checks","effects"))
        val keypad = mode in listOf("batch","previous","batch_checks")
        val loops = args.getString("loops","12").toInt()
        require(loops in 1..100)
        val driver = InstrumentationRegistry.getInstrumentation()
        val ctx = driver.targetContext
        check(isTestEmulator())
        check(!File(ctx.filesDir,"musegadget/pairing.json").exists())
        val prefs = ctx.getSharedPreferences("screen", Context.MODE_PRIVATE)
        val saved = prefs.all
        val screen = driver.startActivitySync(Intent(ctx,ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            for (i in 1..120) {
                if (GadgetService.lastState=="unpaired" && ScreenAccess.connected!=null) break
                Thread.sleep(100)
            }
            check(GadgetService.lastState=="unpaired" && ScreenAccess.connected!=null) {
                "startup failed: service=${GadgetService.lastState} accessibility=${ScreenAccess.connected != null}"
            }
            val bridge = checkNotNull(DeviceBridge.current)
            driver.runOnMainSync {
                val target = if (keypad) "Keypad" else "Fixture"
                screen.startActivity(Intent().setClassName("io.github.yamichi77.musedroid.fixture","io.github.yamichi77.musedroid.fixture.$target")
                    .putExtra("delayFirstTap", mode == "batch_checks")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            var ready = false
            for (i in 1..100) {
                driver.runOnMainSync {
                    ready = ScreenAccess.connected?.rootInActiveWindow?.packageName == "io.github.yamichi77.musedroid.fixture"
                }
                if (ready) break
                Thread.sleep(80)
            }
            check(ready) { "fixture did not become active" }
            Thread.sleep(300)
            if (mode == "checks") checkInterruptedRead(bridge)
            val mainDelay = if (mode == "batch_checks") checkFirstTapTimeout(bridge) else null
            if (mode == "effects") {
                checkEffects(bridge)
                driver.sendStatus(2, Bundle().apply { putString("speed_result", """{"effects":"passed"}""") })
                return
            }
            val py = Python.getInstance().getModule("builtins")
            val scope = py.callAttr("dict")
            for (file in if (keypad) listOf("ui_speed.py", "keypad.py") else listOf("ui_speed.py")) {
                val code = driver.context.assets.open(file).bufferedReader().use { it.readText() }
                py.callAttr("exec", code, scope)
            }
            val original = bridge.showEffects
            val report = try {
                driver.runOnMainSync { bridge.showEffects = args.getString("effects", "on") == "on" }
                scope.callAttr("get","run")!!.call(mode, loops).toString()
            } finally {
                driver.runOnMainSync { bridge.showEffects = original }
            }
            val result = if (mainDelay == null) report else JSONObject(report).put("main_wait_ms", mainDelay).toString()
            driver.sendStatus(2,Bundle().apply { putString("speed_result",result) })
        } finally {
            try {
                // On Android 10 a force-stop at the end of instrumentation can leave the
                // service stuck in "binding" for the next run. The host restores the setting.
                if (args.getString("detachAccess") == "true") {
                    driver.runOnMainSync { ScreenAccess.connected?.disableSelf() }
                    val until = DeviceBridge.now() + 3000
                    while (ScreenAccess.connected != null && DeviceBridge.now() < until) Thread.sleep(25)
                    check(ScreenAccess.connected == null) { "Accessibility did not unbind" }
                }
            } finally {
                try {
                    driver.runOnMainSync { GadgetService.stop(ctx); screen.finish() }
                } finally {
                    // Instrumentation can terminate the process before apply() writes
                    // the last change. Flush just the two test settings off the UI thread.
                    val restore = prefs.edit().putString("mode", saved["mode"] as? String)
                    val effects = saved["show_effects"] as? Boolean
                    if (effects == null) restore.remove("show_effects")
                    else restore.putBoolean("show_effects", effects)
                    check(restore.commit()) { "Could not restore screen settings" }
                }
            }
        }
    }

    private fun checkFirstTapTimeout(bridge: DeviceBridge): Long {
        val pkg = "io.github.yamichi77.musedroid.fixture"
        fun command(name: String, args: JSONObject, budget: Int = 3000): JSONObject {
            val reply = JSONObject(bridge.execute(name, args.toString(), budget, false))
            check(reply.getBoolean("ok")) { reply.optString("error") }
            return reply.getJSONObject("payload")
        }
        val keys = org.json.JSONArray().put("1").put("2")
        val result = command("ui.batch", obj("package" to pkg, "keys" to keys), 450)
        check(result.getString("state") == "stopped" && result.optBoolean("unconfirmed"))
        check(result.getInt("dispatched") == 0 && result.getInt("observed") == 0)
        check(result.getString("next") == "ui.read" && !result.getJSONObject("after").getBoolean("ok"))
        // The fixture is still inside the first ACTION_CLICK for at least 500 ms.
        val before = DeviceBridge.now()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { }
        val delay = DeviceBridge.now() - before
        check(delay < 350) { "Main thread blocked by target app for $delay ms after timeout" }
        val screen = command("ui.read", JSONObject())
        check(screen.getString("package") == pkg)
        check(screen.getJSONArray("nodes").getJSONObject(0).getString("text") == "1")
        command("ui.click", obj("package" to pkg, "label" to "AC"))
        // The next two clicks on "2" change the display but the app reports false.
        // Neither the first key nor an intermediate key can be assumed to have failed.
        for ((input, shown) in listOf("23" to "2", "123" to "12")) {
            val keysToSend = org.json.JSONArray(input.map { it.toString() })
            val args = obj("package" to pkg, "keys" to keysToSend)
            val reply = JSONObject(bridge.execute("ui.batch", args.toString(), 3000, false))
            val actual = command("ui.read", JSONObject()).getJSONArray("nodes").getJSONObject(0).getString("text")
            check(actual == shown) { "Unexpected input after a missing tap acknowledgement" }
            check(reply.getBoolean("ok")) { "Batch progress missing for $shown, displayed=$actual" }
            val stopped = reply.getJSONObject("payload")
            check(stopped.getString("state") == "stopped" && stopped.optBoolean("unconfirmed"))
            check(stopped.getInt("dispatched") == shown.length - 1 && stopped.getInt("observed") == shown.length - 1)
            check(stopped.getString("next") == "ui.read" && !stopped.getJSONObject("after").getBoolean("ok"))
            command("ui.click", obj("package" to pkg, "label" to "AC"))
        }
        return delay
    }

    private fun checkInterruptedRead(bridge: DeviceBridge) {
        val driver = InstrumentationRegistry.getInstrumentation()
        val access = checkNotNull(ScreenAccess.connected)
        val params = obj("package" to "io.github.yamichi77.musedroid.fixture", "label" to "+1")
        lateinit var op: ScreenAccess.Operation
        driver.runOnMainSync {
            op = access.Operation("ui.click", params) { check(bridge.mode == "control") }
        }
        val sample = op.sample()
        check(sample.tree.getOrThrow().state.resolve(ButtonKey("+1", false)) != null)
        driver.runOnMainSync {
            // The window changes between the reader's snapshot and the main looper's commit.
            access.invalidateFrame()
            val failure = runCatching { op.advance(sample) }.exceptionOrNull()
            check(failure is DeviceBridge.Denied && failure.message == "window changed")
        }
        val original = bridge.mode
        try {
            driver.runOnMainSync { bridge.setMode("read") }
            check(!JSONObject(bridge.execute("ui.click", params.toString(), 3000, false)).getBoolean("ok"))
            check(JSONObject(bridge.execute("ui.read", "{}", 3000, false)).getBoolean("ok"))
        } finally {
            driver.runOnMainSync { bridge.setMode(original) }
        }
        // ui_speed.py checks that its first accepted +1 is still the first tap.
    }

    private fun checkEffects(bridge: DeviceBridge) {
        val driver = InstrumentationRegistry.getInstrumentation()
        val original = bridge.showEffects
        fun layers() = WindowInspector.getGlobalWindowViews().filterIsInstance<ActionEffects>()
        fun tap(key: String) = JSONObject(bridge.execute("ui.click",
            obj("package" to "io.github.yamichi77.musedroid.fixture", "label" to key).toString(), 3000, false))
        try {
            driver.runOnMainSync { bridge.showEffects = true }
            check(!tap("missing").getBoolean("ok"))
            driver.runOnMainSync { check(layers().isEmpty()) }
            check(tap("+1").getBoolean("ok"))
            driver.runOnMainSync {
                val layer = layers().single()
                val attrs = layer.layoutParams as LayoutParams
                check(attrs.type == LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                val flags = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE
                check(attrs.flags and flags == flags)
                check(ScreenAccess.connected?.rootInActiveWindow?.packageName == "io.github.yamichi77.musedroid.fixture")
                bridge.showEffects = false
                check(layers().isEmpty())
            }
            check(tap("+1").getBoolean("ok"))
            driver.runOnMainSync { check(layers().isEmpty()); bridge.showEffects = true }
            check(tap("+1").getBoolean("ok"))
            driver.runOnMainSync { check(layers().size == 1) }
            Thread.sleep(ActionEffects.CURSOR_MS + 200)
            driver.runOnMainSync { check(layers().isEmpty()) }
        } finally {
            driver.runOnMainSync { bridge.showEffects = original }
        }
    }
}
