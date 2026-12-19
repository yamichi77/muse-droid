package io.github.yamichi77.musedroid

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.util.TypedValue
import android.view.*
import android.widget.*
import io.github.yamichi77.musedroid.Ui.dp
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference

class ControlActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val bridge get() = DeviceBridge.current
    private val connected get() = GadgetService.lastState == "connected"
    private val paired get() = File(filesDir, "musegadget/pairing.json").isFile
    private val root by lazy { LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(getColor(R.color.bg))
        setOnApplyWindowInsetsListener { v, w ->
            @Suppress("DEPRECATION")
            v.setPadding(w.systemWindowInsetLeft, w.systemWindowInsetTop, w.systemWindowInsetRight, w.systemWindowInsetBottom)
            w
        }
    } }
    private val scroll by lazy { ScrollView(this) }
    private val content by lazy { LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val inset = maxOf(dp(20), (resources.displayMetrics.widthPixels - dp(560))/2)
        setPadding(inset,dp(18),inset,dp(28))
    } }
    private val nav by lazy { LinearLayout(this).apply { setPadding(dp(12),dp(6),dp(12),dp(6)); setBackgroundColor(getColor(R.color.surface)) } }
    private var page = 0
    val homeVisible get() = page == 0 && hasWindowFocus()
    private var signature: List<Any?>? = null
    private var selectedTab = -1
    private var cardView: TextView? = null
    private var pcCountdown: TextView? = null
    private val tick = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 700) }
    }

    override fun onCreate(bundle: Bundle?) {
        super.onCreate(bundle)
        page = bundle?.getInt("page") ?: 0
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(nav)
        setContentView(root)
    }

    override fun onSaveInstanceState(out: Bundle) { out.putInt("page",page); super.onSaveInstanceState(out) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); goto(0) }
    override fun onResume() {
        super.onResume()
        MuseAvatar.expireExportIfNeeded()
        DeviceBridge.dashboard = WeakReference(this)
        signature = null
        tick.run()
    }
    override fun onPause() {
        handler.removeCallbacks(tick)
        if (DeviceBridge.dashboard.get() === this) DeviceBridge.dashboard.clear()
        super.onPause()
    }

    private fun toast(text: String) = Toast.makeText(this,text,Toast.LENGTH_LONG).show()
    private fun label(s: String, size: Float=14f, color: Int=R.color.ink_dim, bold: Boolean=false) =
        Ui.bodyText(this,size).apply {
            text=s; setTextColor(getColor(color))
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    private fun title(s: String) { content.addView(label(s,25f,R.color.ink,true)) }
    private fun block(title: String, note: String="", build: LinearLayout.()->Unit = {}) {
        content.addView(Ui.card(this).apply {
            addView(label(title,17f,R.color.ink,true))
            if (note.isNotEmpty()) addView(label(note).apply { setPadding(0,dp(5),0,dp(2)) })
            build()
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(14) })
    }
    private fun btn(s: String, primary: Boolean=false, go: ()->Unit): Button =
        (if (primary) Ui.primaryButton(this,s) else Ui.secondaryButton(this,s)).apply {
            setOnClickListener {
                try { go() } catch (_: Exception) { toast("この端末では実行できません。権限と設定を確認してください。") }
                refresh()
            }
        }
    private fun confirm(title: String, detail: String, action: String, go: ()->Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(detail).setNegativeButton("戻る",null)
            .setPositiveButton(action) { _,_ ->
                try { go() } catch (_: Exception) { toast("実行できません。端末の状態を確認してください。") }
                refresh()
            }.show()
    }
    private fun goto(index: Int) { page=index; scroll.scrollTo(0,0); refresh() }

    fun refresh() {
        if (isFinishing || isDestroyed) return
        if (GadgetService.clearingRegistration) {
            if (signature != listOf("clearing", page)) {
                signature = listOf("clearing", page)
                cardView = null
                pcCountdown = null
                content.removeAllViews()
                if (selectedTab != page) updateTabs()
                block("端末の登録情報を消去しています", "完了までお待ちください。")
            }
            return
        }
        val b = bridge
        val state = GadgetService.lastState
        // A status change on another tab shouldn't replace the controls under the user's finger.
        val registered = page != 1 && paired
        val pcSeconds = ((b?.adbUntil ?: 0L) - DeviceBridge.now() + 999) / 1000
        val saveFailed = SharingSettings.saveFailed
        val sig = when (page) {
            0 -> listOf(page, state, b, saveFailed, registered, MuseAvatar.image, b?.card, b?.request, b?.mode, b?.sharing, pcSeconds > 0)
            1 -> listOf(page, state, b, saveFailed, b?.mode, ScreenAccess.connected != null, b?.allowAudio,
                b?.speechState, b?.showEffects, pcSeconds > 0)
            else -> listOf(page, state, b, saveFailed, registered, MuseAvatar.image, MuseAvatar.status, b?.autoState,
                if (registered) AutoShare.kinds.map { AutoShare.enabled(this, it) } else null,
                b?.selected, b?.batteryAlert, b?.notificationAlert, AppNotices.connected)
        }
        if (signature == sig) {
            updateCountdown(pcSeconds)
            return
        }
        signature = sig
        cardView = null
        pcCountdown = null
        content.removeAllViews()
        if (selectedTab != page) updateTabs()
        val brightness = b?.brightness ?: -1f
        if (window.attributes.screenBrightness != brightness)
            window.attributes = window.attributes.apply { screenBrightness = brightness }
        if (saveFailed) {
            block("共有設定を保存できませんでした",
                "再起動すると以前の許可に戻る場合があります。空き容量を確認して再保存してください。保存できない場合は Android の設定でユーザー補助やカメラ、位置情報の許可を解除してください。") {
                addView(btn("現在の設定を再保存") { SharingSettings.retry() })
            }
        }
        when(page) {
            0 -> home(b, state, registered, pcSeconds > 0)
            1 -> controls(b, pcSeconds > 0)
            else -> sharing(b, registered)
        }
        updateCountdown(pcSeconds)
    }

    private fun updateCountdown(seconds: Long) {
        val view = pcCountdown ?: return
        val text = "許可中　残り ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        if (view.text != text) view.text = text
    }

    private fun LinearLayout.pcSession(b: DeviceBridge) {
        val remaining = label("", 15f, R.color.ok, true)
        pcCountdown = remaining
        val revoke = btn("PC の接続を解除") { b.adbUntil = 0 }
        val config = resources.configuration
        if (config.screenHeightDp < 480 && config.screenWidthDp >= 560) {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(remaining, LinearLayout.LayoutParams(0, -2, 1f))
                addView(revoke, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            })
        } else {
            addView(remaining)
            addView(revoke)
        }
    }

    private fun updateTabs() {
        selectedTab = page
        nav.removeAllViews()
        val tabs = listOf("ホーム","端末操作","共有・設定")
        tabs.forEachIndexed { index,s ->
            val weight = if (resources.configuration.fontScale > 1.25f) s.length + 1f else 1f
            nav.addView(label(s,14f,if (index==page) R.color.accent else R.color.ink_dim,true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(5), 0, dp(5), 0)
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(
                    dp(10), maxOf(dp(11), textSize.toInt()), 1, TypedValue.COMPLEX_UNIT_PX
                )
                isSelected = index==page
                if (isSelected) background = GradientDrawable().apply { cornerRadius=dp(14).toFloat(); setColor(0xff283d42.toInt()) }
                setOnClickListener { goto(index) }
                isFocusable=true
            },LinearLayout.LayoutParams(0,dp(48),weight))
        }
    }

    private fun home(b: DeviceBridge?, state: String, paired: Boolean, pcAllowed: Boolean) {
        val status = when(state) {
            "connected" -> "接続済み"
            "unpaired" -> "端末内で実行中"
            "error" -> "起動エラー"
            "reconnecting" -> "再接続中"
            "stopped" -> "停止中"
            else -> "準備中"
        }
        val tone = if (connected) R.color.ok else if (state=="error") R.color.bad else R.color.ink_dim
        val heading = label("MuseDroid",23f,R.color.ink,true)
        val connection = label(status,13f,tone,true)
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.dot(context, getColor(tone)))
            addView(connection)
        }
        val available = resources.displayMetrics.widthPixels - content.paddingLeft - content.paddingRight
        if (heading.paint.measureText("MuseDroid") + connection.paint.measureText(status) + dp(28) > available)
            content.addView(heading)
        else row.addView(heading,0,LinearLayout.LayoutParams(0,-2,1f))
        content.addView(row)
        val compact = resources.configuration.screenHeightDp < 480
        val avatar = AvatarView(this).apply { mode=state }
        if (!compact) content.addView(avatar,LinearLayout.LayoutParams(-1,dp(156)))
        if (pcAllowed && b != null) block("PC からの操作") { pcSession(b) }
        if (b?.sharing == true) {
            content.addView(btn(if (b.mode == "control") "画面操作をオフにする" else "画面共有をオフにする") { b.setMode("off") })
        }
        if (compact) content.addView(avatar,LinearLayout.LayoutParams(-1,dp(72)))
        if (b != null && b.request.isNotEmpty()) {
            val photo = b.request == "camera"
            block(if (photo) "写真を見せてほしいそうです" else "位置情報のリクエスト", "送る前に内容を確認できます。") {
                addView(Ui.actions(context,btn("確認する",true) { if (photo) capture() else location() },
                    btn("見送る") { clearRequest() }))
            }
        }
        b?.card?.let { msg ->
            block(msg.title) {
                cardView = object : TextView(context) {
                    private val visibleArea = Rect()
                    override fun onDraw(canvas: Canvas) {
                        super.onDraw(canvas)
                        if (!msg.shown && hasWindowFocus() && getGlobalVisibleRect(visibleArea)) {
                            msg.shown = true
                            getSystemService(NotificationManager::class.java).cancel(3)
                        }
                    }
                }.apply {
                    text = msg.text
                    textSize = 16f
                    setTextColor(getColor(R.color.ink))
                    setLineSpacing(dp(4).toFloat(),1f)
                }.also { addView(it) }
                addView(btn("閉じる") { b.card = null })
            }

        }
        if (!paired) {
            block("Muse につなぐ", "別のスマホの Muse アプリと、あなたの SDK トークンを用意してください。") {
                addView(btn("ペアリングを始める",true) { pair() })
            }
        } else if (connected) {
            block("Museと話す", "通話中だけマイクを使います。") {
                addView(Ui.actions(context,btn("音声通話",true) { startActivity(Intent(context,CallActivity::class.java)) },
                    btn("文字を送る") { message() }))
            }
        }
        val running = state !in setOf("stopped","error")
        val info = when {
            state=="error" -> "サービスを開始できませんでした。再起動しても続く場合は通信環境と端末の互換性を確認してください。"
            !paired -> "トークンなしで、メッセージの表示と端末情報の取得を試せます。"
            connected -> "端末から許可した機能だけを使えます。停止すると一時的な許可は解除されます。"
            running -> "ネットワークと Muse の登録状態を確認しています。"
            else -> "登録済みです。サービスを開始するとMuseからの依頼を受け取れます。"
        }
        block(if (paired) "Muse 接続" else "ローカルテスト",info) {
            if (active() && b != null) {
                addView(Ui.actions(context,btn("表示テスト") { demo() }, btn("端末の状態") { diagnostics() }))
            }
            addView(btn(if (running) "すべて停止" else if (paired) "Museに接続" else "端末内で試す", paired && !running) {
                if (running) GadgetService.stop(context) else startLink()
            })
        }
        content.addView(label("MuseDroid   /   ${Build.MODEL}",12f).apply { gravity=Gravity.CENTER; setPadding(0,dp(18),0,0) })
    }

    private fun pair() {
        if (GadgetService.clearingRegistration) return
        if (GadgetService.lastState !in setOf("stopped","error")) {
            confirm("いったん停止します", "ペアリング中は端末操作と通話を停止します。","停止して進む") {
                GadgetService.stop(this)
                startActivity(Intent(this,PairActivity::class.java))
            }
        } else startActivity(Intent(this,PairActivity::class.java))
    }
    private fun startLink() {
        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),11)
        else GadgetService.start(this)
    }
    private fun demo() {
        LocalClient.execute(this,"screen.show",obj("title" to "表示テスト","text" to "ここに Muse からのメッセージが表示されます。")) {
            if (!it.optBoolean("ok")) toast(it.optString("error"))
        }
    }
    private fun diagnostics() {
        LocalClient.execute(this,"device.status") {
            val p=it.optJSONObject("payload")
            if (p == null) return@execute toast(it.optString("error"))
            val battery = p.optJSONObject("battery")?.optInt("percent", -1)?.takeIf { it in 0..100 }
                ?.let { "$it %" } ?: "取得できません"
            val space = if (p.has("free_mib")) "${p.optLong("free_mib") / 1024} GiB" else "取得できません"
            val sensors = p.optJSONArray("available")?.let { "${it.length()} 種" } ?: "取得できません"
            AlertDialog.Builder(this).setTitle("端末の状態")
                .setMessage("バッテリー　$battery\n空き容量　$space\n利用可能なセンサー　$sensors\n\n直近の依頼\n${p.optString("last_command").ifEmpty { "まだありません" }}")
                .setPositiveButton("閉じる",null).show()
        }
    }

    fun showCard(msg: Message): Boolean {
        if (page != 0) return false
        signature = null
        refresh()
        scroll.smoothScrollTo(0,0)
        return true
    }
    override fun onWindowFocusChanged(focus:Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus) cardView?.invalidate()
    }
    private fun needService() {
        block("サービスを開始してください","ホームから接続するか、端末内で試すと設定できます。") {
            addView(btn("ホームへ") { goto(0) })
        }
    }
    private fun controls(b: DeviceBridge?, pcAllowed: Boolean) {
        title("端末操作")
        if (b==null || !active()) { needService(); return }
        block("画面の共有と操作", "ユーザー補助を有効にすると、Muse が前面のアプリを読み取り、操作できます。時間制限はありません。ロック中や消灯中は一時停止します。") {
            if (ScreenAccess.connected == null) {
                addView(btn("ユーザー補助設定", true) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            } else {
                addView(label(when (b.mode) {
                    "control" -> "読み取りと操作が有効です"
                    "read" -> "読み取りのみ有効です"
                    else -> "オフ"
                }))
                if (b.mode != "control") addView(btn("操作も許可", true) { b.setMode("control") })
                if (b.mode != "read") addView(btn("読むだけ") { b.setMode("read") })
                if (b.sharing) addView(btn("オフにする") { b.setMode("off") })
            }
        }
        block("操作エフェクト", "Muse と同期した画像と矢印で操作位置を示します。一括タップには順番も表示します。") {
            addView(Ui.actions(context, btn("プレビュー") { previewEffects() },
                btn(if (b.showEffects) "表示をオフ" else "表示をオン", !b.showEffects) {
                    b.showEffects = !b.showEffects
                }))
        }
        block("音声と音量", "日本語の読み上げとメディア音量の変更を許可します。") {
            addView(btn(if (b.allowAudio) "音声を無効にする" else "音声を許可") {
                b.allowAudio=!b.allowAudio
                if (!b.allowAudio) b.stopSpeech()
            })
            if (b.allowAudio) {
                val speech = when (b.speechState) {
                    "missing_japanese_voice" -> "端末の読み上げ設定で日本語の音声データを確認してください"
                    "unavailable", "failed" -> "読み上げができませんでした。音声エンジンと日本語の音声データを確認してください"
                    "initializing", "queued" -> "準備中…"
                    "speaking" -> "読み上げ中"
                    "completed" -> "読み上げ完了"
                    else -> ""
                }
                if (speech.isNotEmpty()) addView(label(speech))
                addView(Ui.actions(context,btn("読み上げテスト") {
                    if (!b.previewSpeech()) toast("読み上げを開始できませんでした")
                }, btn("音声を停止") { b.stopSpeech() }))
            }
        }
        block("PC からの操作", "許可済みの ADB クライアントも同じ機能を利用できます。画面消灯で解除します。") {
            if (pcAllowed) pcSession(b)
            else addView(btn("10分間だけ許可") {
                if (bridge === b && active()) b.adbUntil = DeviceBridge.now() + DeviceBridge.SESSION
            })
        }
    }
    private fun previewEffects() {
        // This sample lives inside the dialog. It never sends commands to another app.
        val dialog = Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar)
        val panel = Ui.card(this)
        panel.addView(label("操作エフェクト", 20f, R.color.ink, true))
        val stage = FrameLayout(this)
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(8))
        }
        rows.addView(label("連続タップ", 14f))
        val keys = LinearLayout(this)
        val targets = listOf("A", "B", "C").map { key ->
            label(key, 19f, R.color.ink, true).apply {
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.btn_secondary)
                keys.addView(this, LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                })
            }
        }
        rows.addView(keys, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        val field = label("文字入力", 15f, R.color.ink).apply {
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.btn_secondary)
        }
        rows.addView(field, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(16) })
        val trail = View(this).apply {
            background = GradientDrawable().apply { setColor(getColor(R.color.line)); cornerRadius = dp(20).toFloat() }
        }
        val track = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setBackgroundResource(R.drawable.btn_secondary)
            addView(label("スクロール", 15f, R.color.ink), LinearLayout.LayoutParams(0, -2, 1f))
            addView(trail, LinearLayout.LayoutParams(dp(38), dp(80)))
        }
        rows.addView(track, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        val effects = ActionEffects(this)
        stage.addView(rows, FrameLayout.LayoutParams(-1, -2))
        stage.addView(effects)
        panel.addView(stage, LinearLayout.LayoutParams(-1, -2))
        val timer = Handler(Looper.getMainLooper())
        fun play() {
            timer.removeCallbacksAndMessages(null)
            effects.clear()
            fun cue(delay: Long, target: View, effect: Effect, step: Int = 0) {
                timer.postDelayed({
                    if (!target.isShown) return@postDelayed
                    val xy = IntArray(2)
                    target.getLocationOnScreen(xy)
                    effects.show(effect, Rect(xy[0], xy[1], xy[0]+target.width, xy[1]+target.height), step)
                }, delay)
            }
            targets.forEachIndexed { i, target -> cue(120L + i*260, target, Effect.TAP, i+1) }
            cue(1280, field, Effect.TYPE)
            cue(2010, trail, Effect.UP)
        }
        panel.addView(Ui.actions(this, btn("もう一度") { play() }, btn("閉じる", true) { dialog.dismiss() }))
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setContentView(ScrollView(this).apply { addView(panel) })
        dialog.setOnDismissListener { timer.removeCallbacksAndMessages(null) }
        dialog.show()
        dialog.window?.setLayout(minOf(dp(390), resources.displayMetrics.widthPixels - dp(32)), -2)
        play()
    }

    private var loadingApps = false
    private fun chooseApp(b: DeviceBridge) {
        if (loadingApps) return
        loadingApps = true
        Thread({
            val apps = try { b.launchers(userAppsOnly = true).sortedBy { it.label }.toList() }
                catch (_: Exception) { null }
            runOnUiThread {
                loadingApps = false
                if (isFinishing || isDestroyed || !hasWindowFocus() || page != 2 || bridge !== b || !connected)
                    return@runOnUiThread
                if (apps == null) return@runOnUiThread toast("アプリ一覧を取得できませんでした")
                if (apps.isEmpty()) return@runOnUiThread toast("選択できる追加アプリがありません")
                val labels = apps.map { "${it.label}\n${it.pkg}" }.toTypedArray()
                AlertDialog.Builder(this).setTitle("通知元を選択").setItems(labels) { _, i ->
                    if (bridge === b && connected) { b.selectApp(apps[i].pkg); refresh() }
                }.show()
            }
        }, "muse-apps").start()
    }
    private fun sharing(b: DeviceBridge?, paired: Boolean) {
        title("共有・設定")
        if (paired) {
            val info = when (MuseAvatar.status) {
                "syncing" -> "同期中…"
                "current" -> "最新の画像を表示しています。"
                "identity_403", "image_403" -> "Muse が画像へのアクセスを許可していません。"
                "pending" -> "Muse の画像を準備中です。"
                "", "offline" -> if (MuseAvatar.image != null) "保存済みの画像を表示しています。" else "接続すると自動で取得します。"
                else -> "同期できませんでした。自動で再試行します。（${MuseAvatar.status}）"
            }
            block("Muse のアバター",info) {
                if (connected && b != null) addView(btn("今すぐ同期") { b.requestAvatar() })
                MuseAvatar.image?.let { displayed ->
                    addView(btn("アイコン用に書き出す") {
                        val app = applicationContext
                        LocalClient.load(this@ControlActivity, { MuseAvatar.exportIcon(app, displayed) }) { result ->
                            if (result.isSuccess) toast("個人用 APK の画像をアプリ専用フォルダに一時保存しました")
                            else toast("書き出せませんでした。現在の画像と空き容量を確認してください")
                        }
                    })
                }
            }
            block("Muse からの依頼で自動送信", "オンにすると、ロック解除中は他のアプリを使用中でも、依頼ごとに背面カメラで1枚撮影、または概略位置を取得して自分の Muse チャットに送ります。送信前の確認はありません。") {
                for (kind in AutoShare.kinds) {
                    val on = AutoShare.enabled(context,kind)
                    val label = AutoShare.label(kind)
                    addView(btn(if (on) "$label の自動送信をオフ" else "$label の自動送信をオン", !on) {
                        if (on) {
                            b?.cancelCapture(kind)
                            AutoShare.set(this@ControlActivity,kind,false)
                        } else enableAuto(kind)
                    })
                }
                if (b != null && b.autoState != "idle") addView(label(when (b.autoState) {
                    "acquiring" -> "取得中"
                    "sending" -> "送信中"
                    "sent" -> "Muse が受け付けました"
                    "cancelled" -> "処理を中断しました"
                    else -> "送信を確認できませんでした"
                }))
            }
        }
        if (connected && b != null) {
            block("Museに送る", "内容を確認して、自分の Muse のメインチャットに送ります。") {
                addView(Ui.actions(context, btn("写真を撮る") { capture() },btn("おおよその位置") { location() }))
            }
            block("端末からのお知らせ","電池残量が15%以下になった時、または選択したアプリに新着があった時に通知します。本文は読みません。") {
                addView(btn(if (b.batteryAlert) "電池のお知らせを停止" else "電池のお知らせを開始") { b.batteryAlert=!b.batteryAlert })
                when {
                    b.selected.isEmpty() -> addView(btn("通知元アプリを選ぶ") { chooseApp(b) })
                    !AppNotices.connected -> addView(btn("通知へのアクセス設定") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
                    else -> {
                        addView(label(b.selected))
                        addView(btn("通知元を変更") { chooseApp(b) })
                        addView(btn(if (b.notificationAlert) "新着のお知らせを停止" else "新着のお知らせを開始") { b.notificationAlert=!b.notificationAlert })
                    }
                }
            }
        }
        block("メモ帳","ここにあるテキストだけをMuseが読み書きできます。上書きや削除は許可しません。") {
            addView(btn("保存したメモを見る") { showNotes() })
        }
        block("ペアリング", if (paired) "この端末は登録済みです。" else "この端末は未登録です。") {
            addView(btn("接続設定を開く") { pair() })
            addView(btn("SDK トークンの発行ページ") { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://gadgets.muse.ai/settings/sdk-tokens"))) })
            if (paired || File(filesDir,"musegadget/sdk_token").exists()) addView(btn("端末の登録情報を消去") {
                if (GadgetService.lastState !in setOf("stopped","error")) toast("先にホームで停止してください")
                else confirm("端末内の登録を解除","接続情報とトークンを消去します。Muse 側の登録解除・失効は別途行ってください。","消去") {
                    if (GadgetService.forgetRegistration(this@ControlActivity)) goto(0)
                    else toast("先にホームで停止してから再度お試しください")
                }
            })
        }
        block("MuseDroid  ·  ${Ui.appVersion(this)}", "個人用の非公式アプリです。Muse Gadget Everywhere と Meta の Muse Gadget SDK を利用しています。") {
            addView(btn("通知の設定") { notificationSettings() })
            addView(btn("ライセンス") {
                AlertDialog.Builder(context).setTitle("Open source notices")
                    .setMessage(assets.open("licenses.txt").bufferedReader().use { it.readText() }).setPositiveButton("閉じる",null).show()
            })
        }
    }

    private fun showNotes() {
        val notes = SharedNotes(File(filesDir, "shared_notes"))
        LocalClient.load(this, notes::names) { result ->
            if (page != 2) return@load
            val names = result.getOrNull() ?: return@load toast("メモの一覧を取得できませんでした")
            if (names.isEmpty()) return@load toast("まだメモはありません")
            AlertDialog.Builder(this).setTitle("共有メモ").setItems(names.toTypedArray()) { _, i ->
                LocalClient.load(this, { notes.read(names[i]) }) show@{ read ->
                    if (page != 2) return@show
                    val body = read.getOrNull() ?: return@show toast("メモを読み込めませんでした")
                    AlertDialog.Builder(this).setTitle(names[i]).setMessage(body)
                        .setPositiveButton("閉じる", null).show()
                }
            }.show()
        }
    }

    private fun notificationSettings() = startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))

    private fun message() {
        val ticket = bridge?.review ?: return
        val input=Ui.field(this,"Museへのメッセージ",true)
        AlertDialog.Builder(this).setTitle("Muse に送る").setView(input).setPositiveButton("送信") { _,_ ->
            val text=input.text.toString().trim()
            if (text.length in 1..2000) send(ticket, text) else toast("1〜2000文字で入力してください")
        }.setNegativeButton("戻る",null).show()
    }

    private fun clearRequest() {
        bridge?.request=""
        getSystemService(NotificationManager::class.java).cancel(4)
        refresh()
    }
    private fun send(ticket: DeviceBridge.Review, text:String, jpeg:ByteArray?=null, kind: String? = null) {
        val b=bridge
        if (b == null || !b.canShare(ticket)) return toast("接続状態が変わりました。内容をもう一度確認してください")
        b.post(ticket, text, jpeg) { ok ->
            toast(if (ok) "Muse が受け付けました" else "送信を確認できません。再送前に Muse を確認してください")
        }
        if (kind != null && b.request == kind) clearRequest()
    }

    private fun enableAuto(kind: String) {
        if (!paired) return
        if (!GadgetService.notificationsVisible(this)) { toast("自動送信の通知を許可してください"); notificationSettings(); return }
        val perm = AutoShare.permission(kind)
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            pendingAuto = kind
            requestPermissions(arrayOf(perm), if (kind == "camera") 21 else 22)
            return
        }
        AutoShare.set(this,kind,true)
        if (bridge?.request == kind) clearRequest()
        refresh()
    }
    private var pendingAuto: String? = null
    private var pendingReview: DeviceBridge.Review? = null
    private var cameraReview: DeviceBridge.Review? = null

    private fun capture() {
        val b = bridge
        if (b == null || !b.canShare(b.review)) return toast("先に Muse に接続してください")
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            AutoShare.set(this, "camera", false)
            pendingReview = b.review
            requestPermissions(arrayOf(Manifest.permission.CAMERA),14)
            return
        }
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) return toast("撮影できるカメラアプリがありません")
        cameraReview = b.review
        try { startActivityForResult(intent,12) }
        catch (_: RuntimeException) {
            cameraReview = null
            toast("カメラアプリを起動できませんでした。権限と設定を確認してください")
        }
    }
    @Deprecated("Legacy Activity API")
    override fun onActivityResult(code:Int,result:Int,data:Intent?) {
        super.onActivityResult(code,result,data)
        if (code != 12) return
        val ticket = cameraReview
        cameraReview = null
        if (result != RESULT_OK || isFinishing || isDestroyed) return
        if (ticket == null || bridge?.canShare(ticket) != true)
            return toast("画面や接続状態が変わったため、写真の共有を中止しました")
        @Suppress("DEPRECATION")
        val image = runCatching { data?.extras?.get("data") as? Bitmap }.getOrNull()
            ?: return toast("プレビューを取得できません")
        val preview=ImageView(this).apply { setImageBitmap(image); adjustViewBounds=true }
        AlertDialog.Builder(this).setTitle("この写真を Muse に送りますか？").setView(preview)
            .setPositiveButton("送信") { _,_ ->
                LocalClient.load(this, {
                    val out = ByteArrayOutputStream()
                    check(image.compress(Bitmap.CompressFormat.JPEG,90,out))
                    out.toByteArray()
                }) { result ->
                    val jpeg = result.getOrNull() ?: return@load toast("写真の準備に失敗しました")
                    send(ticket, "端末で撮影した写真です。内容を教えてください。", jpeg, "camera")
                }
            }.setNegativeButton("戻る",null).show()
    }

    private var locating: CancellationSignal? = null
    private fun location() {
        val b = bridge
        if (b == null || !b.canShare(b.review)) return toast("先に Muse に接続してください")
        val ticket = b.review
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)!=PackageManager.PERMISSION_GRANTED) {
            AutoShare.set(this, "location", false)
            pendingReview = ticket
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION),13)
            return
        }
        val lm=getSystemService(LocationManager::class.java)
        if (!lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) { toast("ネットワーク位置情報を利用できません"); return }
        fun review(loc: android.location.Location?) {
            if (isFinishing || isDestroyed || DeviceBridge.dashboard.get() !== this || !b.canShare(ticket)) return
            val approx = AutoShare.approximate(loc) ?: return toast("最近の位置を取得できませんでした")
            confirm("位置を Muse に送りますか？",approx,"今回だけ送る") {
                send(ticket, approx, kind = "location")
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            locating?.cancel()
            val current = CancellationSignal()
            locating = current
            toast("現在地を確認しています")
            lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER,current,mainExecutor) { result ->
                if (locating === current && !current.isCanceled) {
                    locating = null
                    review(result)
                }
            }
        } else review(lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER))
    }
    override fun onStop() { locating?.cancel(); locating = null; super.onStop() }
    override fun onRequestPermissionsResult(code:Int,perms:Array<out String>,results:IntArray) {
        super.onRequestPermissionsResult(code,perms,results)
        if (isFinishing || isDestroyed) return
        if (code == 11) { GadgetService.start(this); return }
        val kind = when (code) {
            14, 21 -> "camera"
            13, 22 -> "location"
            else -> return
        }
        val auto = pendingAuto
        val ticket = pendingReview
        pendingAuto = null
        pendingReview = null
        if (perms.firstOrNull() != AutoShare.permission(kind) ||
            results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            return toast("${AutoShare.label(kind)} の権限が必要です。設定から変更できます")
        }
        try {
            when {
                code >= 21 && auto == kind -> enableAuto(kind)
                code < 21 && ticket != null && bridge?.canShare(ticket) == true ->
                    if (code == 14) capture() else location()
                else -> toast("画面や接続状態が変わりました。もう一度選択してください")
            }
        } catch (_: RuntimeException) { toast("権限と端末の設定を確認してください") }
    }
}

