package io.github.yamichi77.musedroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** A private, owner-bound still. Only a deliberately exported icon leaves app storage. */
object MuseAvatar {
    @Volatile var image: Bitmap? = null
        private set
    @Volatile var revision = ""
        private set
    @Volatile var status = ""
    private val main = Handler(Looper.getMainLooper())
    private fun pairing(ctx: Context) = runCatching {
        val id = JSONObject(File(ctx.filesDir, "musegadget/pairing.json").readText()).getString("pairing_id")
        require(id.isNotBlank())
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
    }.getOrNull()
    private fun cache(ctx: Context) = AtomicFile(File(ctx.noBackupFilesDir, "muse-avatar.png"))
    private fun meta(ctx: Context) = ctx.getSharedPreferences("avatar", Context.MODE_PRIVATE)
    private fun exported(ctx: Context) = ctx.getExternalFilesDir(null)?.let { File(it,"MuseDroid-icon.png") }

    @Synchronized fun load(ctx: Context) {
        val p = meta(ctx)
        val owner = pairing(ctx)
        if (owner == null || p.getString("owner","") != owner) { clear(ctx); return }
        image = runCatching { cache(ctx).openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        revision = if (image == null) "" else p.getString("revision","").orEmpty()
    }
    @Synchronized fun clear(ctx: Context) {
        image = null
        revision = ""
        status = ""
        cache(ctx).delete()
        meta(ctx).edit().clear().apply()
        exported(ctx)?.delete()
    }
    fun decode(bytes: ByteArray): Bitmap? {
        if (bytes.size !in 1..2097152) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
        if (opts.outWidth !in 1..4096 || opts.outHeight !in 1..4096) return null
        opts.inJustDecodeBounds = false
        while (maxOf(opts.outWidth,opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 1024)
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1)*2
        return BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
    }
    @Synchronized fun store(ctx: Context, source: DeviceBridge, bytes: ByteArray, rev: String): Boolean {
        val face = decode(bytes) ?: return false
        val owner = pairing(ctx) ?: return false
        if (DeviceBridge.current !== source) return false
        val file = cache(ctx)
        val out = file.startWrite()
        try {
            check(face.compress(Bitmap.CompressFormat.PNG,100,out))
            file.finishWrite(out)
        } catch (_: Exception) { file.failWrite(out); return false }
        meta(ctx).edit().putString("owner",owner).putString("revision",rev).apply()
        image = face
        revision = rev
        main.post {
            DeviceBridge.dashboard.get()?.refresh()
            GadgetService.refreshSharing()
        }
        return true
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
    fun exportIcon(ctx: Context) {
        val file = checkNotNull(exported(ctx))
        val face = checkNotNull(image)
        file.outputStream().use { check(iconBitmap(face).compress(Bitmap.CompressFormat.PNG,100,it)) }
        val stamp = file.lastModified()
        main.postDelayed({ if (file.lastModified() == stamp) file.delete() },120000)
    }
}
