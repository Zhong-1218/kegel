package com.kotlin.kegelai.kegelai

data class Landmark(
    val x: Float,
    val y: Float,
    val z: Float,
    val v: Float
)

data class Frame(
    val t: Float,
    val landmarks: List<Landmark>
)

data class KegelAction(
    val action_id: String,
    val name: String,
    val view: String,
    val fps: Int,
    val duration: Double, // 秒
    val landmark_format: String,
    val frames: List<Frame>
)

data class KegelFeatures(
    val hip_height_ratio: Float = 0f,
    val left_knee_angle: Float = 0f,
    val right_knee_angle: Float = 0f
)
