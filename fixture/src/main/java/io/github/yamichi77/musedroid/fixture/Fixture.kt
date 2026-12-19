package io.github.yamichi77.musedroid.fixture

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.*

/** Local-only target. No permissions, network, or storage. */
class Fixture : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val col = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(32,140,32,140) }
        val output = TextView(this).apply { text = "準備完了"; textSize = 24f }
        val input = EditText(this).apply { hint = "テスト入力"; isSingleLine = true }
        col.addView(output)
        col.addView(input)
        val applyButton = Button(this).apply {
            text = "反映"
            setOnClickListener { output.text = "入力結果 " + input.text }
        }
        col.addView(applyButton)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                applyButton.text = if (s.toString()=="変更テスト") "別のボタン" else "反映"
                if (s.toString() == "遅い入力") {
                    // Simulate a busy target after Android accepts SET_TEXT, before the first readback.
                    android.os.Handler(mainLooper).postAtFrontOfQueue { Thread.sleep(350) }
                }
            }
        })
        col.addView(Button(this).apply {
            text = "保護画面"
            setOnClickListener {
                input.setText("")
                input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                output.text = "機密情報テスト"
            }
        })
        var count = 0
        col.addView(Button(this).apply {
            text = "+1"
            setOnClickListener { output.text = "回数 " + (++count) }
        })
        col.addView(Button(this).apply {
            text = "遅延"
            setOnClickListener { postDelayed({ output.text = "遅延結果 " + (++count) },120) }
        })
        col.addView(Button(this).apply {
            text = "変更なし"
            setOnClickListener { }
        })
        col.addView(Button(this).apply {
            text = "画面移動"
            setOnClickListener { startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS)) }
        })
        repeat(30) { i -> col.addView(TextView(this).apply {
            text = "スクロール確認 $i"; textSize=19f; setPadding(0,36,0,36)
        }) }
        setContentView(ScrollView(this).apply { addView(col) })
    }
}
