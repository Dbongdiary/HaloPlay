// SPDX-License-Identifier: AGPL-3.0-only
// Original HaloPlay chrome. This decorates Android controls, never the iPhone's video stream.
package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/** Static shaders keep the glass effect inexpensive on older phones; no blur or render loop. */
internal class HaloBackdropDrawable(
    private val night: Boolean,
    private val base: Int,
    private val accent: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweep = Path()

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        paint.shader = LinearGradient(0f, 0f, w, h,
            intArrayOf(haloBlend(base, accent, if (night) .10f else .035f), base,
                haloBlend(base, Color.rgb(127, 109, 216), if (night) .13f else .065f)),
            floatArrayOf(0f, .53f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = RadialGradient(w * .9f, h * .06f, maxOf(w * .8f, h * .5f),
            intArrayOf(haloAlpha(accent, if (night) 43 else 29), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = RadialGradient(-w * .15f, h * .8f, w * .95f,
            intArrayOf(haloAlpha(Color.rgb(160, 114, 240), if (night) 30 else 22), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        canvas.drawRect(bounds, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = haloAlpha(accent, if (night) 12 else 17)
        sweep.reset()
        sweep.moveTo(-w * .2f, h * .63f)
        sweep.cubicTo(w * .35f, h * .14f, w * .62f, h * 1.02f, w * 1.15f, h * .36f)
        canvas.drawPath(sweep, paint)
        paint.style = Paint.Style.FILL
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/** A translucent layered pane with a restrained rim, readable even without backdrop blur. */
internal class HaloGlassDrawable(
    private val night: Boolean,
    private val base: Int,
    private val accent: Int,
    private val radius: Float,
    private val density: Float,
    private val emphasis: Boolean = false,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pane = RectF()
    private var fill: Shader? = null
    private var rim: Shader? = null

    override fun onBoundsChange(bounds: Rect) {
        pane.set(bounds)
        pane.inset(density * .6f, density * .6f)
        val top = haloBlend(base, if (emphasis) accent else Color.WHITE,
            if (night) { if (emphasis) .19f else .09f } else .52f)
        val bottom = haloBlend(base, accent, if (emphasis) .07f else .018f)
        fill = LinearGradient(pane.left, pane.top, pane.right, pane.bottom,
            haloAlpha(top, if (night) 232 else 245), haloAlpha(bottom, if (night) 213 else 226),
            Shader.TileMode.CLAMP)
        rim = LinearGradient(pane.left, pane.top, pane.right, pane.bottom,
            intArrayOf(haloAlpha(Color.WHITE, if (night) 82 else 250),
                haloAlpha(accent, if (night) 33 else 48),
                haloAlpha(Color.WHITE, if (night) 15 else 180)),
            floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.shader = fill
        canvas.drawRoundRect(pane, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.shader = rim
        canvas.drawRoundRect(pane, radius, radius, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
    }

    override fun getOutline(outline: Outline) { outline.setRoundRect(bounds, radius) }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Decorative HaloPlay H and orbit. No pairing or connection state is implied by the illustration. */
internal class HaloOrbitView(context: Context, private val accent: Int, private val night: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val x = width / 2f
        val y = height / 2f
        paint.shader = RadialGradient(x, y, size * .48f,
            intArrayOf(haloAlpha(accent, if (night) 46 else 30), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        canvas.drawCircle(x, y, size * .49f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        for (index in 0..2) {
            val radius = size * (.25f + index * .085f)
            oval.set(x - radius, y - radius * .69f, x + radius, y + radius * .69f)
            paint.color = haloAlpha(accent, 95 - index * 28)
            paint.strokeWidth = size * .007f
            val saved = canvas.save()
            canvas.rotate(-28f + index * 9f, x, y)
            canvas.drawOval(oval, paint)
            canvas.restoreToCount(saved)
        }
        paint.style = Paint.Style.FILL
        paint.color = haloAlpha(accent, if (night) 24 else 16)
        canvas.drawCircle(x, y, size * .21f, paint)
        paint.color = accent
        paint.strokeWidth = size * .035f
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(x - size * .075f, y - size * .105f, x - size * .075f, y + size * .105f, paint)
        canvas.drawLine(x + size * .075f, y - size * .105f, x + size * .075f, y + size * .105f, paint)
        canvas.drawLine(x - size * .075f, y, x + size * .075f, y, paint)
        paint.strokeCap = Paint.Cap.BUTT
    }
}

internal fun haloAlpha(color: Int, alpha: Int): Int = (color and 0x00ffffff) or (alpha.coerceIn(0, 255) shl 24)

internal fun haloBlend(from: Int, to: Int, fraction: Float): Int {
    val f = fraction.coerceIn(0f, 1f)
    fun channel(a: Int, b: Int) = (a + (b - a) * f).toInt()
    return Color.rgb(channel(Color.red(from), Color.red(to)), channel(Color.green(from), Color.green(to)),
        channel(Color.blue(from), Color.blue(to)))
}
