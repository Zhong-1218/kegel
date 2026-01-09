package com.kotlin.kegelai.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import java.lang.reflect.Method
import java.util.ArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 优化版 PoseEstimator
 *
 * - 单线程后台 worker（避免高并发创建线程）
 * - 下采样输入（默认 320x320）
 * - 节流（minIntervalMs）避免每帧都推理
 * - non-blocking 提交； detect(bitmap) 保持存在但改为提交帧并返回最近异步结果（向后兼容）
 */
class PoseEstimator(ctx: Context) {
    private val TAG = "PoseEstimator"

    @Volatile
    private var landmarker: PoseLandmarker? = null

    // 缓存反射方法以提高性能（landmark.x()/y()）
    private var xMethod: Method? = null
    private var yMethod: Method? = null

    // 最新的 PoseLandmarkerResult（异步回调更新）
    @Volatile
    private var latestPoseResult: PoseLandmarkerResult? = null

    // 最新解析的坐标缓存（方便 UI 直接取）
    private val latestLandmarks = AtomicReference<List<Pair<Float, Float>>>(emptyList())

    // 后台队列（容量 1 => 保证实时，丢弃旧帧）
    private val queue = LinkedBlockingQueue<FrameItem>(1)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "PoseEstimatorWorker") }

    // 控制 worker 运行
    private val running = AtomicBoolean(true)

    // 节流设置（ms），可外部调整
    @Volatile
    var minIntervalMs: Long = 125L // 默认 ~8fps。想要更高 fps 可调小到 80~40ms（但会重负载）

    // 下采样输入大小（可调）
    @Volatile
    var targetWidth: Int = 320

    @Volatile
    var targetHeight: Int = 320

    // 上次提交处理时间（ms）
    @Volatile
    private var lastProcessTimeMs: Long = 0L

    init {
        setupPoseLandmarker(ctx)
        // 启动 worker 循环
        worker.execute { workerLoop() }
    }

    @Synchronized
    private fun setupPoseLandmarker(ctx: Context, modelAssetPath: String = "pose_landmarker_full.task") {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAssetPath)
                .setDelegate(com.google.mediapipe.tasks.core.Delegate.GPU) // 尝试 GPU（设备支持）
                .build()

            val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.5f)
                .setMinPosePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setResultListener { result: PoseLandmarkerResult, _: MPImage ->
                    try {
                        // 更新最新的异步结果
                        latestPoseResult = result
                        val landmarks = parsePoseResultInternal(result)
                        latestLandmarks.set(landmarks)
                        Log.v(TAG, "Pose callback -> parsed ${landmarks.size} landmarks")
                    } catch (e: Throwable) {
                        Log.w(TAG, "Error processing pose result: ${e.message}")
                        latestLandmarks.set(emptyList())
                    }
                }
                .setErrorListener { error ->
                    Log.e(TAG, "PoseLandmarker error: $error")
                }
                .build()

            landmarker = PoseLandmarker.createFromOptions(ctx, options)
            Log.i(TAG, "PoseLandmarker created (LIVE_STREAM, model=$modelAssetPath)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create PoseLandmarker: ${e.message}", e)
            throw e
        }
    }

    /**
     * 兼容旧调用：调用方仍然可以使用 detect(bitmap)。
     * 实际行为：把 bitmap 提交到后台队列进行异步检测，并返回最近一次异步到达的 PoseLandmarkerResult（可能是旧的）。
     */
    fun detect(bitmap: Bitmap): PoseLandmarkerResult? {
        try {
            // 非阻塞提交：如果队列满则替换旧帧
            submitFrameInternal(bitmap)
        } catch (e: Exception) {
            Log.w(TAG, "detect() submitFrame failed: ${e.message}")
        }
        // 返回最近一次异步回调的结果（向后兼容）
        return latestPoseResult
    }

    /**
     * 提交帧到内部队列（替换旧帧以保持最新）
     */
    private fun submitFrameInternal(bitmap: Bitmap) {
        if (!running.get()) return
        val item = FrameItem(bitmap, System.currentTimeMillis())
        if (!queue.offer(item)) {
            // 队列已满：丢弃旧帧，保留最新
            queue.poll()
            queue.offer(item)
        }
    }

    /**
     * workerLoop：按节流、下采样、构造 MPImage 并调用 detectAsync
     */
    private fun workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted) {
            try {
                val item = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                val now = System.currentTimeMillis()
                val elapsed = now - lastProcessTimeMs
                if (elapsed < minIntervalMs) {
                    // 跳帧保持节流
                    continue
                }

                // 在 worker 线程做缩放（避免 UI 线程开销）
                val scaledBitmap = try {
                    scaleAndRotateToTarget(item.bitmap, targetWidth, targetHeight, 0)
                } catch (t: Throwable) {
                    Log.w(TAG, "scale failed: ${t.message}")
                    item.bitmap
                }

                try {
                    val mpImage = BitmapImageBuilder(scaledBitmap).build()
                    // 调用异步 detect：不阻塞 worker
                    landmarker?.detectAsync(mpImage, item.timestampMs)
                    lastProcessTimeMs = System.currentTimeMillis()
                } catch (t: Throwable) {
                    Log.w(TAG, "detectAsync failed: ${t.message}")
                } finally {
                    // 如果我们创建了一个新的 scaledBitmap（而非直接使用 item.bitmap），可以选择回收它以减少内存占用
                    // 注意：如果 item.bitmap 是来自系统/preview，不能回收；这里只回收我们生成的中间对象（如果安全）
                    if (scaledBitmap !== item.bitmap && !scaledBitmap.isRecycled) {
                        // scaledBitmap.recycle() // 若确认安全，可开启
                    }
                }
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (t: Throwable) {
                Log.w(TAG, "workerLoop caught: ${t.message}")
            }
        }
    }

    /**
     * 下采样并可旋转（目前 rotationDeg 固定 0）
     */
    private fun scaleAndRotateToTarget(src: Bitmap, tgtW: Int, tgtH: Int, rotationDeg: Int): Bitmap {
        // 如果已是目标大小且不旋转，直接返回 src
        if (rotationDeg == 0 && src.width == tgtW && src.height == tgtH) return src

        val matrix = Matrix()
        if (rotationDeg % 360 != 0) {
            matrix.postRotate(rotationDeg.toFloat())
        }

        val scaleX = tgtW.toFloat() / src.width.toFloat()
        val scaleY = tgtH.toFloat() / src.height.toFloat()
        matrix.postScale(scaleX, scaleY)

        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    /**
     * 内部解析方法（用于异步回调）
     */
    private fun parsePoseResultInternal(result: PoseLandmarkerResult): List<Pair<Float, Float>> {
        return try {
            val landmarksPerPose = result.landmarks()
            val firstPose = landmarksPerPose?.firstOrNull()
            if (firstPose == null) {
                emptyList()
            } else {
                val list = ArrayList<Pair<Float, Float>>(firstPose.size)
                for (landmark in firstPose) {
                    try {
                        val x = getLandmarkX(landmark)
                        val y = getLandmarkY(landmark)
                        list.add(Pair(x, y))
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed to parse pose landmark: ${t.message}")
                    }
                }
                list
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract pose landmarks: ${t.message}")
            emptyList()
        }
    }

    /**
     * 对外获取最新解析到的关键点（像素/归一化取决于 landmarker 返回）
     */
    fun getLatestLandmarks(): List<Pair<Float, Float>> {
        return latestLandmarks.get() ?: emptyList()
    }

    // 反射访问 landmark.x()/y()，兼容不同版本返回类型（Float/Double）
    private fun getLandmarkX(landmark: Any): Float {
        return try {
            if (xMethod == null) {
                xMethod = landmark.javaClass.getMethod("x")
            }
            val v = xMethod?.invoke(landmark)
            when (v) {
                is Float -> v
                is Double -> v.toFloat()
                else -> (v as? Number)?.toFloat() ?: 0f
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get landmark X: ${e.message}")
            0f
        }
    }

    private fun getLandmarkY(landmark: Any): Float {
        return try {
            if (yMethod == null) {
                yMethod = landmark.javaClass.getMethod("y")
            }
            val v = yMethod?.invoke(landmark)
            when (v) {
                is Float -> v
                is Double -> v.toFloat()
                else -> (v as? Number)?.toFloat() ?: 0f
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get landmark Y: ${e.message}")
            0f
        }
    }

    fun close() {
        running.set(false)
        try {
            worker.shutdownNow()
            worker.awaitTermination(200, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "worker shutdown error: ${t.message}")
        }
        try {
            landmarker?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "landmarker close error: ${t.message}")
        } finally {
            landmarker = null
        }
    }

    // 帧队列项
    private data class FrameItem(val bitmap: Bitmap, val timestampMs: Long)
}