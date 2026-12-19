package io.github.yamichi77.musedroid

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.min

internal enum class Effect { TAP, TYPE, UP, DOWN, LEFT, RIGHT }

/** Coordinates are in screen pixels. Never retain a UI node, its label or the typed text. */
internal class ActionEffects(context: Context) : View(context) {
    companion object {
        const val TRAIL_MS = 660L
        const val NUMBER_MS = 1150L
        const val CURSOR_MS = 1700L
        private const val BURST_GAP_MS = 100L
        private const val BURST_DRAW_MS = 80L
        private const val ROSE = 0xFFFF659F.toInt()
        private const val PETAL = 0xFFFFC4DD.toInt()
        private const val PLUM = 0xFF521837.toInt()
        private const val WHITE = Color.WHITE
    }

    private data class Mark(val effect: Effect, val box: Rect, val start: Long, val numbers: String) {
        val lifetime = if (numbers.isEmpty()) TRAIL_MS else NUMBER_MS
    }

    private val marks = ArrayList<Mark>(12)
    private val origin = IntArray(2)
    private val area = RectF()
    private val unit = resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.DEFAULT_BOLD
        textSize = 11f
        textAlign = Paint.Align.CENTER
    }
    private val halo = RadialGradient(0f, 0f, 1f, ROSE, 0x00FF659F, Shader.TileMode.CLAMP)
    private val streaks = intArrayOf(PLUM, ROSE, WHITE).map {
        LinearGradient(0f, 0f, 0f, 1f, it, it and 0x00FFFFFF, Shader.TileMode.CLAMP)
    }
    private val streakMatrix = Matrix()
    private val star = Path().apply {
        moveTo(0f, -1f)
        quadTo(.12f, -.12f, .82f, 0f)
        quadTo(.12f, .12f, 0f, 1f)
        quadTo(-.12f, .12f, -.82f, 0f)
        quadTo(-.12f, -.12f, 0f, -1f)
        close()
    }
    private var animate = true
    private val cursor = MusePointer()
    private var burstUntil = 0L
    private var nextDraw = Long.MAX_VALUE
    private val redraw = Runnable {
        nextDraw = Long.MAX_VALUE
        invalidate()
    }

    private fun scheduleFrame(now: Long, at: Long = now) {
        // Keep one wake-up even for static effects. A new tap can bring an idle fade forward
        // but a burst must never keep postponing a frame that's already due.
        val due = if (animate && now < burstUntil) minOf(now + BURST_DRAW_MS, burstUntil) else at
        if (nextDraw <= due) return
        if (nextDraw != Long.MAX_VALUE) removeCallbacks(redraw)
        nextDraw = due
        postOnAnimationDelayed(redraw, (due - now).coerceAtLeast(0L))
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isFocusable = false
        isClickable = false
    }

    fun show(effect: Effect, bounds: Rect, step: Int = 0) {
        val now = SystemClock.uptimeMillis()
        animate = ValueAnimator.areAnimatorsEnabled()
        if (marks.isNotEmpty() && now - marks.last().start < BURST_GAP_MS) burstUntil = now + BURST_GAP_MS
        cursor.begin(now, animate)
        if (step == 1) marks.clear()
        // Repeated keys share one badge. Do not stack a dozen flashes on top of each other.
        val previous = marks.lastOrNull { it.box == bounds && it.effect == effect }
        if (previous != null) marks.remove(previous)
        val numbers = when {
            step == 0 -> ""
            previous == null || previous.numbers.isEmpty() || now - previous.start >= NUMBER_MS -> step.toString()
            else -> (previous.numbers.split('·').takeLast(2) + step.toString()).joinToString("·")
        }
        if (marks.size >= 12) marks.removeAt(0)
        marks.add(Mark(effect, Rect(bounds), now, numbers))
        // Schedule the wave with the next frame. An immediate traversal barrier delays readback.
        scheduleFrame(now)
    }

    fun clear() {
        removeCallbacks(redraw)
        nextDraw = Long.MAX_VALUE
        burstUntil = 0L
        marks.clear()
        cursor.reset()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        getLocationOnScreen(origin)
        for (i in marks.lastIndex downTo 0) {
            val keep = if (i == marks.lastIndex) CURSOR_MS else marks[i].lifetime
            if (now - marks[i].start >= keep) marks.removeAt(i)
        }
        if (marks.isEmpty()) return
        canvas.save()
        canvas.scale(unit, unit)
        for (i in marks.indices) {
            val mark = marks[i]
            val age = now - mark.start
            val fade = if (animate) ((mark.lifetime - age) / 230f).coerceIn(0f, 1f)
                else if (age < mark.lifetime) 1f else 0f
            val progress = if (animate) (age / TRAIL_MS.toFloat()).coerceAtMost(1f) else .5f
            area.set(mark.box)
            area.offset(-origin[0].toFloat(), -origin[1].toFloat())
            if (!area.intersect(0f, 0f, width.toFloat(), height.toFloat())) continue
            val x = area.centerX() / unit
            val y = area.centerY() / unit
            val w = area.width() / unit
            val h = area.height() / unit
            canvas.save()
            canvas.translate(x, y)
            val rank = marks.lastIndex - i
            var tipX = x
            var tipY = y
            val light = fade * when (rank) { 0 -> 1f; 1 -> .74f; else -> .45f }
            when (mark.effect) {
                Effect.TYPE -> {
                    field(canvas, w, h, progress, light)
                    tipX += w * .36f
                    tipY += h * .4f
                }
                Effect.TAP -> {
                    tap(canvas, progress, light, rank)
                    if (mark.numbers.isNotEmpty()) {
                        badge(canvas, mark.numbers, x, y, fade * if (rank == 0) 1f else .84f)
                    }
                }
                else -> {
                    val horizontal = mark.effect == Effect.LEFT || mark.effect == Effect.RIGHT
                    canvas.rotate(when (mark.effect) {
                        Effect.LEFT -> -90f
                        Effect.RIGHT -> 90f
                        Effect.DOWN -> 180f
                        else -> 0f
                    })
                    val length = min(148f, (if (horizontal) w else h) * .54f)
                    val p = min(1f, progress / .69f)
                    val offset = length * (.5f - p * p * (3f - 2f * p))
                    trail(canvas, length, offset, progress, light)
                    when (mark.effect) {
                        Effect.UP -> tipY += offset
                        Effect.DOWN -> tipY -= offset
                        Effect.LEFT -> tipX += offset
                        else -> tipX -= offset
                    }
                }
            }
            canvas.restore()
            if (rank == 0) cursor.draw(canvas, tipX, tipY, width / unit, height / unit, age, mark.effect == Effect.TAP)
        }
        canvas.restore()
        val idleUntil = marks.last().start + CURSOR_MS - 280
        if (animate && (now >= idleUntil || marks.any { now < it.start + it.lifetime })) scheduleFrame(now)
        else {
            val next = marks.minOf { if (now < it.start + it.lifetime) it.start + it.lifetime else it.start + CURSOR_MS }
            scheduleFrame(now, if (animate) idleUntil else next)
        }
    }

    private fun paint(color: Int, opacity: Float, stroke: Float = 0f): Paint {
        ink.color = color
        ink.alpha = (255 * opacity.coerceIn(0f, 1f)).toInt()
        ink.style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.STROKE
        ink.strokeWidth = stroke
        return ink
    }

    private fun glow(c: Canvas, x: Float, y: Float, size: Float, alpha: Float) {
        c.save()
        c.translate(x, y)
        c.scale(size, size)
        paint(WHITE, alpha).shader = halo
        c.drawCircle(0f, 0f, 1f, ink)
        ink.shader = null
        c.restore()
    }

    private fun sparkle(c: Canvas, x: Float, y: Float, size: Float, alpha: Float) {
        glow(c, x, y, size * 1.7f, alpha * .75f)
        c.save()
        c.translate(x, y)
        c.scale(size, size)
        c.drawPath(star, paint(ROSE, alpha, .32f))
        c.drawPath(star, paint(WHITE, alpha))
        c.restore()
    }

    private fun tap(c: Canvas, t: Float, alpha: Float, rank: Int) {
        val ease = 1f - (1f - t) * (1f - t)
        val pulse = alpha * (1f - t)
        val r = 12f + ease * 10f
        glow(c, 0f, 0f, r + 12f, pulse * .63f)
        if (animate && rank < 2 && t < 1f) {
            c.drawCircle(0f, 0f, 11f + ease * 29f, paint(PETAL, pulse, 1.4f))
            val d = 12f + ease * 25f
            sparkle(c, -.8f * d, -.68f * d, 6f, pulse)
            sparkle(c, d, .28f * d, 4.6f, pulse)
            sparkle(c, -.47f * d, .96f * d, 3.4f, pulse)
        }
        c.drawCircle(0f, 0f, r, paint(PLUM, alpha * .66f, 5f))
        c.drawCircle(0f, 0f, r, paint(ROSE, alpha, 3.8f))
        c.drawCircle(0f, 0f, r, paint(WHITE, alpha, 1.8f))
    }

    private fun badge(c: Canvas, numbers: String, x: Float, y: Float, alpha: Float) {
        val half = maxOf(9f, ink.measureText(numbers) / 2f + 5f)
        val dx = (x + 17f).coerceIn(half + 1f, maxOf(half + 1f, width / unit - half - 1f)) - x
        val dy = if (y < 26f) 16f else -16f
        area.set(dx - half, dy - 9f, dx + half, dy + 9f)
        c.drawRoundRect(area, 9f, 9f, paint(PLUM, alpha))
        c.drawRoundRect(area, 9f, 9f, paint(PETAL, alpha, 1.2f))
        c.drawText(numbers, dx, dy - (ink.ascent() + ink.descent()) / 2f, paint(WHITE, alpha))
    }

    private fun field(c: Canvas, w: Float, h: Float, t: Float, alpha: Float) {
        val x = maxOf(1f, w / 2f - 3f)
        val y = maxOf(1f, h / 2f - 3f)
        area.set(-x, -y, x, y)
        c.drawRoundRect(area, 9f, 9f, paint(ROSE, .28f * alpha, 7f + 7f * (1f - t)))
        c.drawRoundRect(area, 9f, 9f, paint(ROSE, alpha, 4f))
        c.drawRoundRect(area, 9f, 9f, paint(WHITE, alpha, 1.7f))
        if (animate) {
            sparkle(c, x - 5f, -y + 2f, 8f - t * 3f, alpha)
            sparkle(c, -x + 4f, y - 3f, 4f, alpha)
        }
    }

    // Scroll actions have a direction and a container, not a physical gesture path.
    private fun trail(c: Canvas, length: Float, y: Float, t: Float, alpha: Float) {
        val tail = min(length * .5f, y + length * .67f)
        if (tail > y) {
            streakMatrix.setScale(1f, tail - y)
            streakMatrix.postTranslate(0f, y)
            for (i in streaks.indices) {
                val gradient = streaks[i]
                gradient.setLocalMatrix(streakMatrix)
                paint(WHITE, if (i == 0) alpha * .48f else alpha,
                    when (i) { 0 -> 7f; 1 -> 5f; else -> 2f }).shader = gradient
                c.drawLine(0f, y, 0f, tail, ink)
            }
            ink.shader = null
        }
        glow(c, 0f, y, 21f, alpha * .85f)
        for (sign in -1..1 step 2) {
            c.drawLine(0f, y, sign * 8f, y + 9f, paint(PLUM, alpha * .74f, 6f))
            c.drawLine(0f, y, sign * 8f, y + 9f, paint(ROSE, alpha, 4.8f))
            c.drawLine(0f, y, sign * 8f, y + 9f, paint(WHITE, alpha, 2.4f))
        }
        if (animate && t >= .69f) {
            val d = (t - .69f) * 76f
            sparkle(c, -d, y - d * .57f, 5f, alpha)
            sparkle(c, d * .8f, y - d * .8f, 4f, alpha)
        }
    }
}
