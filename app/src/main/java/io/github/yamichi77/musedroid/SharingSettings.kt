package io.github.yamichi77.musedroid

import android.content.SharedPreferences
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Revocations must take effect immediately, even when storage is slow or full. */
internal object SharingSettings {
    private val writer = ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) {
        Thread(it, "muse-settings")
    }
    @Volatile private var failed = emptySet<SharedPreferences>()
    val saveFailed get() = failed.isNotEmpty()

    fun save(prefs: SharedPreferences, change: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(change).apply()
        verify(prefs)
    }

    fun retry() = failed.forEach(::verify)

    private fun verify(prefs: SharedPreferences) {
        writer.execute {
            // A synchronous commit waits for pending apply() writes. Use a fresh editor
            // with no old values so retries cannot re-enable a permission switched off later.
            val saved = runCatching { prefs.edit().commit() }.getOrDefault(false)
            failed = if (saved) failed - prefs else failed + prefs
        }
    }
}
