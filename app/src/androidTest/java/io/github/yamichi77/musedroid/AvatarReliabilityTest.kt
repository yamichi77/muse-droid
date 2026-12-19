package io.github.yamichi77.musedroid

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class AvatarReliabilityTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext

    // Keep even the fake pairing and exported icons inside a disposable test directory.
    private class Sandbox(ctx: Context) : ContextWrapper(ctx) {
        val root = Files.createTempDirectory(ctx.cacheDir.toPath(), "avatar-test").toFile()
        private fun owner(id: String) = File(root, id).also {
            File(it, "musegadget").mkdirs()
            File(it, "musegadget/pairing.json").writeText("""{"pairing_id":"$id"}""")
        }
        private val first = owner("fixture-a")
        private val next = owner("fixture-b")
        override fun getFilesDir() = first
        override fun getNoBackupFilesDir() = root
        override fun getExternalFilesDir(type: String?) = root
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(root.name, mode)
        val cache = File(root, "muse-avatar.png")
        val icon = File(root, "MuseDroid-icon.png")
        val partial = File(root, "MuseDroid-icon.png.tmp")
        fun switching() = object : ContextWrapper(this) {
            private var reads = 0
            override fun getFilesDir() = if (reads++ == 0) first else next
        }
    }

    private fun fixture(test: Sandbox.(DeviceBridge) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualLifecycle") == "true")
        check(isTestEmulator() && DeviceBridge.current == null)
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(!File(ctx.filesDir, "musegadget/sdk_token").exists())
        val sandbox = Sandbox(ctx)
        val bridge = DeviceBridge(ctx.applicationContext as Application)
        try {
            sandbox.test(bridge)
        } finally {
            MuseAvatar.clear(sandbox)
            driver.runOnMainSync { bridge.close() }
            ctx.deleteSharedPreferences(sandbox.root.name)
            sandbox.root.deleteRecursively()
        }
    }

    private fun png(color: Int, width: Int = 32): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        return out.toByteArray()
    }

    @Test fun refusesStaleExportsAndOwnerChanges() = fixture { bridge ->
        check(MuseAvatar.store(this, bridge, png(Color.BLUE), "first"))
        val previous = checkNotNull(MuseAvatar.image)
        check(MuseAvatar.store(this, bridge, png(Color.GREEN), "second"))
        check(runCatching { MuseAvatar.exportIcon(this, previous) }.isFailure && !icon.exists())
        MuseAvatar.exportIcon(this)
        check(BitmapFactory.decodeFile(icon.path).getPixel(128, 128) == Color.GREEN)
        check(runCatching { MuseAvatar.exportIcon(switching()) }.isFailure)
        check(!icon.exists() && !partial.exists() && !cache.exists() && MuseAvatar.image == null)
        check(MuseAvatar.store(this, bridge, png(Color.BLUE), "first"))
        check(!MuseAvatar.store(switching(), bridge, png(Color.GREEN), "second"))
        check(!cache.exists() && MuseAvatar.revision.isEmpty())
    }

    @Test fun cleansUpAfterFailedPublishAndRestart() = fixture { bridge ->
        check(MuseAvatar.store(this, bridge, png(Color.BLUE), "first"))
        check(icon.mkdir()) // Final rename must fail, after compression.
        check(runCatching { MuseAvatar.exportIcon(this) }.isFailure)
        check(!partial.exists() && icon.delete())
        MuseAvatar.exportIcon(this)
        partial.writeText("interrupted")
        MuseAvatar.load(this)
        check(!partial.exists() && icon.isFile)
        check(icon.setLastModified(System.currentTimeMillis() - 121_000))
        MuseAvatar.load(this)
        check(!icon.exists() && MuseAvatar.revision == "first")
        MuseAvatar.exportIcon(this)
        check(icon.setLastModified(System.currentTimeMillis() - 119_500))
        MuseAvatar.load(this)
        val end = SystemClock.elapsedRealtime() + 4_000
        while (icon.exists() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(20)
        check(!icon.exists())
    }

    @Test fun wakeExpiresOnlyTheOriginalExport() = fixture { bridge ->
        check(MuseAvatar.store(this, bridge, png(Color.BLUE), "first"))
        MuseAvatar.exportIcon(this)
        check(MuseAvatar.expireExportIfNeeded() == null && icon.isFile)
        // Hold the export lock until a newer PNG replaces the expired one.
        val stale = synchronized(MuseAvatar) {
            val worker = checkNotNull(MuseAvatar.expireExportIfNeeded(SystemClock.elapsedRealtime() + 121_000))
            MuseAvatar.exportIcon(this)
            worker
        }
        stale.join(4_000)
        check(!stale.isAlive && icon.isFile)
        val due = checkNotNull(MuseAvatar.expireExportIfNeeded(SystemClock.elapsedRealtime() + 121_000))
        due.join(4_000)
        check(!due.isAlive && !icon.exists() && cache.isFile && MuseAvatar.revision == "first")
    }

    @Test fun rejectsDamagedCacheAndPreservesGoodStillOnSyncFailure() = fixture { bridge ->
        val good = png(Color.BLUE, 2049)
        repeat(3) { case ->
            check(MuseAvatar.store(this, bridge, good, "first"))
            MuseAvatar.load(this)
            val restored = checkNotNull(MuseAvatar.image)
            check(restored.width in 1..1024)
            check(!MuseAvatar.store(this, bridge, byteArrayOf(1, 2), "bad"))
            check(MuseAvatar.image === restored && MuseAvatar.revision == "first")
            when (case) {
                0 -> cache.writeBytes(good.copyOf(24))
                1 -> cache.writeBytes(good)
                2 -> RandomAccessFile(cache, "rw").use { it.setLength(10L * 1024 * 1024) }
            }
            MuseAvatar.load(this)
            check(MuseAvatar.image == null && MuseAvatar.revision.isEmpty() && !cache.exists())
        }
    }
}
