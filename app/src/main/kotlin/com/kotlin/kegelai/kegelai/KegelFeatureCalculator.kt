package com.kotlin.kegelai.kegelai

import android.graphics.PointF
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 从 2D 关键点计算凯格尔训练特征
 * 输入：屏幕坐标系 PointF（来自 PoseEstimator）
 */
object KegelFeatureCalculator {

    /**
     * landmarks 约定：
     * MediaPipe Pose 33 点，index 与官方一致
     */
    fun from2D(landmarks: List<PointF>): KegelFeatures {
        if (landmarks.size < 29) {
            return KegelFeatures() // 返回空特征
        }

        val leftHip = landmarks[23]
        val rightHip = landmarks[24]
        val leftKnee = landmarks[25]
        val rightKnee = landmarks[26]
        val leftAnkle = landmarks[27]
        val rightAnkle = landmarks[28]
        val leftShoulder = landmarks[11]
        val rightShoulder = landmarks[12]

        val hipCenter = midpoint(leftHip, rightHip)
        val shoulderCenter = midpoint(leftShoulder, rightShoulder)

        // 髋部高度比例（越大越高）
        val bodyHeight = distance(shoulderCenter, midpoint(leftAnkle, rightAnkle))
        val hipHeightRatio =
            if (bodyHeight > 1f)
                (shoulderCenter.y - hipCenter.y) / bodyHeight
            else 0f

        return KegelFeatures(
            hip_height_ratio = clamp01(hipHeightRatio),
            left_knee_angle = calcAngle(leftHip, leftKnee, leftAnkle),
            right_knee_angle = calcAngle(rightHip, rightKnee, rightAnkle)
        )
    }

    private fun midpoint(a: PointF, b: PointF): PointF =
        PointF((a.x + b.x) / 2f, (a.y + b.y) / 2f)

    private fun distance(a: PointF, b: PointF): Float =
        sqrt((a.x - b.x).pow(2) + (a.y - b.y).pow(2))

    /**
     * 计算关节角度（度）
     */
    private fun calcAngle(a: PointF, b: PointF, c: PointF): Float {
        val ab = PointF(a.x - b.x, a.y - b.y)
        val cb = PointF(c.x - b.x, c.y - b.y)

        val dot = ab.x * cb.x + ab.y * cb.y
        val mag =
            sqrt(ab.x * ab.x + ab.y * ab.y) *
                    sqrt(cb.x * cb.x + cb.y * cb.y)

        if (mag < 1e-4f) return 0f

        val cos = clamp(dot / mag, -1f, 1f)
        return Math.toDegrees(acos(cos).toDouble()).toFloat()
    }

    private fun clamp01(v: Float): Float = min(1f, max(0f, v))
    private fun clamp(v: Float, min: Float, max: Float): Float =
        min(max, max(min, v))
}
