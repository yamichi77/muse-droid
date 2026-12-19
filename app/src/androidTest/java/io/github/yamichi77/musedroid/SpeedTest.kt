package io.github.yamichi77.musedroid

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
        check(android.os.Build.MODEL.contains("sdk_gphone"))
        check(!File(ctx.filesDir,"musegadget/pairing.json").exists())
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
            driver.sendStatus(2,Bundle().apply { putString("speed_result",report) })
        } finally {
            driver.runOnMainSync { GadgetService.stop(ctx); screen.finish() }
        }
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
