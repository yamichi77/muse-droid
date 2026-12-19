package io.github.yamichi77.musedroid.fixture

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Disposable calculator with keys for delayed results, layout and target changes. */
class Keypad : Activity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(22,135,22,80) }
        fun line(id: Int, size: Float, h: Int) = TextView(this).apply {
            this.id=id; textSize=size; gravity=android.view.Gravity.END
            root.addView(this,LinearLayout.LayoutParams(-1,h))
        }
        val expr=line(R.id.expression,26f,95)
        val out=line(R.id.answer,25f,88)
        val flag=line(R.id.flag,15f,64)
        var formula=""
        var mode="ok"
        val keys=linkedMapOf<String,Button>()
        fun render() {
            expr.text=if(formula.isBlank()) "0" else formula
            out.text=try { formula.trimEnd('=').split("+").sumOf { s -> s.split("×").map { it.toLong() }.reduce(Long::times) }.toString() }
                     catch (_:Exception) { "—" }
        }
        fun clear() {
            keys.forEach { (label,b) -> b.text=label; b.isEnabled=true }
            formula=""; mode="ok"; flag.text="Ready"; render()
        }
        fun press(key:String) {
            when (key) {
                "AC" -> clear()
                "Banner" -> { flag.text="Loading"; flag.postDelayed({ flag.text="Loaded" },135) }
                "Idle" -> Unit
                "Slow" -> flag.postDelayed({ flag.text="Done" },120)
                "Leave" -> startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                "Rename","Double","Disable" -> { mode=key; flag.text=key }
                else -> {
                    formula+=key
                    render()
                    if (formula=="1") when (mode) {
                        "Rename" -> keys.getValue("0").text="X"
                        "Double" -> keys.getValue("9").text="0"
                        "Disable" -> keys.getValue("0").isEnabled=false
                    }
                }
            }
        }
        fun row(vararg labels:String) {
            val group=LinearLayout(this)
            root.addView(group, LinearLayout.LayoutParams(-1, 131))
            labels.forEach { key ->
                val b=Button(this).apply {
                    isAllCaps=false; text=key; textSize=if(key.length>2) 13f else 24f
                    id=when(key) {
                        "0" -> R.id.digit_0
                        "1" -> R.id.digit_1
                        "2" -> R.id.digit_2
                        "3" -> R.id.digit_3
                        "×" -> R.id.op_mul
                        "+" -> R.id.op_add
                        "=" -> R.id.eq
                        else -> android.view.View.NO_ID
                    }
                    setOnClickListener{ press(key) }
                    if (key in listOf("1", "2") && intent.getBooleanExtra("delayFirstTap", false)) {
                        accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
                            private var delayed = false
                            private var missingAcks = 2
                            override fun performAccessibilityAction(host: android.view.View, action: Int, args: Bundle?): Boolean {
                                if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) {
                                    if (key == "1" && !delayed) {
                                        delayed = true
                                        android.os.SystemClock.sleep(950)
                                    }
                                    if (key == "2" && missingAcks > 0) {
                                        missingAcks--
                                        super.performAccessibilityAction(host, action, args)
                                        return false // The click took effect but was not acknowledged.
                                    }
                                }
                                return super.performAccessibilityAction(host, action, args)
                            }
                        }
                    }
                }
                keys[key]=b
                group.addView(b,LinearLayout.LayoutParams(0,-1,1f))
            }
        }
        row("7","8","9","AC")
        row("4","5","6","×")
        row("1","2","3","+")
        row("0","=")
        row("Banner","Idle","Slow","Leave")
        row("Rename","Double","Disable")
        clear()
        setContentView(root)
    }
}
