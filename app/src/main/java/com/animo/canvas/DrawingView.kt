package com.animo.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * One layer as the view renders it. Bitmaps are owned by the EditorSession;
 * the view only blits them.
 */
class LayerRender(val bitmap: Bitmap, val opacity: Float, val visible: Boolean)

/** A baked onion-skin neighbor: half-res tinted bitmap + draw alpha. */
class OnionRender(val bitmap: Bitmap, val alpha: Float)

/**
 * The drawing surface: a plain hardware-accelerated View.
 *
 * Committed content lives in per-layer Bitmaps, blitted bottom→top (each is
 * a GPU texture — cheap; textures re-upload only when a bitmap mutates).
 * The live stroke is drawn as a hardware Path at the ACTIVE layer's Z — so
 * it correctly appears under layers above — and only rasterized into the
 * layer bitmap on finger-up: the classic low-latency inking pattern.
 *
 * One finger draws; two fingers pan/zoom/rotate (a second finger landing
 * cancels the live stroke — it was the start of a navigation gesture).
 */
class DrawingView(context: Context) : View(context) {

    private var contentW = 0
    private var contentH = 0
    private var layers: List<LayerRender> = emptyList()
    private var activeIndex = -1
    private var onionSkins: List<OnionRender> = emptyList()
    private var playbackFrame: Bitmap? = null
    private val contentRect = RectF()

    val transform = CanvasTransform()

    /** Current brush; the preview paint is rebuilt when this changes. */
    var brush: BrushSettings = BrushSettings()
        set(value) {
            field = value
            previewPaint = value.buildPreviewPaint()
        }
    private var previewPaint: Paint = brush.buildPreviewPaint()

    /** Called with the finished, smoothed stroke path (canvas coordinates). */
    var onStrokeFinished: ((android.graphics.Path) -> Unit)? = null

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

    /** Sets the canvas dimensions and fits the view once. Call before [setLayers]. */
    fun setCanvasSize(width: Int, height: Int) {
        contentW = width
        contentH = height
        fittedOnce = false
        if (this.width > 0) fitToScreen()
        invalidate()
    }

    /**
     * Replaces the render list (storage order: index 0 = bottom) and the
     * active layer index. Cheap — assign and invalidate; call after load and
     * after every structural/opacity/visibility change or undo/redo.
     */
    fun setLayers(layers: List<LayerRender>, activeIndex: Int) {
        this.layers = layers
        this.activeIndex = activeIndex
        invalidate()
    }

    /** Baked onion-skin neighbors, drawn under the artwork. */
    fun setOnionSkins(skins: List<OnionRender>) {
        onionSkins = skins
        invalidate()
    }

    /**
     * Playback mode: non-null replaces the layer stack with one precomposited
     * frame and disables touch input; null returns to editing.
     */
    fun setPlaybackFrame(bitmap: Bitmap?) {
        playbackFrame = bitmap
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
        contentRect.set(0f, 0f, contentW.toFloat(), contentH.toFloat())

        val pb = playbackFrame
        if (pb != null) {
            canvas.save()
            canvas.concat(transform.matrix)
            bitmapPaint.alpha = 255
            canvas.drawBitmap(pb, null, contentRect, bitmapPaint)
            canvas.restore()
            return
        }

        if (layers.isEmpty()) return
        canvas.save()
        canvas.concat(transform.matrix)
        canvas.drawRect(0f, 0f, contentW.toFloat(), contentH.toFloat(), paperPaint)

        // Onion skins sit between the paper and the artwork.
        for (onion in onionSkins) {
            bitmapPaint.alpha = (onion.alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(onion.bitmap, null, contentRect, bitmapPaint)
        }

        // Layers up to and including the active one, then the live stroke at
        // the active layer's Z, then the layers above it.
        val splitAt = if (activeIndex in layers.indices) activeIndex else layers.size - 1
        for (i in 0..splitAt) drawLayer(canvas, layers[i])
        stroke?.let { live ->
            canvas.drawPath(live.path, previewPaint)
        }
        for (i in splitAt + 1 until layers.size) drawLayer(canvas, layers[i])

        bitmapPaint.alpha = 255
        canvas.restore()
    }

    private fun drawLayer(canvas: Canvas, layer: LayerRender) {
        if (!layer.visible || layer.opacity <= 0f) return
        bitmapPaint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
        canvas.drawBitmap(layer.bitmap, 0f, 0f, bitmapPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (playbackFrame != null) return true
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

    /** Hands the finished stroke to the session (undo + rasterization live there). */
    private fun commitStroke() {
        val s = stroke ?: return
        stroke = null
        strokePointerId = -1
        s.finish()
        onStrokeFinished?.invoke(s.path)
    }
}
