package io.github.yamichi77.musedroid

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.*

/** Original companion. One slow motion cycle while the dashboard is visible. */
class AvatarView(c: Context) : View(c) {
    var mode = "stopped"
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val portraitPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val portraitBounds = RectF()
    private val eyes = floatArrayOf(-18f,18f)
    private val glows = listOf(0xff474981.toInt(),0xff26675e.toInt()).map {
        RadialGradient(0f,0f,73f,it,0x0010121D,Shader.TileMode.CLAMP)
    }
    private val shells = listOf(0xffbabafa.toInt(),0xff96fadc.toInt()).map {
        LinearGradient(0f,-36f,0f,42f,0xfff8f8ff.toInt(),it,Shader.TileMode.CLAMP)
    }
    override fun onDraw(g: Canvas) {
        super.onDraw(g)
        val face = MuseAvatar.image
        if (face != null) {
            val factor = min(width.toFloat()/face.width, height.toFloat()/face.height)
            val w = factor * face.width
            val h = factor * face.height
            val x = (width-w)/2f
            val y = (height-h)/2f
            portraitBounds.set(x, y, x + w, y + h)
            g.drawBitmap(face, null, portraitBounds, portraitPaint)
            return
        }
        val scale = min(width / 334f, height / 148f)
        g.save()
        g.translate(width / 2f, height / 2f)
        g.scale(scale, scale)
        val t = (SystemClock.uptimeMillis() % 60000) / 1000f
        val live = mode == "connected"
        val asleep = mode == "stopped" || mode == "error"
        val mint = if (live) 0xff96fadc.toInt() else 0xffbabafa.toInt()
        val theme = if (live) 1 else 0
        fun fill(color: Int) { brush.shader = null; brush.color = color; brush.style = Paint.Style.FILL }
        fun stroke(color: Int, w: Float) { fill(color); brush.style = Paint.Style.STROKE; brush.strokeWidth = w; brush.strokeCap = Paint.Cap.ROUND }
        val floatY = if (asleep) 3f else 3f * sin(t * 1.8f)
        g.save()
        g.scale(1.7f,1f)
        brush.shader = glows[theme]
        brush.style = Paint.Style.FILL
        g.drawRect(-160f, -76f, 160f, 76f, brush)
        g.restore()
        stroke(0x446f79ad, 1f)
        g.save()
        g.rotate(-11f)
        g.drawOval(-119f, -40f, 119f, 40f, brush)
        g.drawOval(-91f, -57f, 91f, 57f, brush)
        g.restore()
        for (i in 0..15) {
            val x = (i * 71 % 163 + 10f) * if (i % 2 == 0) 1 else -1
            val y = i * 53 % 130 - 65f
            fill(if (i % 4 == 0) 0xfffde4a0.toInt() else 0x90939fd3.toInt())
            if (i % 4 != 0) g.drawCircle(x, y, 1.6f, brush)
            else {
                g.drawOval(x-1f,y-5f,x+1f,y+5f,brush)
                g.drawOval(x-4f,y-1f,x+4f,y+1f,brush)
            }
        }
        fill(0x59101326)
        g.drawOval(-44f, 47f, 44f, 56f, brush)
        g.translate(0f, floatY)
        stroke(mint, 3.5f)
        g.drawLine(0f,-30f,9f,-49f,brush)
        fill(0xffffda91.toInt())
        g.drawCircle(10f,-50f,6f,brush)
        fill(mint)
        g.drawRoundRect(-60f,-8f,60f,20f,12f,12f,brush)
        brush.shader = shells[theme]
        g.drawRoundRect(-51f,-36f,51f,41f,36f,36f,brush)
        fill(0xff1b2038.toInt())
        g.drawRoundRect(-42f,-23f,42f,31f,25f,25f,brush)
        for (x in eyes) {
            stroke(mint, 5.5f)
            if (asleep || t % 4.8f < .16f) g.drawArc(x-6f,-1f,x+6f,10f,20f,140f,false,brush)
            else g.drawLine(x,-3f,x,6f,brush)
            fill(0xfff995b3.toInt())
            g.drawOval(x*1.38f-5f,11f,x*1.38f+5f,15f,brush)
        }
        stroke(0xfff5e9fb.toInt(), 2.6f)
        g.drawArc(-5f,6f,5f,14f,20f,140f,false,brush)
        g.restore()
        if (!asleep && isShown && android.animation.ValueAnimator.areAnimatorsEnabled()) postInvalidateDelayed(65)
    }
}
