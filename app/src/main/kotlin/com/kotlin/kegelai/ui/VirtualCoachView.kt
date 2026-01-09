package com.kotlin.kegelai.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

class VirtualCoachView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 标准动作的 normalized landmarks (0..1) */
    var coachLandmarks: List<Pair<Float, Float>> = emptyList()
        set(value) {
            field = smoothLandmarks(field, value, 0.25f)
            // 有数据时淡入
            targetAlpha = if (value.isNotEmpty()) 1f else 0f
        }

    // ---------- Paint ----------
    private val bodyPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.argb(90, 180, 180, 180)
        isAntiAlias = true
    }

    private val edgePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(255, 255, 0, 0)
        isAntiAlias = true
    }

    // ---------- 平滑 & 动画 ----------
    private var currentAlpha = 0f
    private var targetAlpha = 0f

    // ---------- 拖动 ----------
    private var downRawX = 0f
    private var downRawY = 0f
    private var startTx = 0f
    private var startTy = 0f


    init {
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = translationX
                    startTy = translationY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    translationX = startTx + dx
                    translationY = startTy + dy
                    true
                }

                else -> false
            }
        }
    }


    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (coachLandmarks.size < 33) return // 确保包含手脚关键点

        val pelvis = avg(23, 24)
        val cx = width.toFloat() - width * 0.2f  // 右上角偏移
        val cy = height * 0.1f
        val scale = min(width, height) * 0.6f

        fun map(i: Int): PointF {
            val (x, y) = coachLandmarks[i]
            return PointF(
                cx + (x - pelvis.first) * scale,
                cy + (y - pelvis.second) * scale
            )
        }
        // 躯干
        drawHull(canvas, listOf(11,12,24,23), ::map)
        drawHead(canvas, ::map)
        // 手臂
        drawLimbChain(canvas, listOf(11,13,15,17,19,21), ::map) // 左臂
        drawLimbChain(canvas, listOf(12,14,16,18,20,22), ::map) // 右臂
        // 腿部
        drawLimbChain(canvas, listOf(23,25,27,31), ::map) // 左腿
        drawLimbChain(canvas, listOf(24,26,28,32), ::map) // 右腿
    }

    private fun drawLimbChain(canvas: Canvas, indices: List<Int>, map: (Int)->PointF) {
        for (i in 0 until indices.size - 1) {
            val p0 = map(indices[i])
            val p1 = map(indices[i+1])
            canvas.drawLine(p0.x, p0.y, p1.x, p1.y, edgePaint)
            canvas.drawCircle(p0.x, p0.y, width*0.015f, bodyPaint)
        }
        // 最后一个点
        val last = map(indices.last())
        canvas.drawCircle(last.x, last.y, width*0.015f, bodyPaint)
    }


    // ---------- Drawing helpers ----------

    private fun drawHull(
        canvas: Canvas,
        idx: List<Int>,
        map: (Int) -> PointF
    ) {
        val path = Path()
        idx.forEachIndexed { i, id ->
            val p = map(id)
            if (i == 0) path.moveTo(p.x, p.y)
            else path.lineTo(p.x, p.y)
        }
        path.close()
        canvas.drawPath(path, bodyPaint)
        canvas.drawPath(path, edgePaint)
    }

    private fun drawHead(canvas: Canvas, map: (Int) -> PointF) {
        val nose = map(0)
        val r = width * 0.06f
        canvas.drawCircle(nose.x, nose.y, r, bodyPaint)
        canvas.drawCircle(nose.x, nose.y, r, edgePaint)
    }

    // ---------- Utils ----------

    private fun avg(a: Int, b: Int): Pair<Float, Float> {
        val p0 = coachLandmarks[a]
        val p1 = coachLandmarks[b]
        return Pair(
            (p0.first + p1.first) / 2f,
            (p0.second + p1.second) / 2f
        )
    }

    /** 低通滤波，避免抖动 */
    private fun smoothLandmarks(
        prev: List<Pair<Float, Float>>,
        curr: List<Pair<Float, Float>>,
        alpha: Float
    ): List<Pair<Float, Float>> {
        if (prev.isEmpty()) return curr
        val n = min(prev.size, curr.size)
        return List(n) { i ->
            Pair(
                prev[i].first * (1 - alpha) + curr[i].first * alpha,
                prev[i].second * (1 - alpha) + curr[i].second * alpha
            )
        }
    }
}
