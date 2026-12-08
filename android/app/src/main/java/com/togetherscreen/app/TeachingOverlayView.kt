package com.togetherscreen.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Renders live finger drawings and animated tap-indicator rings in normalized [0..1] coordinates.
 * Works both interactively over the remote SurfaceViewRenderer and as a touch-through system overlay.
 */
class TeachingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface TeachingTouchListener {
        fun onDrawPoint(phase: String, normX: Float, normY: Float)
        fun onTapPulse(normX: Float, normY: Float)
    }

    private data class Stroke(val points: MutableList<PointF> = mutableListOf())
    private data class TapPulse(val normX: Float, val normY: Float, val createdAtMs: Long)

    var touchListener: TeachingTouchListener? = null
    var interactionEnabled: Boolean = false

    private var remoteVideoWidth = 0
    private var remoteVideoHeight = 0

    private val strokes = mutableListOf<Stroke>()
    private var activeLocalStroke: Stroke? = null
    private var activeRemoteStroke: Stroke? = null
    private val tapPulses = mutableListOf<TapPulse>()

    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private val dragThresholdPx = 14f * resources.displayMetrics.density

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FB7185")
        style = Paint.Style.STROKE
        strokeWidth = 5f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val strokeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88000000")
        style = Paint.Style.STROKE
        strokeWidth = 8f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val pulseRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24")
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
    }

    private val pulseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FBBF24")
        style = Paint.Style.FILL
    }

    private val pulseLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val pulseBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0F172A")
        style = Paint.Style.FILL
    }

    private val path = Path()
    private val contentRect = RectF()

    fun setRemoteVideoSize(videoWidth: Int, videoHeight: Int) {
        remoteVideoWidth = videoWidth
        remoteVideoHeight = videoHeight
        invalidate()
    }

    fun clearAll() {
        strokes.clear()
        activeLocalStroke = null
        activeRemoteStroke = null
        tapPulses.clear()
        invalidate()
    }

    fun addRemoteDrawPoint(phase: String, normX: Float, normY: Float) {
        val x = normX.coerceIn(0f, 1f)
        val y = normY.coerceIn(0f, 1f)
        when (phase) {
            "start" -> {
                val stroke = Stroke().apply { points.add(PointF(x, y)) }
                strokes.add(stroke)
                activeRemoteStroke = stroke
                if (strokes.size > 60) {
                    strokes.removeAt(0)
                }
            }
            "move" -> {
                val target = activeRemoteStroke ?: Stroke().also {
                    strokes.add(it)
                    activeRemoteStroke = it
                }
                target.points.add(PointF(x, y))
            }
            "end" -> {
                activeRemoteStroke?.points?.add(PointF(x, y))
                activeRemoteStroke = null
            }
        }
        invalidate()
    }

    fun addTapPulse(normX: Float, normY: Float) {
        tapPulses.add(
            TapPulse(
                normX.coerceIn(0f, 1f),
                normY.coerceIn(0f, 1f),
                SystemClock.uptimeMillis()
            )
        )
        invalidate()
    }

    private fun computeContentRect(): RectF {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || remoteVideoWidth <= 0 || remoteVideoHeight <= 0) {
            contentRect.set(0f, 0f, vw, vh)
            return contentRect
        }

        val scale = min(vw / remoteVideoWidth.toFloat(), vh / remoteVideoHeight.toFloat())
        val renderedW = remoteVideoWidth * scale
        val renderedH = remoteVideoHeight * scale
        val left = (vw - renderedW) / 2f
        val top = (vh - renderedH) / 2f
        contentRect.set(left, top, left + renderedW, top + renderedH)
        return contentRect
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactionEnabled) return false

        val rect = computeContentRect()
        if (rect.width() <= 0f || rect.height() <= 0f) return false

        val normX = ((event.x - rect.left) / rect.width()).coerceIn(0f, 1f)
        val normY = ((event.y - rect.top) / rect.height()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                isDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot(event.x - downX, event.y - downY)
                if (!isDragging && dist >= dragThresholdPx) {
                    isDragging = true
                    val startNormX = ((downX - rect.left) / rect.width()).coerceIn(0f, 1f)
                    val startNormY = ((downY - rect.top) / rect.height()).coerceIn(0f, 1f)
                    val stroke = Stroke().apply {
                        points.add(PointF(startNormX, startNormY))
                        points.add(PointF(normX, normY))
                    }
                    strokes.add(stroke)
                    activeLocalStroke = stroke
                    touchListener?.onDrawPoint("start", startNormX, startNormY)
                    touchListener?.onDrawPoint("move", normX, normY)
                    invalidate()
                } else if (isDragging) {
                    activeLocalStroke?.points?.add(PointF(normX, normY))
                    touchListener?.onDrawPoint("move", normX, normY)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    activeLocalStroke?.points?.add(PointF(normX, normY))
                    activeLocalStroke = null
                    touchListener?.onDrawPoint("end", normX, normY)
                    invalidate()
                } else {
                    addTapPulse(normX, normY)
                    touchListener?.onTapPulse(normX, normY)
                }
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = computeContentRect()
        if (rect.width() <= 0f || rect.height() <= 0f) return

        for (stroke in strokes) {
            if (stroke.points.size < 2) continue
            path.reset()
            val first = stroke.points[0]
            path.moveTo(rect.left + first.x * rect.width(), rect.top + first.y * rect.height())
            for (i in 1 until stroke.points.size) {
                val pt = stroke.points[i]
                path.lineTo(rect.left + pt.x * rect.width(), rect.top + pt.y * rect.height())
            }
            canvas.drawPath(path, strokeShadowPaint)
            canvas.drawPath(path, strokePaint)
        }

        val now = SystemClock.uptimeMillis()
        val pulseDurationMs = 2400L
        val iterator = tapPulses.iterator()
        var hasActivePulses = false

        while (iterator.hasNext()) {
            val pulse = iterator.next()
            val elapsed = now - pulse.createdAtMs
            if (elapsed >= pulseDurationMs) {
                iterator.remove()
                continue
            }
            hasActivePulses = true
            val progress = elapsed.toFloat() / pulseDurationMs.toFloat()
            val alpha = ((1f - progress) * 255f).toInt().coerceIn(0, 255)
            val cx = rect.left + pulse.normX * rect.width()
            val cy = rect.top + pulse.normY * rect.height()
            val baseRadius = 16f * resources.displayMetrics.density
            val outerRadius = baseRadius + (34f * resources.displayMetrics.density * ((elapsed % 800L) / 800f))

            pulseFillPaint.alpha = (alpha * 0.45f).toInt()
            pulseRingPaint.alpha = alpha
            pulseLabelPaint.alpha = alpha
            pulseBadgePaint.alpha = (alpha * 0.85f).toInt()

            canvas.drawCircle(cx, cy, baseRadius, pulseFillPaint)
            canvas.drawCircle(cx, cy, outerRadius, pulseRingPaint)

            val labelY = (cy - baseRadius - 12f * resources.displayMetrics.density)
                .coerceAtLeast(36f * resources.displayMetrics.density)
            val padX = 28f * resources.displayMetrics.density
            val padY = 14f * resources.displayMetrics.density
            canvas.drawRoundRect(
                cx - padX,
                labelY - padY,
                cx + padX,
                labelY + 8f * resources.displayMetrics.density,
                12f,
                12f,
                pulseBadgePaint
            )
            canvas.drawText("TAP", cx, labelY, pulseLabelPaint)
        }

        if (hasActivePulses) {
            postInvalidateOnAnimation()
        }
    }
}
