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
        Assume.assumeTrue(isTestEmulator())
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
                val icon = checkNotNull(MuseAvatar.icon)
                check(icon === MuseAvatar.icon && icon.getPixel(128, 128) == color)
                val frame = render()
                check(frame.getPixel(131, 116) == color && frame.getPixel(131, 145) == color)
                check(frame.getPixel(116, 131) != color)
            }
            file.writeText("""{"pairing_id":"another-fixture"}""")
            MuseAvatar.load(ctx)
            check(MuseAvatar.image==null && MuseAvatar.icon==null)
            check(render().getPixel(131, 131) == 0)
        } finally { file.delete(); MuseAvatar.clear(ctx); driver.runOnMainSync { b.close() } }
        if (InstrumentationRegistry.getArguments().getString("fixtureIcon")=="true") {
            File(ctx.getExternalFilesDir(null),"MuseDroid-icon.png").writeBytes(out.toByteArray())
        }
    }
    @Suppress("DEPRECATION")
    private fun legacyTestLocation(manager: android.location.LocationManager) {
        // API 29 lacks 'cmd location'. Only the opt-in, isolated emulator receives mock_location.
        val network = android.location.LocationManager.NETWORK_PROVIDER
        manager.addTestProvider(network, false, false, false, false, false, false, false,
            android.location.Criteria.POWER_LOW, android.location.Criteria.ACCURACY_COARSE)
        try {
            manager.setTestProviderEnabled(network, true)
            manager.setTestProviderLocation(network, android.location.Location(network).apply {
                latitude = 12.35
                longitude = 45.65
                accuracy = 500f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
                // The network provider's coarse fix on Android 10 is a separate payload.
                val coarse = android.location.Location(this)
                extras = android.os.Bundle().apply { putParcelable("noGPSLocation", coarse) }
            })
        } catch (e: Exception) {
            manager.removeTestProvider(network)
            throw e
        }
    }

    @Test fun automaticSharing() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtualShare")=="true")
        check(isTestEmulator())
        check(!File(ctx.filesDir,"musegadget/pairing.json").exists())
        val screen = driver.startActivitySync(Intent(ctx,ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Startup.ensurePython(ctx)
        val py = Python.getInstance().getModule("androidtv.service")
        val original = py["post"]
        val legacy = if (android.os.Build.VERSION.SDK_INT == 29)
            ctx.getSystemService(android.location.LocationManager::class.java) else null
        var mockInstalled = false
        try {
            if (legacy != null) {
                legacyTestLocation(legacy)
                mockInstalled = true
            }
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" && screen.hasWindowFocus() }
            val b = checkNotNull(DeviceBridge.current)
            if (legacy != null) {
                val fix = legacy.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                check(AutoShare.approximate(fix) != null) { "Legacy fixture has no usable coarse fix" }
            }
            val builtins = Python.getInstance().getModule("builtins")
            val scope = py["__dict__"]
            builtins.callAttr("exec", "def post(text, jpeg, allowed):\n    assert allowed.getAsBoolean()\n    if jpeg is None: return '12.3' in text and '45.6' in text\n    blob=bytes(jpeg)\n    return len(blob)>1000 and blob[:2]==bytes([255,216])",scope)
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
            checkExpiredShare(b)
            if (android.os.Build.VERSION.SDK_INT >= 30) checkLateLocation()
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
            if (mockInstalled) legacy?.removeTestProvider(android.location.LocationManager.NETWORK_PROVIDER)
        }
        waitFor { DeviceBridge.current == null }
    }

    private fun checkExpiredShare(bridge: DeviceBridge) {
        val original = GadgetService.notificationCheck
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        // Keep the normal permission check, but hold it past the command deadline.
        GadgetService.notificationCheck = { context ->
            entered.countDown()
            check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
            original(context)
        }
        try {
            val response = org.json.JSONObject(bridge.execute("location.request", "{}", 400, false))
            check(entered.count == 0L && !response.getBoolean("ok") && response.getString("error").contains("timeout"))
        } finally {
            GadgetService.notificationCheck = original
            release.countDown()
            driver.runOnMainSync { }
        }
        check(bridge.autoState == "idle") { "Expired share started: ${bridge.autoState}" }
        val notices = ctx.getSystemService(android.app.NotificationManager::class.java)
        waitFor { notices.activeNotifications.none { it.id == 7 } }
    }

    private fun checkLateLocation() {
        // The location callback is posted to main. Expire or revoke the request before it runs.
        for (expired in listOf(true, false)) {
            val done = java.util.concurrent.CountDownLatch(1)
            var result: String? = "pending"
            driver.runOnMainSync {
                var clock = 1000L
                var connected = true
                val task = AutoShare(ctx, now = { clock }) { connected }
                task.start("location") { text, _ -> result = text; done.countDown() }
                check(done.count == 1L)
                if (expired) clock += 20_000 else connected = false
            }
            check(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            check(result == null) { "A late location was delivered" }
        }
    }
    @Test fun pairingVector() = runProbe("check_pairing",asset("link_pairing_v5.json"))
    @Test fun noiseTransport() = runProbe("check_noise")
    @Test fun trustStore() = runProbe("check_trust_store")
    @Test fun stopPreventsQueuedWork() = runProbe("check_stopping_service")

    @Test fun firstSnapshotIncludesStickyBattery() {
        val last = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        Assume.assumeTrue(last != null && last.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 0) > 0 &&
            last.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) >= 0)
        driver.runOnMainSync {
            val hub = SensorHub(ctx) { _, _ -> }
            try {
                // Read before the main looper can deliver the first broadcast callback.
                check(hub.snapshot().getJSONObject("battery").getDouble("percent") in 0.0..100.0)
            } finally { hub.close() }
        }
    }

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

    @Test fun chooseNotificationApp() {
        val fixture = "${ctx.packageName}.fixture"
        Assume.assumeTrue(isTestEmulator() &&
            ctx.packageManager.getLaunchIntentForPackage(fixture) != null)
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        val screen = driver.startActivitySync(Intent(ctx, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun click(text: String) {
            val views = ArrayList<android.view.View>()
            screen.window.decorView.findViewsWithText(views, text, android.view.View.FIND_VIEWS_WITH_TEXT)
            check(views.single { it.isClickable }.performClick())
        }
        try {
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" && screen.hasWindowFocus() }
            val b = checkNotNull(DeviceBridge.current)
            driver.runOnMainSync {
                GadgetService.connectionChanged("connected")
                click("共有・設定")
                click("通知元アプリを選ぶ")
            }
            waitFor { !screen.hasWindowFocus() }
            driver.waitForIdleSync()
            driver.runOnMainSync {
                val rows = ArrayList<android.view.View>()
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach {
                    it.findViewsWithText(rows, fixture, android.view.View.FIND_VIEWS_WITH_TEXT)
                }
                val row = rows.single()
                val list = generateSequence(row.parent) { it.parent }.filterIsInstance<android.widget.ListView>().first()
                val index = list.getPositionForView(row)
                check(list.performItemClick(row, index, list.getItemIdAtPosition(index)))
                check(b.selected == fixture && !b.notificationAlert)
            }
        } finally {
            driver.runOnMainSync { GadgetService.stop(ctx); screen.finish() }
            waitFor { DeviceBridge.current == null }
        }
    }

    @Test fun runtimeExitAfterMultipleStarts() {
        Assume.assumeTrue(isTestEmulator())
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        val screen = driver.startActivitySync(Intent(ctx, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Startup.ensurePython(ctx)
        val py = Python.getInstance()
        val service = py.getModule("androidtv.service")
        val original = service["main"]
        val scope = py.getModule("builtins").callAttr("dict")
        py.getModule("builtins").callAttr("exec", """
            import threading
            exit_now = threading.Event()
            def main(files, cache, name, native, *args):
                native.updateState("unpaired")
                exit_now.wait(10)
        """.trimIndent(), scope)
        try {
            service.put("main", scope.callAttr("get", "main"))
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" }
            val first = checkNotNull(DeviceBridge.current)
            driver.runOnMainSync { repeat(2) { check(GadgetService.start(ctx)) } }
            driver.waitForIdleSync()
            check(DeviceBridge.current === first)
            scope.callAttr("get", "exit_now")!!.callAttr("set")
            repeat(40) {
                if (DeviceBridge.current == null && GadgetService.lastState == "stopped") return
                Thread.sleep(50)
            }
            error("service retained an exited runtime")
        } finally {
            scope.callAttr("get", "exit_now")!!.callAttr("set")
            service.put("main", original)
            driver.runOnMainSync { GadgetService.stop(ctx); screen.finish() }
            waitFor { DeviceBridge.current == null }
        }
    }

    @Test fun closingBridgeReleasesQueuedCommand() {
        val result = java.util.concurrent.CompletableFuture<String>()
        driver.runOnMainSync {
            val bridge = DeviceBridge(ctx.applicationContext as android.app.Application)
            try {
                val caller = Thread { result.complete(bridge.execute("screen.clear", "{}", 5000, false)) }
                caller.start()
                // Hold the looper only until the caller is waiting for its posted work.
                val until = DeviceBridge.now() + 1000
                while (caller.state != Thread.State.TIMED_WAITING && !result.isDone && DeviceBridge.now() < until)
                    Thread.sleep(1)
                check(caller.state == Thread.State.TIMED_WAITING)
            } finally { bridge.close() }
        }
        val response = org.json.JSONObject(result.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS))
        check(!response.getBoolean("ok") && response.getString("error").contains("inactive"))
    }

    @Test fun optionalServiceTypesRefused() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("virtualTypes") == "true")
        check(isTestEmulator() && android.os.Build.VERSION.SDK_INT >= 30)
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(ctx.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
        val driverStart = GadgetService.startForegroundTyped
        val screen = driver.startActivitySync(Intent(ctx, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val optional = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        try {
            GadgetService.startForegroundTyped = { service, id, note, types ->
                if (types and optional != 0) throw SecurityException("optional type unavailable")
                driverStart(service, id, note, types)
            }
            driver.runOnMainSync { check(GadgetService.start(ctx)) }
            waitFor { GadgetService.lastState == "unpaired" }
            val bridge = checkNotNull(DeviceBridge.current)
            driver.runOnMainSync {
                AutoShare.set(ctx, "camera", true)
                check(!GadgetService.readyFor("camera"))
                GadgetService.microphoneActive(true)
            }
            driver.waitForIdleSync()
            check(GadgetService.lastState == "unpaired" && GadgetService.micRefused)
            check(DeviceBridge.current === bridge && !GadgetService.readyFor("camera"))
            check(org.json.JSONObject(bridge.execute("device.status", "{}", 2000, false))
                .getJSONObject("payload").getBoolean("camera_auto").not())
        } finally {
            GadgetService.startForegroundTyped = driverStart
            driver.runOnMainSync {
                AutoShare.reset(ctx)
                GadgetService.microphoneActive(false)
                GadgetService.stop(ctx)
                screen.finish()
            }
            waitFor { DeviceBridge.current == null }
        }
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

    @Test fun partialAudioReads() {
        // One frame split at odd offsets. Unwritten parts of the shared buffer must stay out of PCM.
        for (rate in listOf(24000, 48000)) {
            val input = ShortArray(rate / 25) { (it * 5719).toShort() }
            val expected = if (rate == 24000) input else Resample.down48to24(input)
            val source = object : CaptureSource {
                override val sampleRate = rate
                private var pos = 0
                override fun start() = true
                override fun stop() {}
                override fun read(into: ShortArray): Int {
                    val n = minOf(317, input.size - pos)
                    input.copyInto(into, 0, pos, pos + n)
                    pos += n
                    return n
                }
            }
            val audio = CallAudio(ctx, source)
            try {
                check(audio.start())
                waitFor { audio.queuedCaptureBytes() == 1920 }
                val bytes = checkNotNull(audio.readFrame())
                val pcm = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (sample in expected) check(pcm.short == sample)
                check(!pcm.hasRemaining() && audio.readFrame() == null && audio.captureDropped == 0)
            } finally { audio.close() }
        }
    }

    @Test fun callScreenTracksTranscriptAndHangup() {
        Assume.assumeTrue(isTestEmulator())
        check(!CallSession.isActive())
        val oldMic = Hardware.micOverride
        val oldCheck = CallSession.permissionCheck
        val oldEngine = CallSession.engine
        val oldFactory = CallSession.audioFactory
        val end = java.util.concurrent.CountDownLatch(1)
        val input = object : CaptureSource {
            override val sampleRate = 24000
            override fun start() = true
            override fun read(into: ShortArray): Int { Thread.sleep(20); return 0 }
            override fun stop() {}
        }
        val screen = driver.startActivitySync(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            Hardware.micOverride = true
            CallSession.permissionCheck = { true }
            CallSession.audioFactory = { CallAudio(it, input) }
            CallSession.engine = object : CallEngine {
                override fun run(audio: CallAudio, listener: CallListener, optionsJson: String): org.json.JSONObject {
                    listener.onEvent("""{"type":"state","state":"ready"}""")
                    listener.onEvent("""{"type":"transcript","response_id":"a","text":"仮"}""")
                    listener.onEvent("""{"type":"transcript_done","response_id":"a","text":"確定"}""")
                    for (word in listOf("続き", "です")) {
                        listener.onEvent(obj("type" to "transcript", "response_id" to "b", "text" to word).toString())
                    }
                    listener.onEvent("""{"type":"working","working":true}""")
                    check(end.await(8, java.util.concurrent.TimeUnit.SECONDS))
                    return obj("ok" to true, "reason" to "hung_up")
                }
                override fun hangUp(): Boolean { end.countDown(); return true }
            }
            driver.runOnMainSync { check(CallSession.start(ctx)) }
            waitFor { CallSession.state == "thinking" }
            val keep = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            driver.waitForIdleSync()
            driver.runOnMainSync {
                val text = screen.window.decorView.findViewWithTag<android.widget.TextView>("call_transcript")
                check(text.text.toString() == "確定\n\n続きです")
                check(screen.window.attributes.flags and keep != 0)
                CallSession.hangUp()
            }
            waitFor { !CallSession.isActive() }
            driver.waitForIdleSync()
            driver.runOnMainSync { check(screen.window.attributes.flags and keep == 0) }
            check(CallSession.endReason == "hung_up")
        } finally {
            end.countDown()
            CallSession.hangUp()
            driver.runOnMainSync { screen.finish() }
            waitFor { !CallSession.isActive() }
            CallSession.engine = oldEngine
            CallSession.audioFactory = oldFactory
            CallSession.permissionCheck = oldCheck
            Hardware.micOverride = oldMic
        }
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
        check(isTestEmulator())
        check(Startup.missingBlePermissions(ctx).isEmpty())
        val ble = BleTransport()
        try {
            ble.open(ctx,"MuseGadgetTEST01")
            check(ble.is_open())
        } finally { ble.shutdown() }
        check(!ble.is_open())

        // Two screens can overlap briefly when Android recreates the pairing activity.
        val candidates = listOf(BleTransport(), BleTransport())
        val gate = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val starts = candidates.mapIndexed { i, transport ->
                pool.submit {
                    gate.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    transport.open(ctx, "MuseGadgetTEST0${i + 2}")
                }
            }
            starts.forEach { it.get(25, java.util.concurrent.TimeUnit.SECONDS) }
            check(candidates.count { it.is_open() } == 1) { "overlapping pairing windows" }
            val current = candidates.single { it.is_open() }
            candidates.single { it !== current }.shutdown()
            check(current.is_open())
        } finally {
            candidates.forEach { it.shutdown() }
            pool.shutdownNow()
        }
        check(candidates.none { it.is_open() })
    }
}

