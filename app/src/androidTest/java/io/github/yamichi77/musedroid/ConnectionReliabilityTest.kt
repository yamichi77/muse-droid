package io.github.yamichi77.musedroid

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.WindowManager.LayoutParams
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.chaquo.python.Python
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ConnectionReliabilityTest {
    private val driver = InstrumentationRegistry.getInstrumentation()
    private val ctx = driver.targetContext

    private fun waitFor(test: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 15_000
        while (!test()) {
            check(SystemClock.elapsedRealtime() < until) { "Timed out waiting for setup" }
            SystemClock.sleep(50)
        }
    }

    private fun PairActivity.button(label: Int): Button {
        val matches = ArrayList<View>()
        window.decorView.findViewsWithText(matches, getString(label), View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<Button>().single()
    }

    private fun runCheck(name: String) {
        Startup.ensurePython(ctx)
        val builtins = Python.getInstance().getModule("builtins")
        val scope = builtins.callAttr("dict")
        val code = driver.context.assets.open("connection_checks.py").bufferedReader().use { it.readText() }
        builtins.callAttr("exec", code, scope)
        checkNotNull(scope.callAttr("get", name)).call()
    }

    @Test fun avatarDeliveryAndCancellation() = runCheck("check_avatar_delivery")

    @Test fun stopCancelsConnectionSetup() = runCheck("check_connection_shutdown")

    @Test fun closingSetupDrainsOnlyAnAdmittedSave() = runCheck("check_pairing_write_lifetime")

    @Test fun setupSurvivesRecreationAndCancels() {
        // Only a disposable AVD. The marker is empty, and Python never starts a real pairing.
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualBle") == "true")
        check(isTestEmulator() && Startup.missingBlePermissions(ctx).isEmpty())
        check(!File(ctx.filesDir, "musegadget/pairing.json").exists())
        check(DeviceBridge.current == null && MuseAvatar.image == null)
        check(AutoShare.kinds.none { AutoShare.enabled(ctx, it) })
        Startup.ensurePython(ctx)
        val py = Python.getInstance()
        val module = py.getModule("androidtv.pairing")
        val builtins = py.getModule("builtins")
        val scope = builtins.callAttr("dict")
        builtins.callAttr("exec", """
            import time
            opened = 0
            stopped = 0
            def get_sdk_token(files):
                return "fixture-only"
            def get_ble_name(files):
                return "MuseGadgetTEST01"
            def run_pairing(transport, files, token, timeout):
                global opened, stopped, latest
                assert token == "fixture-only" and timeout == 600
                latest = transport
                opened += 1
                end = time.monotonic() + 30
                while transport.is_open() and time.monotonic() < end:
                    time.sleep(.02)
                if not transport.is_open():
                    stopped += 1
                return False
        """.trimIndent(), scope)
        val save = listOf("get_sdk_token", "get_ble_name", "run_pairing").associateWith { module[it] }
        val marker = File(ctx.filesDir, "musegadget/sdk_token")
        marker.parentFile!!.mkdirs()
        check(marker.createNewFile())
        var screen: PairActivity? = null
        try {
            save.keys.forEach { module.put(it, scope.callAttr("get", it)) }
            val original = driver.startActivitySync(
                Intent(ctx, PairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PairActivity
            screen = original
            driver.runOnMainSync {
                val start = original.button(R.string.pair_open_setup)
                check(start.isEnabled && start.performClick())
                check(!original.button(R.string.pair_save_token).isEnabled)
            }
            waitFor { scope.callAttr("get", "opened")!!.toInt() == 1 }
            driver.runOnMainSync { original.recreate() }
            waitFor {
                driver.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    screen = resumed.filterIsInstance<PairActivity>().singleOrNull { it !== original } ?: screen
                }
                screen !== original
            }
            val fresh = checkNotNull(screen)
            val first = scope.callAttr("get", "latest")!!.toJava(BleTransport::class.java)
            driver.runOnMainSync {
                val flags = fresh.window.attributes.flags
                check(flags and LayoutParams.FLAG_SECURE != 0 && flags and LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
                check(!fresh.button(R.string.pair_save_token).isEnabled)
                // Deliver the system event locally. Never turn off the emulator or host radio.
                check(first.is_open())
                first.radioState.onReceive(ctx, Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF))
                check(!first.is_open())
            }
            waitFor {
                var idle = false
                driver.runOnMainSync { idle = fresh.window.attributes.flags and LayoutParams.FLAG_KEEP_SCREEN_ON == 0 }
                idle
            }
            check(scope.callAttr("get", "stopped")!!.toInt() == 1)
            driver.runOnMainSync {
                val messages = ArrayList<View>()
                fresh.window.decorView.findViewsWithText(messages, ctx.getString(R.string.pair_bt_off), View.FIND_VIEWS_WITH_TEXT)
                check(messages.isNotEmpty())
                check(fresh.button(R.string.pair_open_setup).performClick())
            }
            waitFor { scope.callAttr("get", "opened")!!.toInt() == 2 }
            driver.runOnMainSync { check(fresh.button(R.string.pair_cancel).performClick()) }
            waitFor { scope.callAttr("get", "stopped")!!.toInt() == 2 }
        } finally {
            driver.runOnMainSync {
                screen?.let { if (!it.isDestroyed && !it.isFinishing) it.button(R.string.pair_cancel).performClick() }
            }
            save.forEach { (name, original) -> module.put(name, original) }
            check(marker.length() == 0L && marker.delete())
        }
    }
}
