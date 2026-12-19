package io.github.yamichi77.musedroid

import android.graphics.*
import kotlin.math.min
import kotlin.math.sin

/** Visual feedback only. All coordinates here are in dp. */
internal class MusePointer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
    }
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(6f, 21f)
        lineTo(10f, 11f)
        lineTo(21f, 7f)
        close()
    }
    private val bounds = RectF()
    private var last = -1L
    private var moving = false
    private var animate = false
    private var fromX = 0f
    private var fromY = 0f
    private var x = 0f
    private var y = 0f
    private var drawn = false

    fun reset() { drawn = false; last = -1L }

    fun begin(now: Long, animated: Boolean) {
        // Never queue visual waypoints behind fast taps.
        moving = animated && drawn && now - last in 75L until ActionEffects.CURSOR_MS
        fromX = x
        fromY = y
        last = now
        animate = animated
    }

    fun draw(c: Canvas, tx: Float, ty: Float, width: Float, height: Float, age: Long, tap: Boolean) {
        val t = if (moving) min(1f, age / 125f) else 1f
        val ease = t * t * (3f - 2f * t)
        x = fromX + (tx - fromX) * ease
        y = fromY + (ty - fromY) * ease
        drawn = true
        val opacity = if (animate) ((ActionEffects.CURSOR_MS - age) / 280f).coerceIn(0f, 1f) else 1f
        val press = if (tap && animate) ((age - if (moving) 125 else 0) / 165f).coerceIn(0f, 1f) else 0f
        val scale = 1f - .16f * sin(press * Math.PI).toFloat()
        val sx = if (x + 56f > width) -1f else 1f
        val sy = if (y + 56f > height) -1f else 1f
        fun ink(color: Int, stroke: Float = 0f): Paint {
            paint.color = color
            paint.alpha = (opacity * 255).toInt()
            paint.style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = stroke
            return paint
        }
        c.save()
        c.translate(x, y)
        c.scale(scale, scale)
        // Read the current owner-bound still on each draw, never the packaged launcher icon.
        MuseAvatar.image?.let { face ->
            c.save()
            c.translate(sx * 31f, sy * 31f)
            bounds.set(-21f, -21f, 21f, 21f)
            c.drawRoundRect(bounds, 11f, 11f, ink(0xff302539.toInt()))
            c.drawRoundRect(bounds, 11f, 11f, ink(0xffff91bc.toInt(), 2f))
            val fit = 17f / maxOf(face.width, face.height)
            val w = face.width * fit
            val h = face.height * fit
            bounds.set(-w, -h, w, h)
            c.drawBitmap(face, null, bounds, ink(Color.WHITE))
            c.restore()
        }
        c.scale(sx, sy)
        c.drawPath(arrow, ink(0xff521837.toInt(), 4f))
        c.drawPath(arrow, ink(Color.WHITE, 2f))
        c.drawPath(arrow, ink(0xffff659f.toInt()))
        c.restore()
    }
}
