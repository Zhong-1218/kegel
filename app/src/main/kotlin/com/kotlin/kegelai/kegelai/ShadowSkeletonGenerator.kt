package com.kotlin.kegelai.kegelai

import android.graphics.PointF
import kotlin.math.max
import kotlin.math.min

/**
 * ShadowSkeletonGenerator
 *
 * 提供：
 *  - fromFrame(...) : 将标准动作 Frame 中的 normalized landmarks -> PreviewView 屏幕坐标 (PointF list)
 *  - getFrameAtTime(...) : 根据 elapsedMs 从 KegelAction 中获取插值后的 Frame（循环播放）
 *
 * 依赖项目已有的 Frame / Landmark 类型：
 *  data class Landmark(val x: Float, val y: Float, val z: Float, val v: Float)
 *  data class Frame(val t: Float, val landmarks: List<Landmark>)
 *  data class KegelAction(val frames: List<Frame>, val duration: Float, ...)
 */
object ShadowSkeletonGenerator {

    /**
     * 将 Frame 中的归一化 landmark (0..1) 映射到 PreviewView 屏幕坐标。
     *
     * @param frame 源帧（必须包含 landmarks：List<Landmark>）
     * @param viewWidth PreviewView 宽度（px）
     * @param viewHeight PreviewView 高度（px）
     * @param imageWidth PoseEstimator 输入 bitmap 宽度（px） — rotation 已在 analyzer 中处理
     * @param imageHeight PoseEstimator 输入 bitmap 高度（px）
     * @param mirrored  若 PreviewView 做了视觉镜像（previewView.scaleX=-1f），请传 true（对 x 做 1-x）
     */
    fun fromFrame(
        frame: Frame,
        viewWidth: Int,
        viewHeight: Int,
        imageWidth: Int,
        imageHeight: Int,
        mirrored: Boolean = true
    ): List<PointF> {
        if (frame.landmarks.isEmpty() || viewWidth <= 0 || viewHeight <= 0) return emptyList()

        // 如果 imageW/H 无效则回退为 view 尺寸（避免除零）
        val iw = if (imageWidth > 0) imageWidth.toFloat() else viewWidth.toFloat()
        val ih = if (imageHeight > 0) imageHeight.toFloat() else viewHeight.toFloat()

        // FILL_CENTER 显示策略需要按 max(scaleX, scaleY) 缩放并居中偏移
        val scale = max(viewWidth.toFloat() / iw, viewHeight.toFloat() / ih)
        val drawW = iw * scale
        val drawH = ih * scale
        val offsetX = (viewWidth - drawW) / 2f
        val offsetY = (viewHeight - drawH) / 2f

        val out = ArrayList<PointF>(frame.landmarks.size)
        for (lm in frame.landmarks) {
            // 保护性 clamp 防止异常值
            val nx = lm.x.coerceIn(0f, 1f)
            val ny = lm.y.coerceIn(0f, 1f)
            val sx = if (mirrored) (1f - nx) else nx
            val px = offsetX + sx * iw * scale
            val py = offsetY + ny * ih * scale
            out.add(PointF(px, py))
        }

        // 确保返回 33 个点（MediaPipe Pose 33）
        while (out.size < 33) {
            // 用最后一个有效点填充，避免 overlay 绘制越界
            val last = out.lastOrNull() ?: PointF(viewWidth / 2f, viewHeight / 2f)
            out.add(PointF(last.x, last.y))
        }

        return out
    }

    /**
     * 根据 elapsedMs 从 action 中取当前帧（循环），并对相邻帧做线性插值（每个 landmark 的 x,y,z,v 插值）
     * 返回一个新的 Frame（使用项目已有 Frame/ Landmark 类型）
     */
    fun getFrameAtTime(action: KegelAction, elapsedMs: Long): Frame {
        val frames = action.frames
        if (frames.isEmpty()) return Frame(0f, emptyList())

        val duration = try {
            // 如果 action 有 duration 字段优先使用，否则用最后一帧时间
            val declared = action::class.java.getDeclaredField("duration").let {
                it.isAccessible = true; it.get(action)
            } as? Number
            (declared?.toFloat() ?: frames.last().t)
        } catch (_: Throwable) {
            frames.last().t
        }.coerceAtLeast(0.0001f)

        val tSec = ((elapsedMs / 1000f) % duration).coerceIn(0f, duration)

        // binary search-ish for prev/next (linear scan is fine for moderate frame counts)
        var prevIndex = 0
        for (i in 0 until frames.size - 1) {
            if (tSec >= frames[i].t && tSec < frames[i + 1].t) {
                prevIndex = i
                break
            }
        }
        val nextIndex = min(prevIndex + 1, frames.lastIndex)
        val prev = frames[prevIndex]
        val next = frames[nextIndex]

        // if same frame or zero span -> return prev (no interpolation needed)
        val span = next.t - prev.t
        if (prevIndex == nextIndex || span <= 1e-6f) return prev

        val alpha = ((tSec - prev.t) / span).coerceIn(0f, 1f)

        // landmarks lists may be equal length; we interpolate up to max count but prefer min size to avoid NPE
        val count = max(prev.landmarks.size, next.landmarks.size)
        val interp = ArrayList<Landmark>(count)

        for (i in 0 until count) {
            val a = prev.landmarks.getOrNull(i)
            val b = next.landmarks.getOrNull(i)
            if (a == null && b == null) continue
            val ax = a?.x ?: b!!.x
            val ay = a?.y ?: b!!.y
            val az = a?.z ?: b!!.z
            val av = a?.v ?: b!!.v

            val bx = b?.x ?: ax
            val by = b?.y ?: ay
            val bz = b?.z ?: az
            val bv = b?.v ?: av

            val ix = ax * (1 - alpha) + bx * alpha
            val iy = ay * (1 - alpha) + by * alpha
            val iz = az * (1 - alpha) + bz * alpha
            val iv = av * (1 - alpha) + bv * alpha

            interp.add(Landmark(ix, iy, iz, iv))
        }

        return Frame(tSec, interp)
    }
}
