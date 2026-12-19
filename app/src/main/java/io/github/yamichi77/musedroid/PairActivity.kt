// Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
package io.github.yamichi77.musedroid

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowManager.LayoutParams
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.chaquo.python.Python
import java.io.File

/** Pairing screen: opens a 10-minute BLE setup window for the Muse app. */
class PairActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var tokenValue: TextView
    private lateinit var tokenDot: View
    private lateinit var input: EditText
    private lateinit var controls: Button
    private val editing = mutableListOf<View>()
    private lateinit var setup: Setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(LayoutParams.FLAG_SECURE)
        setup = lastNonConfigurationInstance as? Setup ?: Setup(applicationContext)
        val (scroll, content) = Ui.screenFrame(this)

        content.addView(
            Ui.twoToneTitle(
                this,
                getString(R.string.pair_title_a),
                getString(R.string.pair_title_b),
                28f,
            ).apply {
                setPadding(0, 0, 0, Ui.run { this@PairActivity.dp(16) })
            },
        )

        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_intro) })
        controls = Ui.primaryButton(this, getString(R.string.pair_start_controls)).apply {
            setOnClickListener {
                if (setup.busy) return@setOnClickListener
                val missing = Startup.missingPermissions(this@PairActivity, Startup.NOTIFICATION_PERMISSIONS)
                if (missing.isEmpty()) openControls() else ask(missing, NOTIFICATIONS)
            }
        }
        if (setup.registered) {
            content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_already) })
            content.addView(controls)
        }
        content.addView(Ui.sectionTitle(this, getString(R.string.pair_step_token)))
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_token_help) })
        // Token value never leaves the password field through the display.
        val tokenCard = Ui.card(this)
        val (tokenRow, valueView) = Ui.statusRow(
            this, getString(R.string.pair_token_label),
            getString(R.string.pair_token_missing),
            Ui.run { brand(R.color.warn) },
        )
        tokenDot = tokenRow.getChildAt(0)
        tokenValue = valueView
        tokenCard.addView(tokenRow)
        content.addView(tokenCard)
        tokenCard.addView(Ui.secondaryButton(this, "発行ページを開く").apply {
            editing.add(this)
            setOnClickListener {
                if (!setup.busy) runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://gadgets.muse.ai/settings/sdk-tokens")))
                }.onFailure { setup.message = "ブラウザで gadgets.muse.ai を開いてください"; render() }
            }
        })
        input = Ui.field(this, getString(R.string.pair_token_input)).apply {
            editing.add(this)
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        tokenCard.addView(input)
        tokenCard.addView(Ui.secondaryButton(this, getString(R.string.pair_save_token)).apply {
            editing.add(this)
            setOnClickListener { if (!setup.busy) setup.save(input.text.toString()) }
        })
        content.addView(Ui.sectionTitle(this, getString(R.string.pair_step_phone)))
        content.addView(Ui.bodyText(this, 15f).apply { text = getString(R.string.pair_phone_help) })
        val statusCard = Ui.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = Ui.run { this@PairActivity.dp(12) } }
        }
        status = Ui.bodyText(this).apply {
            text = getString(R.string.pair_ready)
        }
        statusCard.addView(status)
        content.addView(statusCard)

        startButton = Ui.primaryButton(this, getString(R.string.pair_open_setup)).apply {
            setOnClickListener {
                if (setup.busy || !setup.staged) return@setOnClickListener
                val missing = Startup.missingBlePermissions(this@PairActivity)
                if (missing.isEmpty()) setup.start() else ask(missing, BLUETOOTH)
            }
        }
        val cancel = Ui.secondaryButton(this, getString(R.string.pair_cancel)).apply {
            setOnClickListener { setup.close(); finish() }
        }
        content.addView(Ui.actions(this, startButton, cancel))
        if (!setup.registered) content.addView(controls)

        setContentView(scroll)
        setup.screen = this
        render()
    }

    private fun render() {
        if (setup.pairing) window.addFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
        editing.forEach { it.isEnabled = !setup.busy }
        controls.isEnabled = !setup.busy
        controls.visibility = if (setup.registered || setup.completed) View.VISIBLE else View.GONE
        startButton.visibility = if (setup.pairing) View.GONE else View.VISIBLE
        val staged = setup.staged
        startButton.isEnabled = staged && !setup.busy
        status.text = setup.message
        tokenValue.text = getString(
            if (staged) R.string.pair_token_staged else R.string.pair_token_missing,
        )
        tokenDot.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(
                Ui.run {
                    brand(if (staged) R.color.ok else R.color.warn)
                },
            )
        }
    }

    private fun openControls() {
        if (!GadgetService.start(this)) return
        startActivity(Intent(this, ControlActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    private fun ask(missing: List<String>, request: Int) {
        setup.permission = request
        render()
        requestPermissions(missing.toTypedArray(), request)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (setup.closed || requestCode != setup.permission || requestCode == 0) return
        setup.permission = 0
        if (requestCode == NOTIFICATIONS) {
            render()
            openControls()
            return
        }
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED } &&
            Startup.missingBlePermissions(this).isEmpty() && setup.staged) {
            setup.start()
        } else {
            setup.message = getString(R.string.pair_retry_permissions)
            render()
        }
    }

    // Keep the original worker and its original deadline across recreation. A process
    // restart requires explicit user action again. No credentials enter saved state.
    override fun onRetainNonConfigurationInstance(): Any = setup

    override fun onDestroy() {
        if (setup.screen === this) setup.screen = null
        if (!isChangingConfigurations) setup.close()
        super.onDestroy()
    }

    private companion object {
        const val BLUETOOTH = 1
        const val NOTIFICATIONS = 2
    }

    private class Setup(private val app: Context) {
        private val main = Handler(Looper.getMainLooper())
        private val files = app.filesDir
        val registered = File(files, "musegadget/pairing.json").isFile
        val staged get() = File(files, "musegadget/sdk_token").isFile
        var screen: PairActivity? = null
        var message = app.getString(R.string.pair_ready)
        var permission = 0
        var completed = false
        var pairing = false
        private var saving = false
        @Volatile var closed = false
            private set
        val busy get() = closed || saving || pairing || permission != 0
        private var transport: BleTransport? = null

        fun save(token: String) {
            saving = true
            screen?.render()
            val queued = GadgetService.queueRegistration {
                if (closed) return@queueRegistration
                val saved = try {
                    Startup.ensurePython(app)
                    if (closed) return@queueRegistration
                    Python.getInstance().getModule("androidtv.pairing")
                        .callAttr("save_sdk_token", files.absolutePath, token)
                    true
                } catch (_: Exception) { false }
                main.post {
                    if (closed) return@post
                    saving = false
                    if (saved) screen?.input?.text?.clear()
                    message = app.getString(if (saved) R.string.pair_token_saved_local else R.string.pair_invalid_token)
                    screen?.render()
                }
            }
            if (!queued) unavailable()
        }

        private fun unavailable() {
            saving = false
            pairing = false
            transport = null
            message = "処理中のため登録できません。ホームで停止状態を確認してから、もう一度お試しください。"
            screen?.render()
        }

        fun start() {
            if (busy) return
            pairing = true
            message = app.getString(R.string.pair_starting)
            screen?.render()
            val ble = BleTransport()
            transport = ble
            if (!GadgetService.queueRegistration(ble) { runPairing(ble) }) unavailable()
        }

        fun close() {
            closed = true
            transport?.cancel()
        }

        private fun peripheralBlocker(): String? {
            val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return app.getString(R.string.pair_no_adapter)
            if (!adapter.isEnabled) return app.getString(R.string.pair_bt_off)
            // A single advertising set suffices. Hardware need not support multiple sets.
            if (adapter.bluetoothLeAdvertiser == null) return app.getString(R.string.pair_no_peripheral)
            return null
        }

        private fun runPairing(ble: BleTransport) {
            var paired = false
            var observing = false
            var result = app.getString(R.string.pair_window_closed)
            try {
                if (closed) return
                Startup.ensurePython(app)
                if (closed) return
                val module = Python.getInstance().getModule("androidtv.pairing")
                val sdkToken = module.callAttr("get_sdk_token", files.absolutePath)?.toJava(String::class.java)
                if (sdkToken == null) {
                    result = app.getString(R.string.pair_invalid_token)
                    return
                }
                val name = module.callAttr("get_ble_name", files.absolutePath).toString()
                if (closed) return
                app.registerReceiver(ble.radioState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                observing = true
                peripheralBlocker()?.let {
                    result = app.getString(R.string.pair_cant_pair, it)
                    return
                }
                ble.open(app, name)
                if (closed || !ble.is_open()) return
                val recordName = ble.adapterName(app)
                main.post {
                    if (closed || !ble.is_open()) return@post
                    message = app.getString(R.string.pair_setup_open, name, recordName)
                    screen?.render()
                }
                DeviceBridge.clearNotices(app, removeReceipt = true)
                MuseAvatar.clear(app)
                AutoShare.reset(app)
                if (closed || !ble.is_open()) return
                paired = module.callAttr("run_pairing", ble, files.absolutePath, sdkToken, 600)
                    .toJava(Boolean::class.java)
                if (paired) result = app.getString(R.string.pair_paired)
            } catch (_: SecurityException) {
                result = app.getString(R.string.pair_perm_revoked, "Android の設定 → アプリ → ${app.getString(R.string.app_name)} → 権限")
            } catch (e: Exception) {
                result = app.getString(R.string.pair_failed, e.javaClass.simpleName, "Bluetooth と通信を確認してください")
            } finally {
                if (observing) runCatching { app.unregisterReceiver(ble.radioState) }
                ble.shutdown()
                main.post {
                    if (closed) return@post
                    transport = null
                    pairing = false
                    if (paired) completed = true
                    message = if (ble.radioLost && !paired) app.getString(R.string.pair_bt_off) else result
                    screen?.render()
                }
            }
        }
    }
}
