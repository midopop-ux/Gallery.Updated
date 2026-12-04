package com.goodwy.gallery.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Interactive overlay for selecting a horizontal strip to remove from the middle of an image
 * so the remaining top and bottom portions can be stitched together.
 */
class SubtractOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val DRAG_NONE = 0
        private const val DRAG_TOP = 1
        private const val DRAG_BOTTOM = 2
        private const val DRAG_MOVE = 3
        private const val MIN_BAND_FRACTION = 0.04f
        private const val MAX_BAND_FRACTION = 0.92f
    }

    private var imageContentWidth: Int = 0
    private var imageContentHeight: Int = 0
    private var cutTop: Float = 0.38f
    private var cutBottom: Float = 0.62f

    private var dragMode: Int = DRAG_NONE
    private var dragStartY: Float = 0f
    private var dragStartTop: Float = 0f
    private var dragStartBottom: Float = 0f

    var onBandChangedListener: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val edgeHitSlop = 24f * density
    private val pillHalfWidth = 22f * density
    private val pillHalfHeight = 3.5f * density

    private val bandFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FF3B30")
        style = Paint.Style.FILL
    }

    private val bandBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF5252")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        pathEffect = DashPathEffect(floatArrayOf(12f * density, 6f * density), 0f)
    }

    private val cutLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val handlePillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(3f * density, 0f, 1f * density, 0x66000000)
    }

    private val centerGripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCFFFFFF")
        style = Paint.Style.FILL
    }

    fun setImageDimensions(imgWidth: Int, imgHeight: Int) {
        if (imgWidth > 0 && imgHeight > 0) {
            imageContentWidth = imgWidth
            imageContentHeight = imgHeight
            invalidate()
        }
    }

    fun resetBand() {
        cutTop = 0.38f
        cutBottom = 0.62f
        dragMode = DRAG_NONE
        notifyBandChanged()
        invalidate()
    }

    fun getNormalizedBand(): Pair<Float, Float> = Pair(cutTop, cutBottom)

    private fun getRemovedPercent(): Int = ((cutBottom - cutTop) * 100f).toInt().coerceIn(1, 99)

    private fun notifyBandChanged() {
        onBandChangedListener?.invoke(getRemovedPercent())
    }

    private fun getImageDisplayRect(): RectF {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        if (imageContentWidth <= 0 || imageContentHeight <= 0) {
            return RectF(0f, 0f, vw, vh)
        }
        val bw = imageContentWidth.toFloat()
        val bh = imageContentHeight.toFloat()
        val scale = minOf(vw / bw, vh / bh)
        val dw = bw * scale
        val dh = bh * scale
        val left = (vw - dw) / 2f
        val top = (vh - dh) / 2f
        return RectF(left, top, left + dw, top + dh)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = getImageDisplayRect()
        val bandTop = rect.top + cutTop * rect.height()
        val bandBottom = rect.top + cutBottom * rect.height()

        // Shade the middle strip that will be subtracted
        canvas.drawRect(rect.left, bandTop, rect.right, bandBottom, bandFillPaint)
        canvas.drawRect(rect.left, bandTop, rect.right, bandBottom, bandBorderPaint)

        // Crisp cut boundaries with top/bottom drag pills
        canvas.drawLine(rect.left, bandTop, rect.right, bandTop, cutLinePaint)
        canvas.drawLine(rect.left, bandBottom, rect.right, bandBottom, cutLinePaint)

        val cx = rect.centerX()
        canvas.drawRoundRect(
            cx - pillHalfWidth,
            bandTop - pillHalfHeight,
            cx + pillHalfWidth,
            bandTop + pillHalfHeight,
            pillHalfHeight,
            pillHalfHeight,
            handlePillPaint
        )
        canvas.drawRoundRect(
            cx - pillHalfWidth,
            bandBottom - pillHalfHeight,
            cx + pillHalfWidth,
            bandBottom + pillHalfHeight,
            pillHalfHeight,
            pillHalfHeight,
            handlePillPaint
        )

        // Subtle center grip bar inside the removed strip when tall enough
        val bandH = bandBottom - bandTop
        if (bandH >= 28f * density) {
            val midY = (bandTop + bandBottom) / 2f
            val gripHalfW = 14f * density
            val gripH = 2.5f * density
            canvas.drawRoundRect(
                cx - gripHalfW,
                midY - gripH / 2f,
                cx + gripHalfW,
                midY + gripH / 2f,
                gripH,
                gripH,
                centerGripPaint
            )
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val rect = getImageDisplayRect()
        val rectH = rect.height().coerceAtLeast(1f)
        val bandTop = rect.top + cutTop * rectH
        val bandBottom = rect.top + cutBottom * rectH

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x < rect.left - edgeHitSlop || event.x > rect.right + edgeHitSlop) {
                    return false
                }
                val dTop = abs(event.y - bandTop)
                val dBot = abs(event.y - bandBottom)
                dragStartY = event.y
                dragStartTop = cutTop
                dragStartBottom = cutBottom

                dragMode = when {
                    dTop <= edgeHitSlop && dTop <= dBot -> DRAG_TOP
                    dBot <= edgeHitSlop -> DRAG_BOTTOM
                    event.y in bandTop..bandBottom -> DRAG_MOVE
                    else -> DRAG_NONE
                }
                return dragMode != DRAG_NONE
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DRAG_NONE) return false
                val deltaNorm = (event.y - dragStartY) / rectH
                when (dragMode) {
                    DRAG_TOP -> {
                        val maxTop = (cutBottom - MIN_BAND_FRACTION).coerceAtLeast(0f)
                        val minTop = (cutBottom - MAX_BAND_FRACTION).coerceAtLeast(0f)
                        cutTop = (dragStartTop + deltaNorm).coerceIn(minTop, maxTop)
                    }
                    DRAG_BOTTOM -> {
                        val minBot = (cutTop + MIN_BAND_FRACTION).coerceAtMost(1f)
                        val maxBot = (cutTop + MAX_BAND_FRACTION).coerceAtMost(1f)
                        cutBottom = (dragStartBottom + deltaNorm).coerceIn(minBot, maxBot)
                    }
                    DRAG_MOVE -> {
                        val bandSize = dragStartBottom - dragStartTop
                        val newTop = (dragStartTop + deltaNorm).coerceIn(0f, 1f - bandSize)
                        cutTop = newTop
                        cutBottom = newTop + bandSize
                    }
                }
                notifyBandChanged()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DRAG_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
