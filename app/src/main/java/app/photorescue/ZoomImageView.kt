package app.photorescue

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/** Pinch or double-tap to inspect faces at full detail. */
class ZoomImageView(context: Context, attrs: AttributeSet?) : AppCompatImageView(context, attrs) {
    private val transform = Matrix()
    private var fit = 1f
    private var scale = 1f

    init { scaleType = ScaleType.MATRIX }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoom(d.scaleFactor, d.focusX, d.focusY); return true }
    })
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scale > fit * 1.1f) reset() else zoom(maxOf(1.5f, fit * 3) / scale, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            transform.postTranslate(-dx, -dy); settle(); return true
        }
    })

    override fun setImageBitmap(bm: Bitmap?) { super.setImageBitmap(bm); reset() }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); reset() }

    private fun reset() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        fit = minOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        scale = fit
        transform.setScale(fit, fit)
        settle()
    }

    private fun zoom(factor: Float, x: Float, y: Float) {
        val target = (scale * factor).coerceIn(fit, maxOf(4f, fit))
        transform.postScale(target / scale, target / scale, x, y)
        scale = target
        settle()
    }

    private fun settle() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()).also { transform.mapRect(it) }
        fun shift(start: Float, end: Float, size: Int) = when {
            end - start <= size -> (size - (end - start)) / 2 - start
            start > 0 -> -start
            end < size -> size - end
            else -> 0f
        }
        transform.postTranslate(shift(r.left, r.right, width), shift(r.top, r.bottom, height))
        imageMatrix = transform
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) taps.onTouchEvent(event)
        return true
    }
}
