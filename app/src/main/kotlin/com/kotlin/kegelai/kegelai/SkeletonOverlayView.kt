package com.kotlin.kegelai.kegelai

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.*

class SkeletonOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var userLandmarks: List<PointF> = emptyList()
        set(value) {
            field = smoothPoints(field, value, smoothFactorUser)
        }
    var standardLandmarks: List<PointF> = emptyList()
        set(value) {
            field = smoothPoints(field, value, smoothFactorStd)
        }

    // similarity / completion
    var similarityScore: Float = 0f
    var completionScore: Float = 0f

    // guidance（由 Activity 设置）
    private var guidanceText: String? = null
    private var guidancePos: PointF? = null

    // 动画 alpha（0..1）
    private var guidanceAlpha: Float = 0f
    private var guidanceAnimator: ValueAnimator? = null

    // 平滑参数
    private val smoothFactorUser = 0.3f
    private val smoothFactorStd = 0.25f

    // paints
    private val paintUser = Paint().apply {
        color = Color.GREEN
        strokeWidth = 6f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val paintStandard = Paint().apply {
        color = Color.argb(90, 255, 0, 0) // 红色半透明（如你要求）
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val jointPaintUser = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val jointPaintStandard = Paint().apply {
        color = Color.argb(200, 255, 0, 0) // 红色关节点
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 40f
        isAntiAlias = true
        typeface = Typeface.DEFAULT_BOLD
    }

    private val bubblePaint = Paint().apply {
        color = Color.argb(210, 0, 0, 0)
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val progressPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 20f
        isAntiAlias = true
        strokeCap = Paint.Cap.ROUND
    }

    // skeleton connections (MediaPipe 33 + toes/heels)
    private val skeletonConnections = listOf(
        11 to 13, 13 to 15, 15 to 17, 15 to 19, 15 to 21,
        12 to 14, 14 to 16, 16 to 18, 16 to 20, 16 to 22,
        11 to 12, 11 to 23, 12 to 24, 23 to 24,
        23 to 25, 25 to 27, 27 to 29, 29 to 31, 27 to 31,
        24 to 26, 26 to 28, 28 to 30, 30 to 32, 28 to 32,
        27 to 29, 28 to 30,
        29 to 31, 30 to 32
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 可选：如果你想也在 overlay 中显示标准骨架（半透明）
         drawSkeleton(canvas, standardLandmarks, paintStandard, jointPaintStandard)

        // 绘制用户骨架（绿色）
        drawSkeleton(canvas, userLandmarks, paintUser, jointPaintUser)

        // 绘制完成度圆环（左上）
        drawSimilarityRing(canvas)

        // 绘制 guidance（如果有），使用 guidanceAlpha 做淡入淡出
        drawGuidance(canvas)
    }

    private fun drawSkeleton(canvas: Canvas, points: List<PointF>, paintLine: Paint, paintJoint: Paint) {
        if (points.isEmpty()) return

        for ((a, b) in skeletonConnections) {
            if (a in points.indices && b in points.indices) {
                val p0 = points[a]; val p1 = points[b]
                canvas.drawLine(p0.x, p0.y, p1.x, p1.y, paintLine)
            }
        }

        val radius = min(width, height) / 140f
        for (p in points) {
            canvas.drawCircle(p.x, p.y, radius, paintJoint)
        }
    }

    private fun drawSimilarityRing(canvas: Canvas) {
        val padding = 20f
        val radius = 60f
        val cx = padding + radius
        val cy = padding + radius

        val color = when {
            completionScore >= 85 -> Color.GREEN
            completionScore >= 50 -> Color.YELLOW
            else -> Color.RED
        }
        progressPaint.color = color

        val rectF = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
        val sweepAngle = completionScore / 100f * 360f

        // 背景
        progressPaint.alpha = 60
        canvas.drawArc(rectF, -90f, 360f, false, progressPaint)
        // 进度
        progressPaint.alpha = 255
        canvas.drawArc(rectF, -90f, sweepAngle, false, progressPaint)

        // 文本
        val text = "${completionScore.toInt()}%"
        val textW = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        canvas.drawText(text, cx - textW / 2, cy + (fm.descent - fm.ascent) / 4, textPaint)
    }

    private fun drawGuidance(canvas: Canvas) {
        val text = guidanceText ?: return
        val pos = guidancePos ?: return

        // if alpha nearly zero, skip
        if (guidanceAlpha <= 0.01f) return

        // bubble 尺寸
        val padding = 12f
        val textW = textPaint.measureText(text)
        val textH = textPaint.fontMetrics.run { descent - ascent }
        val left = pos.x - textW / 2 - padding
        val right = pos.x + textW / 2 + padding
        val top = pos.y - textH - padding * 2
        val bottom = pos.y + padding

        // 限制不出界
        val l = left.coerceAtLeast(8f)
        val r = right.coerceAtMost(width - 8f)
        val t = top.coerceAtLeast(8f)
        val b = bottom.coerceAtMost(height - 8f)

        val rect = RectF(l, t, r, b)

        // apply alpha to paints (0..255)
        val a = (guidanceAlpha.coerceIn(0f, 1f) * 255).toInt()
        bubblePaint.alpha = a
        textPaint.alpha = a

        canvas.drawRoundRect(rect, 12f, 12f, bubblePaint)

        // arrow pointing to body part
        val arrowPath = Path()
        val arrowW = 18f
        val arrowH = 12f
        val arrowCx = pos.x.coerceIn(l + arrowW, r - arrowW)
        arrowPath.moveTo(arrowCx - arrowW / 2, b)
        arrowPath.lineTo(arrowCx + arrowW / 2, b)
        arrowPath.lineTo(arrowCx, b + arrowH)
        arrowPath.close()
        canvas.drawPath(arrowPath, bubblePaint)

        // draw text
        val tx = rect.left + (rect.width() - textW) / 2f
        val ty = rect.top + padding - textPaint.fontMetrics.ascent
        canvas.drawText(text, tx, ty, textPaint)

        // reset alphas to defaults so other drawings unaffected
        bubblePaint.alpha = 210
        textPaint.alpha = 255
    }

    /**
     * Activity 调用此接口设置或清除 guidance。
     * 如果 text/pos 与当前相同，不会重复触发动画。
     * text==null 表示隐藏提示（淡出）。
     */
    fun setGuidance(text: String?, pos: PointF?) {
        val sameText = (text == guidanceText)
        val samePos = (pos == guidancePos)
        if (sameText && samePos) return // no change

        // cancel running animator
        guidanceAnimator?.cancel()

        // update stored values
        guidanceText = text
        guidancePos = pos

        val target = if (text.isNullOrEmpty()) 0f else 1f
        val start = guidanceAlpha
        guidanceAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 300L
            addUpdateListener { anim ->
                guidanceAlpha = anim.animatedValue as Float
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    // 指数平滑 low-pass filter
    private fun smoothPoints(prev: List<PointF>, curr: List<PointF>, alpha: Float): List<PointF> {
        if (prev.isEmpty()) return curr.map { PointF(it.x, it.y) }
        val n = max(prev.size, curr.size)
        val out = mutableListOf<PointF>()
        for (i in 0 until n) {
            val px = if (i < prev.size) prev[i].x else curr.getOrNull(i)?.x ?: 0f
            val py = if (i < prev.size) prev[i].y else curr.getOrNull(i)?.y ?: 0f
            val cx = curr.getOrNull(i)?.x ?: px
            val cy = curr.getOrNull(i)?.y ?: py
            out.add(PointF(px * (1 - alpha) + cx * alpha, py * (1 - alpha) + cy * alpha))
        }
        return out
    }
}
