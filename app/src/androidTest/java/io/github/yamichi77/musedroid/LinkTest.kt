package io.github.yamichi77.musedroid

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import org.junit.*
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class LinkTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext
    private fun asset(n: String) = driver.context.assets.open(n).bufferedReader().use { it.readText() }
    private fun runProbe(name: String, vararg args: Any) {
        Startup.ensurePython(ctx)
        val py = Python.getInstance().getModule("builtins")
        val scope = py.callAttr("dict")
        py.callAttr("exec", asset("runtime_checks.py"), scope)
        requireNotNull(scope.callAttr("get",name)).call(*args)
    }
    @Test fun avatarSync() {
        Assume.assumeTrue(android.os.Build.MODEL.contains("sdk_gphone"))
        val file = File(ctx.filesDir, "musegadget/pairing.json")
        check(!file.exists())
        Startup.ensurePython(ctx)
        val b = DeviceBridge(ctx.applicationContext as android.app.Application)
        val out = java.io.ByteArrayOutputStream()
        for ((width,height) in listOf(256 to 128,128 to 256,256 to 256)) {
            val original = android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
            original.eraseColor(android.graphics.Color.BLUE)
            original.setPixel(0,0,android.graphics.Color.RED)
            original.setPixel(width-1,height-1,android.graphics.Color.GREEN)
            val icon = MuseAvatar.iconBitmap(original)
            val x=(256-width)/2
            val y=(256-height)/2
            check(icon.getPixel(x,y)==android.graphics.Color.RED)
            check(icon.getPixel(255-x,255-y)==android.graphics.Color.GREEN)
            if (x+y>0) check(icon.getPixel(0,0)==android.graphics.Color.TRANSPARENT)
        }
        val mark = ctx.getDrawable(android.R.drawable.btn_star_big_on)!!
        val bitmap = android.graphics.Bitmap.createBitmap(256,256,android.graphics.Bitmap.Config.ARGB_8888)
        mark.setBounds(0,0,256,256)
        mark.draw(android.graphics.Canvas(bitmap))
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out)
        try {
            file.parentFile!!.mkdirs()
            file.writeText("""{"pairing_id":"avatar-fixture"}""")
            runProbe("check_avatar",b,out.toByteArray())
            MuseAvatar.load(ctx)
            check(MuseAvatar.image?.width==256)
            MuseAvatar.exportIcon(ctx)
            check(File(ctx.getExternalFilesDir(null),"MuseDroid-icon.png").length()>0)
            val pointer = MusePointer()
            pointer.begin(0, false)
            fun render(): android.graphics.Bitmap {
                val canvas = android.graphics.Canvas(bitmap)
                bitmap.eraseColor(0)
                pointer.draw(canvas, 100f, 100f, 256f, 256f, 250, true)
                return bitmap
            }
            // The same cursor must follow image changes and forget the previous pairing.
            for (color in listOf(android.graphics.Color.BLUE, android.graphics.Color.GREEN)) {
                val portrait = android.graphics.Bitmap.createBitmap(32, 64, android.graphics.Bitmap.Config.ARGB_8888)
                portrait.eraseColor(color)
                val data = java.io.ByteArrayOutputStream()
                portrait.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, data)
                check(MuseAvatar.store(ctx, b, data.toByteArray(), color.toString()))
                val frame = render()
                check(frame.getPixel(131, 116) == color && frame.getPixel(131, 145) == color)
                check(frame.getPixel(116, 131) != color)
            }
            file.writeText("""{"pairing_id":"another-fixture"}""")
            MuseAvatar.load(ctx)
            check(MuseAvatar.image==null)
            check(render().getPixel(131, 131) == 0)
        } finally { file.delete(); MuseAvatar.clear(ctx); driver.runOnMainSync { b.close() } }
        if (InstrumentationRegistry.getArguments().getString("fixtureIcon")=="true") {
            File(ctx.getExternalFilesDir(null),"MuseDroid-icon.png").writeBytes(out.toByteArray())
        }
    }
    @Test fun automaticSharing() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtualShare")=="true")
        check(android.os.Build.MODEL.contains("sdk_gphone"))
        check(!File(ctx.filesDir,"musegadget/pairing.json").exists())
        val screen = driver.startActivitySync(Intent(ctx,ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Startup.ensurePython(ctx)
        val py = Python.getInstance().getModule("androidtv.service")
        val original = py["post"]
        try {
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" && screen.hasWindowFocus() }
            val b = checkNotNull(DeviceBridge.current)
            val builtins = Python.getInstance().getModule("builtins")
            val scope = py["__dict__"]
            builtins.callAttr("exec", "def post(text, jpeg=None):\n    if jpeg is None: return '12.3' in text and '45.6' in text\n    blob=bytes(jpeg)\n    return len(blob)>1000 and blob[:2]==bytes([255,216])",scope)
            driver.runOnMainSync {
                GadgetService.connectionChanged("connected")
                for (kind in AutoShare.kinds) {
                    AutoShare.set(ctx,kind,true)
                    check(GadgetService.readyFor(kind))
                }
            }
            driver.waitForIdleSync()
            driver.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            Thread.sleep(700)
            for (kind in AutoShare.kinds) {
                val result = b.execute("$kind.request","{}",5000,false)
                check(org.json.JSONObject(result).getBoolean("ok")) { result }
                waitFor { b.autoState == "sent" || b.autoState == "unconfirmed" }
                check(b.autoState == "sent" && b.request.isEmpty()) { "$kind: ${b.autoState}" }
            }
            driver.runOnMainSync {
                b.adbUntil = DeviceBridge.now()+10000
            }
            check(b.execute("camera.request","{}",5000,true).contains("waiting_for_owner"))
            val old = android.location.Location("fake").apply { elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()-400_000_000_000L }
            check(AutoShare.approximate(old)==null)
        } finally {
            py.put("post",original)
            driver.runOnMainSync { AutoShare.reset(ctx); GadgetService.stop(ctx); screen.finish() }
        }
        waitFor { DeviceBridge.current == null }
    }
    @Test fun pairingVector() = runProbe("check_pairing",asset("link_pairing_v5.json"))
    @Test fun noiseTransport() = runProbe("check_noise")
    @Test fun trustStore() = runProbe("check_trust_store")
    @Test fun serviceRoundtrip() {
        check(!File(ctx.filesDir,"musegadget/pairing.json").exists())
        val screen = driver.startActivitySync(Intent(ctx,ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" && screen.hasWindowFocus() }
            runProbe("check_commands")
        } finally {
            driver.runOnMainSync { GadgetService.stop(ctx); screen.finish() }
        }
        waitFor { DeviceBridge.current == null && GadgetService.lastState=="stopped" }
    }
    private fun waitFor(ready: () -> Boolean) {
        repeat(180) { if (ready()) return; Thread.sleep(100) }
        error("timeout: ${GadgetService.lastState}")
    }
@Test fun syntheticAudio() {
        val source = object: CaptureSource {
            override val sampleRate = 24000
            @Volatile var alive = true
            override fun start() = true
            override fun read(into: ShortArray): Int {
                Thread.sleep(40)
                if (!alive) return -1
                into.fill(321)
                return into.size
            }
            override fun stop() { alive = false }
        }
        val audio = CallAudio(ctx, source)
        try {
            check(audio.start())
            waitFor { audio.queuedCaptureBytes() >= 1920 }
            val frame = checkNotNull(audio.readFrame())
            check(frame.size == 1920 && frame[0].toInt() == 65 && frame[1].toInt() == 1)
            check(audio.write(ByteArray(1920)) >= 0)
        } finally { audio.close() }
        check(!source.alive)
    }

    @Test fun setupActivityWithNoToken() {
        check(!File(ctx.filesDir, "musegadget/sdk_token").exists())
        val screen = driver.startActivitySync(Intent(ctx,PairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        driver.runOnMainSync {
            check(screen.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            screen.finish()
        }
    }

    @Test fun virtualBluetooth() {
        // Opt-in emulator check, with no real token and no physical phone.
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtualBle")=="true")
        check(android.os.Build.MODEL.contains("sdk_gphone"))
        check(Startup.missingBlePermissions(ctx).isEmpty())
        val ble = BleTransport()
        try {
            ble.open(ctx,"MuseGadgetTEST01")
            check(ble.is_open())
        } finally { ble.shutdown() }
        check(!ble.is_open())
    }
}

