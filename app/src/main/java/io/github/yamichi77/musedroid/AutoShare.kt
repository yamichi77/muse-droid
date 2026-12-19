package io.github.yamichi77.musedroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.location.Location
import android.location.LocationManager
import android.media.ImageReader
import android.os.*
import java.util.Locale

/** One visible request at a time. No polling, files, or background location grant. */
class AutoShare(
    private val ctx: Context,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    internal val authorized: () -> Boolean,
) {
    companion object {
        private const val ACQUIRE_MS = 20_000L
        val kinds = listOf("camera", "location")
        fun label(kind: String) = if (kind == "camera") "写真" else "概略位置"
        fun permission(kind: String) = if (kind == "camera") Manifest.permission.CAMERA else Manifest.permission.ACCESS_COARSE_LOCATION
        fun flag(kind: String) = when {
            kind == "location" -> ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            Build.VERSION.SDK_INT >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            else -> 0
        }
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("auto_share", Context.MODE_PRIVATE)
        // Pairing changes run on a worker and must not proceed if opt-out wasn't saved.
        @SuppressLint("ApplySharedPref")
        fun reset(ctx: Context) { check(prefs(ctx).edit().clear().commit()) }

        // The SDK can also report revocation while the dashboard is open. Stop sharing
        // immediately in memory. A later pairing still commits its own reset before binding.
        fun ownerRemoved(ctx: Context) {
            val settings = prefs(ctx)
            if (kinds.any { settings.contains(it) }) SharingSettings.save(settings) { clear() }
        }

        fun enabled(ctx: Context, kind: String): Boolean {
            val settings = prefs(ctx)
            if (!settings.getBoolean(kind, false)) return false
            if (ctx.checkSelfPermission(permission(kind)) == PackageManager.PERMISSION_GRANTED) return true
            // A later one-time grant for a manually reviewed capture must not restore automation.
            SharingSettings.save(settings) { remove(kind) }
            return false
        }
        fun set(ctx: Context, kind: String, on: Boolean) {
            require(kind in kinds)
            check(!on || ctx.checkSelfPermission(permission(kind)) == PackageManager.PERMISSION_GRANTED)
            SharingSettings.save(prefs(ctx)) { putBoolean(kind, on) }
            GadgetService.refreshSharing()
        }
        fun approximate(loc: Location?): String? {
            if (loc == null || SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos !in 0L..300_000_000_000L) return null
            if (loc.latitude !in -90.0..90.0 || loc.longitude !in -180.0..180.0 ||
                !loc.accuracy.isFinite() || loc.accuracy < 0f) return null
            return String.format(Locale.ROOT,"おおよその緯度 %.2f、経度 %.2f（精度 約%.0f m）",loc.latitude,loc.longitude,maxOf(loc.accuracy,1000f))
        }
    }
    var kind: String? = null
        private set
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val signal = CancellationSignal()
    private var finished = false
    private var deliver: ((String?,ByteArray?)->Unit)? = null
    private val timeout = Runnable { finish(null) }
    private var deadline = 0L
    // A delayed handler can run after a callback already queued during sleep or a UI stall.
    internal fun inTime() = authorized() && now() < deadline

    fun cancel() { deliver = null; finish(null) }
    private fun finish(text: String?, bytes: ByteArray? = null) {
        if (finished) return
        finished = true
        main.removeCallbacks(timeout)
        signal.cancel()
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        val cb = deliver
        deliver = null
        if (text != null && inTime()) cb?.invoke(text, bytes) else cb?.invoke(null, null)
    }
    @SuppressLint("MissingPermission")
    fun start(kind: String, callback: (String?,ByteArray?)->Unit) {
        check(!finished && deliver == null)
        this.kind = kind
        deliver = callback
        deadline = now() + ACQUIRE_MS
        main.postDelayed(timeout, ACQUIRE_MS)
        try {
            check(enabled(ctx, kind))
            if (kind == "camera") photo() else {
                val lm = ctx.getSystemService(LocationManager::class.java)
                val network = LocationManager.NETWORK_PROVIDER
                check(lm.isProviderEnabled(network))
                check(inTime())
                if (Build.VERSION.SDK_INT >= 30) lm.getCurrentLocation(network, signal, ctx.mainExecutor) { finish(approximate(it)) }
                else finish(approximate(lm.getLastKnownLocation(network)))
            }
        } catch (_: Exception) { finish(null) }
    }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun photo() {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.first {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        val info = cm.getCameraCharacteristics(id)
        val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.JPEG)
        val size = sizes.filter { it.width <= 1600 && it.height <= 1200 }.maxByOrNull { it.width * it.height }
            ?: sizes.minBy { it.width * it.height }
        val rotation = ctx.getSystemService(android.view.WindowManager::class.java).defaultDisplay.rotation
        val angle = ((info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) - rotation * 90 + 360) % 360
        val r = ImageReader.newInstance(size.width,size.height,ImageFormat.JPEG,2)
        reader = r
        r.setOnImageAvailableListener({ src ->
            if (!finished) {
                if (!inTime()) return@setOnImageAvailableListener finish(null)
                val jpeg = runCatching {
                    src.acquireLatestImage()?.use { image ->
                        val buf = image.planes.first().buffer
                        check(buf.remaining() in 1..4_000_000)
                        ByteArray(buf.remaining()).also { buf.get(it) }
                    }
                }.getOrNull()
                if (jpeg == null) finish(null) else finish("依頼された背面カメラの写真です。",jpeg)
            }
        }, main)
        check(inTime())
        cm.openCamera(id,object: CameraDevice.StateCallback() {
            override fun onDisconnected(c: CameraDevice) { c.close(); finish(null) }
            override fun onError(c: CameraDevice, error: Int) { c.close(); finish(null) }
            override fun onOpened(c: CameraDevice) {
                if (finished || !inTime()) { c.close(); finish(null); return }
                device = c
                try {
                    c.createCaptureSession(listOf(r.surface),object: CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) { s.close(); finish(null) }
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (finished || !inTime()) { s.close(); finish(null); return }
                            session = s
                            try {
                                val shot = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(r.surface)
                                    set(CaptureRequest.JPEG_ORIENTATION,angle)
                                    set(CaptureRequest.JPEG_QUALITY,85.toByte())
                                }.build()
                                check(inTime())
                                s.capture(shot,object: CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) { finish(null) }
                                },main)
                            } catch (_: Exception) { finish(null) }
                        }
                    },main)
                } catch (_: Exception) { finish(null) }
            }
        },main)
    }
}
