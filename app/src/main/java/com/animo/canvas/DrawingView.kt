package com.animo.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/**
 * The drawing surface: a plain hardware-accelerated View.
 *
 * Committed content lives in the layer Bitmap (drawn as a texture — cheap).
 * The live stroke is drawn as a hardware Path on top and only rasterized
 * into the bitmap on finger-up: the classic low-latency inking pattern.
 *
 * One finger draws; two fingers pan/zoom/rotate (a second finger landing
 * cancels the live stroke — it was the start of a navigation gesture).
 */
class DrawingView(context: Context) : View(context) {

    private var contentW = 0
    private var contentH = 0
    private var layerBitmap: Bitmap? = null
    private var layerCanvas: Canvas? = null

    val transform = CanvasTransform()

    var brushColor: Int = 0xFF1A1A1A.toInt()
    var brushSize: Float = 5f
    var onStrokeCommitted: (() -> Unit)? = null

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paperPaint = Paint().apply { color = Color.WHITE }

    private var stroke: StrokeBuilder? = null
    private var strokePointerId = -1
    private val mapped = FloatArray(2)

    private var gestureId1 = -1
    private var gestureId2 = -1
    private var prevX1 = 0f
    private var prevY1 = 0f
    private var prevX2 = 0f
    private var prevY2 = 0f

    private var fittedOnce = false

    fun setContent(bitmap: Bitmap, width: Int, height: Int) {
        layerBitmap = bitmap
        layerCanvas = Canvas(bitmap)
        contentW = width
        contentH = height
        fittedOnce = false
        if (this.width > 0) fitToScreen()
        invalidate()
    }

    fun fitToScreen() {
        if (contentW == 0 || width == 0) return
        transform.fitInto(width.toFloat(), height.toFloat(), contentW.toFloat(), contentH.toFloat())
        fittedOnce = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!fittedOnce) fitToScreen()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF101014.toInt())
        val bmp = layerBitmap ?: return
        canvas.save()
        canvas.concat(transform.matrix)
        canvas.drawRect(0f, 0f, contentW.toFloat(), contentH.toFloat(), paperPaint)
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        stroke?.let { live ->
            strokePaint.color = brushColor
            strokePaint.strokeWidth = brushSize
            canvas.drawPath(live.path, strokePaint)
        }
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                requestUnbufferedDispatch(event)
                strokePointerId = event.getPointerId(0)
                val s = StrokeBuilder()
                transform.screenToCanvas(event.x, event.y, mapped)
                s.start(mapped[0], mapped[1])
                stroke = s
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Second finger: this is navigation, not drawing.
                stroke = null
                strokePointerId = -1
                if (event.pointerCount == 2) {
                    gestureId1 = event.getPointerId(0)
                    gestureId2 = event.getPointerId(1)
                    prevX1 = event.getX(0); prevY1 = event.getY(0)
                    prevX2 = event.getX(1); prevY2 = event.getY(1)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (gestureId1 != -1 && event.pointerCount >= 2) {
                    val i1 = event.findPointerIndex(gestureId1)
                    val i2 = event.findPointerIndex(gestureId2)
                    if (i1 >= 0 && i2 >= 0) {
                        val x1 = event.getX(i1); val y1 = event.getY(i1)
                        val x2 = event.getX(i2); val y2 = event.getY(i2)
                        transform.applyGesture(prevX1, prevY1, prevX2, prevY2, x1, y1, x2, y2)
                        prevX1 = x1; prevY1 = y1
                        prevX2 = x2; prevY2 = y2
                    }
                } else {
                    val s = stroke
                    if (s != null) {
                        val idx = event.findPointerIndex(strokePointerId)
                        if (idx >= 0) {
                            // Consume batched historical samples for smooth curves
                            for (h in 0 until event.historySize) {
                                transform.screenToCanvas(
                                    event.getHistoricalX(idx, h),
                                    event.getHistoricalY(idx, h),
                                    mapped
                                )
                                s.add(mapped[0], mapped[1])
                            }
                            transform.screenToCanvas(event.getX(idx), event.getY(idx), mapped)
                            s.add(mapped[0], mapped[1])
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val lifted = event.getPointerId(event.actionIndex)
                if (lifted == gestureId1 || lifted == gestureId2) {
                    gestureId1 = -1
                    gestureId2 = -1
                }
            }

            MotionEvent.ACTION_UP -> {
                commitStroke()
                gestureId1 = -1
                gestureId2 = -1
            }

            MotionEvent.ACTION_CANCEL -> {
                stroke = null
                strokePointerId = -1
                gestureId1 = -1
                gestureId2 = -1
            }
        }
        invalidate()
        return true
    }

    /** Rasterizes the live stroke into the layer bitmap (software canvas). */
    private fun commitStroke() {
        val s = stroke ?: return
        stroke = null
        strokePointerId = -1
        val target = layerCanvas ?: return
        s.finish()
        strokePaint.color = brushColor
        strokePaint.strokeWidth = brushSize
        target.drawPath(s.path, strokePaint)
        onStrokeCommitted?.invoke()
    }
}
