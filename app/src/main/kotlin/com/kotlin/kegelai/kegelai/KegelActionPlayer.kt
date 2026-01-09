package com.kotlin.kegelai.kegelai

import android.os.Handler
import android.os.Looper
import com.kotlin.kegelai.ui.CoachGlbView

class KegelActionPlayer(
    private val coachView: CoachGlbView,
    private val action: KegelAction
) {
    private var currentFrameIndex = 0
    private val handler = Handler(Looper.getMainLooper())
    private var playing = false

    private val frameInterval: Long
        get() = (1000 / action.fps).toLong()

    private val playRunnable = object : Runnable {
        override fun run() {
            if (!playing) return

            if (currentFrameIndex >= action.frames.size) {
                currentFrameIndex = 0 // 循环播放
            }

            val frame = action.frames[currentFrameIndex]
            updateCoachView(frame.landmarks)
            currentFrameIndex++
            handler.postDelayed(this, frameInterval)
        }
    }

    private fun updateCoachView(landmarks: List<Landmark>) {
        if (!coachView.isModelReady()) return

        // 将 Landmark 转换为 Landmark3D（保留 v）
        val landmarks3D = landmarks.map { lm ->
            Landmark3D(lm.x, lm.y, lm.z, lm.v)
        }
        coachView.updatePoseFrom3DLandmarks(landmarks3D)
    }


    fun play() {
        if (playing) return
        playing = true
        handler.post(playRunnable)
    }

    fun pause() {
        playing = false
        handler.removeCallbacks(playRunnable)
    }

    fun stop() {
        playing = false
        handler.removeCallbacks(playRunnable)
        currentFrameIndex = 0
        coachView.resetPose()
    }
}
