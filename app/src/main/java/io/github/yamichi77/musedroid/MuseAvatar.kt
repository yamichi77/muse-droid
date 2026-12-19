package io.github.yamichi77.musedroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** A private, owner-bound still. Only a deliberately exported icon leaves app storage. */
object MuseAvatar {
    private const val ICON_LIFETIME = 120_000L
    private const val MAX_CACHE_BYTES = 9L * 1024 * 1024 // 1024² RGBA16 plus PNG overhead.
    private class Portrait(val image: Bitmap, val revision: String, val owner: String) {
        val icon by lazy { iconBitmap(image) }
    }
    @Volatile private var portrait: Portrait? = null
    val image get() = portrait?.image
    val revision get() = portrait?.revision.orEmpty()
    val icon get() = portrait?.icon
    @Volatile var status = ""
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var expiry: Expiry? = null
    private fun pairing(ctx: Context) = runCatching {
        val id = JSONObject(File(ctx.filesDir, "musegadget/pairing.json").readText()).getString("pairing_id")
        require(id.isNotBlank())
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
    }.getOrNull()
    private fun cache(ctx: Context) = AtomicFile(File(ctx.noBackupFilesDir, "muse-avatar.png"))
    private fun meta(ctx: Context) = ctx.getSharedPreferences("avatar", Context.MODE_PRIVATE)
    private fun exported(ctx: Context) = ctx.getExternalFilesDir(null)?.let { File(it,"MuseDroid-icon.png") }
    private val File.partial get() = File(parentFile, "$name.tmp")

    // Avoid disk I/O, PNG decoding and waiting for an in-flight save on the main thread.
    fun loadAsync(ctx: Context) {
        val app = ctx.applicationContext
        Thread({
            try { load(app) }
            catch (_: Exception) { android.util.Log.w("MuseDroid", "Could not read cached avatar") }
        }, "muse-portrait").start()
    }

    @Synchronized fun load(ctx: Context) {
        val restored = runCatching {
            val p = meta(ctx)
            val owner = checkNotNull(pairing(ctx))
            check(p.getString("owner", "") == owner)
            val file = cache(ctx)
            // Recover AtomicFile's backup first. A cached 1024px PNG can be larger
            // than the compressed network image, even with entirely valid data.
            file.openRead().use { check(it.channel.size() in 1L..MAX_CACHE_BYTES) }
            val face = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file.baseFile)) { decoder, info, _ ->
                check(info.mimeType == "image/png" && info.size.width in 1..1024 && info.size.height in 1..1024)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            check(pairing(ctx) == owner)
            Portrait(face, p.getString("revision", "").orEmpty(), owner)
        }.getOrNull()
        if (restored == null) return clear(ctx)
        portrait = restored
        exported(ctx)?.let { file ->
            file.partial.delete()
            if (file.exists()) scheduleExpiry(file)
        }
        refresh()
    }
    @Synchronized fun clear(ctx: Context) {
        val visible = portrait != null
        portrait = null
        status = ""
        cache(ctx).delete()
        meta(ctx).edit().clear().apply()
        expiry?.let(main::removeCallbacks)
        expiry = null
        exported(ctx)?.let { it.delete(); it.partial.delete() }
        if (visible) refresh()
    }
    fun decode(bytes: ByteArray): Bitmap? {
        if (bytes.size !in 1..2097152) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
        if (opts.outWidth !in 1..4096 || opts.outHeight !in 1..4096) return null
        opts.inJustDecodeBounds = false
        while (maxOf(opts.outWidth,opts.outHeight) > 1024 * opts.inSampleSize.coerceAtLeast(1))
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1)*2
        return BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
    }
    @Synchronized fun store(ctx: Context, source: DeviceBridge, bytes: ByteArray, rev: String): Boolean {
        if (DeviceBridge.current !== source) return false
        val owner = pairing(ctx)
        if (owner == null || portrait?.let { it.owner != owner } == true) {
            clear(ctx)
            return false
        }
        val face = decode(bytes) ?: return false
        val file = cache(ctx)
        val out = try { file.startWrite() } catch (_: java.io.IOException) { return false }
        try {
            check(face.compress(Bitmap.CompressFormat.PNG,100,out))
            // Cancelling an asyncio task cannot stop the worker already decoding this
            // image. Never publish it after a service restart or a change of owner.
            val changedOwner = pairing(ctx) != owner
            if (DeviceBridge.current !== source || changedOwner) {
                file.failWrite(out)
                if (changedOwner) clear(ctx)
                return false
            }
            file.finishWrite(out)
        } catch (_: Exception) { file.failWrite(out); return false }
        meta(ctx).edit().putString("owner",owner).putString("revision",rev).apply()
        portrait = Portrait(face, rev, owner)
        refresh()
        return true
    }
    private fun refresh() {
        main.post {
            DeviceBridge.dashboard.get()?.refresh()
            GadgetService.refreshSharing()
        }
    }
    fun iconBitmap(face: Bitmap): Bitmap {
        val icon = Bitmap.createBitmap(256,256,Bitmap.Config.ARGB_8888)
        val scale = 256f / maxOf(face.width,face.height)
        val dx = (256f-face.width*scale)/2
        val dy = (256f-face.height*scale)/2
        android.graphics.Canvas(icon).drawBitmap(face, null, android.graphics.RectF(dx,dy,256f-dx,256f-dy),
            android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        return icon
    }
    @Synchronized fun exportIcon(ctx: Context, expected: Bitmap? = image) {
        val current = checkNotNull(portrait)
        fun checkOwner() {
            if (pairing(ctx) != current.owner) {
                clear(ctx)
                error("Registration changed")
            }
        }
        checkOwner()
        check(current.image === expected)
        val file = checkNotNull(exported(ctx))
        // Only publish a complete PNG at the path used by personal-icon.ps1.
        val tmp = file.partial
        try {
            tmp.outputStream().use {
                check(current.icon.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.fd.sync()
            }
            checkOwner()
            Os.rename(tmp.path, file.path)
        } finally {
            tmp.delete()
        }
        scheduleExpiry(file, 0L)
    }

    private fun scheduleExpiry(file: File, age: Long = System.currentTimeMillis() - file.lastModified()) {
        expiry?.let(main::removeCallbacks)
        if (age !in 0 until ICON_LIFETIME) {
            expiry = null
            file.delete()
            return
        }
        val remaining = ICON_LIFETIME - age
        val task = Expiry(file, SystemClock.elapsedRealtime() + remaining)
        expiry = task
        main.postDelayed(task, remaining)
    }

    // Handler delays pause in deep sleep. Recheck elapsed time on wake without
    // waiting on file I/O or a concurrent export from the main thread.
    internal fun expireExportIfNeeded(now: Long = SystemClock.elapsedRealtime()): Thread? {
        val task = expiry ?: return null
        if (now < task.deadline) return null
        main.removeCallbacks(task)
        return task.deleteAsync()
    }

    private class Expiry(private val file: File, val deadline: Long) : Runnable {
        override fun run() { deleteAsync() }
        fun deleteAsync() = Thread({
            synchronized(MuseAvatar) {
                if (expiry === this) { file.delete(); expiry = null }
            }
        }, "muse-icon-expiry").apply { start() }
    }
}
