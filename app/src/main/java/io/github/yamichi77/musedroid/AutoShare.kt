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
class AutoShare(private val ctx: Context) {
    companion object {
        val kinds = listOf("camera", "location")
        fun label(kind: String) = if (kind == "camera") "写真" else "概略位置"
        fun permission(kind: String) = if (kind == "camera") Manifest.permission.CAMERA else Manifest.permission.ACCESS_COARSE_LOCATION
        fun flag(kind: String) = when {
            kind == "location" -> ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            Build.VERSION.SDK_INT >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            else -> 0
        }
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("auto_share", Context.MODE_PRIVATE)
        fun reset(ctx: Context) { prefs(ctx).edit().clear().commit() }
        fun enabled(ctx: Context, kind: String) = prefs(ctx).getBoolean(kind, false) &&
            ctx.checkSelfPermission(permission(kind)) == PackageManager.PERMISSION_GRANTED
        fun set(ctx: Context, kind: String, on: Boolean) {
            require(kind in kinds)
            prefs(ctx).edit().putBoolean(kind, on).apply()
            GadgetService.refreshSharing()
        }
        fun approximate(loc: Location?): String? {
            if (loc == null || SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos !in 0L..300_000_000_000L) return null
            return String.format(Locale.ROOT,"おおよその緯度 %.2f、経度 %.2f（精度 約%.0f m）",loc.latitude,loc.longitude,maxOf(loc.accuracy,1000f))
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val signal = CancellationSignal()
    private var finished = false
    private var deliver: ((String?,ByteArray?)->Unit)? = null
    private val timeout = Runnable { finish(null) }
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
        cb?.invoke(text, bytes)
    }
    @SuppressLint("MissingPermission")
    fun start(kind: String, callback: (String?,ByteArray?)->Unit) {
        check(!finished && deliver == null)
        deliver = callback
        main.postDelayed(timeout, 20000)
        try {
            check(enabled(ctx, kind))
            if (kind == "camera") photo() else {
                val lm = ctx.getSystemService(LocationManager::class.java)
                val network = LocationManager.NETWORK_PROVIDER
                check(lm.isProviderEnabled(network))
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
        cm.openCamera(id,object: CameraDevice.StateCallback() {
            override fun onDisconnected(c: CameraDevice) { c.close(); finish(null) }
            override fun onError(c: CameraDevice, error: Int) { c.close(); finish(null) }
            override fun onOpened(c: CameraDevice) {
                if (finished) { c.close(); return }
                device = c
                try {
                    c.createCaptureSession(listOf(r.surface),object: CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) { s.close(); finish(null) }
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (finished) { s.close(); return }
                            session = s
                            try {
                                val shot = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(r.surface)
                                    set(CaptureRequest.JPEG_ORIENTATION,angle)
                                    set(CaptureRequest.JPEG_QUALITY,85.toByte())
                                }.build()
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
