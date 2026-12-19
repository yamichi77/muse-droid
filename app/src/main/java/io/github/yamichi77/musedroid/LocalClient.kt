// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.app.Activity
import com.chaquo.python.Python
import org.json.JSONObject
import java.util.concurrent.Executors

/** UI never blocks on Python or on native commands which need the main looper. */
object LocalClient {
    private val workers = Executors.newFixedThreadPool(2)

    fun <T> load(activity: ControlActivity, task: () -> T, done: (Result<T>) -> Unit) {
        workers.execute {
            val result = runCatching(task)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && DeviceBridge.dashboard.get() === activity)
                    done(result)
            }
        }
    }

    fun execute(activity: Activity, command: String, params: JSONObject = JSONObject(), done: (JSONObject) -> Unit) {
        val owner = DeviceBridge.current
        workers.execute {
            val result = try {
                Startup.ensurePython(activity.applicationContext)
                check(owner != null && DeviceBridge.current === owner)
                JSONObject(Python.getInstance().getModule("androidtv.service")
                    .callAttr("invoke", command, params.toString()).toString())
            } catch (_: Exception) {
                JSONObject().put("ok", false).put("error", "Command failed; check service status")
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && DeviceBridge.current === owner &&
                    DeviceBridge.dashboard.get() === activity) done(result)
            }
        }
    }
}
