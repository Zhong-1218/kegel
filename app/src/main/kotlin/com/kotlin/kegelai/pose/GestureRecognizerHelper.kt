package com.kotlin.kegelai.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizerResult
import java.lang.reflect.Method
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

/**
 * 性能优化后的 GestureRecognizerHelper
 *
 * 关键点：
 *  - 单线程后台队列（避免 UI/多线程竞争）
 *  - 限制队列大小（防止内存/耗时堆积）
 *  - 对输入做下采样（targetWidth/Height）
 *  - 节流 (minIntervalMs) — 控制识别频率
 *  - GPU delegate（如果可用）
 *
 * 使用：
 *  - build 后调用 setupGestureRecognizer()
 *  - 每帧调用 submitFrame(bitmap, timestampMs)
 *  - 关闭时调用 close()
 */
class GestureRecognizerHelper(
    private val context: Context,
    private val listener: (gestureName: String, landmarks: List<Pair<Float, Float>>) -> Unit
) {
    private val TAG = "GestureRecognizerHelper"

    // MediaPipe 对象
    @Volatile
    private var gestureRecognizer: GestureRecognizer? = null

    // 缓存反射方法以提高性能（landmark.x()/y()）
    private var xMethod: Method? = null
    private var yMethod: Method? = null

    // 最新结果（线程安全）
    private val latestResult = AtomicReference<Pair<String, List<Pair<Float, Float>>>>()

    // 后台处理队列（小）和线程
    private val queue = LinkedBlockingQueue<FrameItem>(2) // small capacity: drop frames if busy
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GestureRecognizerWorker")
    }

    // 节流：最少间隔（ms）—— 可调
    @Volatile
    var minIntervalMs: Long = 40L // 默认 ~25fps => 40ms; 你可以调小到 33L (~30fps) 或调大以降低负载

    // 缩放目标（给模型较小的输入）
    @Volatile
    var targetWidth = 256
    @Volatile
    var targetHeight = 256

    // 是否正在运行
    private val running = AtomicBoolean(false)

    // 用于判断上次处理时间
    @Volatile
    private var lastProcessTimeMs = 0L

    // 是否启用自动旋转修正（如果需要旋转）
    @Volatile
    var autoRotateInput = false // 如果需要顺时针90度修正，可以设置 true 并在 submitFrame 传入角度

    // 可选的轮询调度器（可用于周期性清理/统计），非必须
    private var scheduler: ScheduledExecutorService? = null
    private var scheduledFuture: ScheduledFuture<*>? = null

    init {
        // 启动 worker 循环
        running.set(true)
        worker.execute { workerLoop() }
    }

    /**
     * 初始化并创建 GestureRecognizer（保留可配置）
     */
    @Synchronized
    fun setupGestureRecognizer(modelAssetPath: String = "gesture_recognizer.task") {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAssetPath)
                .setDelegate(com.google.mediapipe.tasks.core.Delegate.GPU) // 推荐 GPU
                .build()

            val options = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(baseOptions)
                .setMinHandDetectionConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setResultListener { result: GestureRecognizerResult, _: MPImage ->
                    try {
                        parseResultAndNotify(result)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Error parsing gesture result: ${e.message}")
                        safeNotify("None", emptyList())
                    }
                }
                .setErrorListener { e ->
                    Log.e(TAG, "GestureRecognizer error: ${e.message}")
                }
                .build()

            gestureRecognizer = GestureRecognizer.createFromOptions(context, options)
            Log.i(TAG, "GestureRecognizer created with GPU acceleration (model=$modelAssetPath)")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to create GestureRecognizer: ${e.message}", e)
            gestureRecognizer = null
            throw e
        }
    }

    /**
     * 向后台提交一帧进行识别（非阻塞）
     * 如果队列已满，会尝试丢弃旧帧，从而保持实时性。
     *
     * @param bitmap 传入的原始 Bitmap（通常是 preview 的 frame）
     * @param timestampMs 用于 LIVE_STREAM 的时间戳（ms）
     * @param rotationDeg 可选旋转角度（0/90/180/270），如果摄像头送来的 bitmap 方向需要修正，传入角度并且设置 autoRotateInput = true
     */
    fun submitFrame(bitmap: Bitmap, timestampMs: Long, rotationDeg: Int = 0) {
        if (!running.get()) return
        // 非阻塞：如果队列满就替换（drop oldest）或直接放弃（此处替换 oldest）
        if (!queue.offer(FrameItem(bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false), timestampMs, rotationDeg))) {
            // 队列满了，尝试移除旧的一帧再加入（保持最新）
            queue.poll()
            queue.offer(FrameItem(bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false), timestampMs, rotationDeg))
        }
    }
    /**
     * 提交一帧给 GestureRecognizer 的便捷方法（非阻塞）
     * 确保该方法签名和 Activity 中的调用保持一致。
     */
    fun recognizeAsync(bitmap: Bitmap, timestampMs: Long) {
        try {
            // 使用 MediaPipe 的 BitmapImageBuilder 将 Bitmap 封装为 MPImage
            val mpImage = BitmapImageBuilder(bitmap).build()
            // gestureRecognizer 由 setupGestureRecognizer 创建（可能为 null）
            gestureRecognizer?.recognizeAsync(mpImage, timestampMs)
        } catch (e: Throwable) {
            Log.w(TAG, "recognizeAsync failed: ${e.message}")
        }
    }

    /**
     * Worker 循环：从队列中取帧，执行缩放/节流/调用 recognizer
     */
    private fun workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted) {
            try {
                val item = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                val now = System.currentTimeMillis()
                val since = now - lastProcessTimeMs
                if (since < minIntervalMs) {
                    // 跳帧：太快了，丢弃此帧（保实时）
                    continue
                }

                // 缩放并（可选）旋转到 target size（在工作线程中做）
                val scaled = try {
                    val bmp = scaleAndRotate(item.bitmap, targetWidth, targetHeight, item.rotationDeg)
                    bmp
                } catch (e: Throwable) {
                    Log.w(TAG, "scaleAndRotate failed: ${e.message}")
                    item.bitmap
                }

                // 构建 MPImage 并调用识别（recognizeAsync 非阻塞）
                try {
                    val mpImage = BitmapImageBuilder(scaled).build()
                    gestureRecognizer?.recognizeAsync(mpImage, item.timestampMs)
                    lastProcessTimeMs = System.currentTimeMillis()
                    // 注意：mpImage 的生命周期受内部管理，尽量不要在这里重复创建过多临时对象
                } catch (e: Throwable) {
                    Log.w(TAG, "recognizeAsync failed in worker: ${e.message}")
                } finally {
                    // 缩放产生的 bitmap 如果不是原始传入的需要回收避免内存泄漏
                    if (scaled !== item.bitmap && !scaled.isRecycled) {
                        // 不立刻 recycle 原始传入的 bitmap（因为 Activity 可能也在用），只 recycle我们生成的中间 scaled 如果 safe
                        // scaled.recycle() // 如果你确定可以回收，可以开启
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
     * 缩放并（可选）旋转 bitmap（在后台线程调用）
     */
    private fun scaleAndRotate(src: Bitmap, tgtW: Int, tgtH: Int, rotationDeg: Int): Bitmap {
        // 如果 src 已经接近目标尺寸且不需要旋转，直接返回 src（避免额外分配）
        if (rotationDeg == 0 && src.width == tgtW && src.height == tgtH) return src

        val matrix = Matrix()
        if (rotationDeg % 360 != 0) {
            matrix.postRotate(rotationDeg.toFloat())
        }
        // 先计算缩放比例（保持纵横比）
        val scaleX = tgtW.toFloat() / src.width.toFloat()
        val scaleY = tgtH.toFloat() / src.height.toFloat()
        matrix.postScale(scaleX, scaleY)

        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    /**
     * 解析 MediaPipe GestureRecognizerResult 并通过 listener 通知上层
     */
    private fun parseResultAndNotify(result: GestureRecognizerResult) {
        try {
            val gesturesPerHand = result.gestures()
            val landmarksPerHand = result.landmarks()

            if (gesturesPerHand.isNullOrEmpty() || landmarksPerHand.isNullOrEmpty()) {
                safeNotify("None", emptyList())
                return
            }

            // 尽量按原逻辑：选最大面积的前方手
            val selectedIndex = if (gesturesPerHand.size == 1 && landmarksPerHand.size == 1) {
                0
            } else {
                selectFrontHand(landmarksPerHand)
            }

            if (selectedIndex >= 0 && selectedIndex < gesturesPerHand.size) {
                val gestureName = getGestureName(gesturesPerHand[selectedIndex])
                val landmarks = extractLandmarks(landmarksPerHand[selectedIndex])
                safeNotify(gestureName, landmarks)
            } else {
                safeNotify("None", emptyList())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse gesture result: ${t.message}")
            safeNotify("None", emptyList())
        }
    }

    // --- 以下与原实现基本一致（selectFrontHand, calculateHandArea, getGestureName, extractLandmarks, reflection helpers） ---

    private fun selectFrontHand(landmarksPerHand: List<List<*>>): Int {
        if (landmarksPerHand.isEmpty()) return -1
        if (landmarksPerHand.size == 1) return 0

        var maxArea = 0f
        var selectedIndex = 0

        for (i in landmarksPerHand.indices) {
            val landmarks = landmarksPerHand[i]
            val area = calculateHandArea(landmarks)
            if (area > maxArea) {
                maxArea = area
                selectedIndex = i
            }
        }
        return selectedIndex
    }

    private fun calculateHandArea(landmarks: List<*>): Float {
        return try {
            var minX = Float.MAX_VALUE
            var maxX = Float.MIN_VALUE
            var minY = Float.MAX_VALUE
            var maxY = Float.MIN_VALUE

            for (landmark in landmarks) {
                val x = getLandmarkX(landmark!!)
                val y = getLandmarkY(landmark)
                minX = minOf(minX, x)
                maxX = maxOf(maxX, x)
                minY = minOf(minY, y)
                maxY = maxOf(maxY, y)
            }
            val width = maxX - minX
            val height = maxY - minY
            width * height
        } catch (e: Exception) {
            Log.w(TAG, "Failed to calculate hand area: ${e.message}")
            0f
        }
    }

    private fun getGestureName(categories: List<com.google.mediapipe.tasks.components.containers.Category>): String {
        return try {
            val category = categories.maxByOrNull { it.score() }
            val name = category?.categoryName()
            val score = category?.score() ?: 0f
            if (!name.isNullOrEmpty() && score > 0.1f) {
                name
            } else {
                "None"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract gesture name: ${t.message}")
            "None"
        }
    }

    private fun extractLandmarks(landmarks: List<*>): List<Pair<Float, Float>> {
        return try {
            val list = ArrayList<Pair<Float, Float>>(landmarks.size)
            for (landmark in landmarks) {
                try {
                    val x = getLandmarkX(landmark!!)
                    val y = getLandmarkY(landmark)
                    list.add(Pair(x, y))
                } catch (t: Throwable) {
                    // skip
                }
            }
            list
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract landmarks: ${t.message}")
            emptyList()
        }
    }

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

    private fun safeNotify(name: String, lms: List<Pair<Float, Float>>) {
        try {
            latestResult.set(Pair(name, lms))
            listener(name, lms)
        } catch (t: Throwable) {
            Log.w(TAG, "Listener callback threw: ${t.message}")
        }
    }

    fun getLatestResult(): Pair<String, List<Pair<Float, Float>>>? = latestResult.get()

    /**
     * 关闭 helper：停止 worker，释放 recognizer
     */
    fun close() {
        running.set(false)
        try {
            worker.shutdownNow()
        } catch (t: Throwable) {
            Log.w(TAG, "worker shutdown error: ${t.message}")
        }
        try {
            gestureRecognizer?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "gestureRecognizer close error: ${t.message}")
        } finally {
            gestureRecognizer = null
        }
    }

    // 帧队列项
    private data class FrameItem(val bitmap: Bitmap, val timestampMs: Long, val rotationDeg: Int)
}
