package com.kotlin.kegelai

import android.R.attr.height
import android.R.attr.width
import android.graphics.*
import android.media.Image
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.kotlin.kegelai.kegelai.Landmark3D
import com.kotlin.kegelai.kegelai.*
import com.kotlin.kegelai.pose.PoseEstimator
import com.kotlin.kegelai.ui.VirtualCoachView
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.*
import com.kotlin.kegelai.ui.CoachGlbView
import com.kotlin.kegelai.kegelai.KegelActionLoader
import com.kotlin.kegelai.kegelai.KegelActionPlayer
import com.kotlin.kegelai.pose.PoseConverter

class MainActivity : AppCompatActivity() {
    private val TAG = "MainActivity"
    private lateinit var previewView: PreviewView
    private lateinit var overlay: SkeletonOverlayView
    private lateinit var poseEstimator: PoseEstimator
    private lateinit var tts: TTSManager
    private lateinit var kegelAction: KegelAction
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var imageW = 0
    @Volatile private var imageH = 0
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val UI_INTERVAL_MS = 66L
    private var actionStartTime = 0L
    private var actionDuration = 0L
    private var lastVoiceTime = 0L
    private val GUIDANCE_COOLDOWN_MS = 2200L
    private lateinit var virtualCoachView: CoachGlbView
    // add near imageW/imageH definitions
    @Volatile private var lastImageRotationDegrees: Int = 0  // 记录最新帧的 rotationDegrees
    // 如果你使用前置摄像头并且 Preview 被镜像，需要设置为 true（我未自动推断）
    private var mirrorPreviewForFrontCamera: Boolean = false

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private val REQUIRED_PERMISSIONS = arrayOf(android.Manifest.permission.CAMERA)
    private fun hasPermission() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private val uiRunnable = object : Runnable {
        override fun run() {
            consumePoseAndRender()
            uiHandler.postDelayed(this, UI_INTERVAL_MS)
        }
    }

    @Volatile private var lastUserNorm: List<Pair<Float, Float>> = emptyList()
    @Volatile private var lastUserTs: Long = 0L
    private val USER_HOLD_MS = 1200L
    @Volatile private var lastAlignedStdNorm: List<Pair<Float, Float>> = emptyList()
    @Volatile private var lastAlignedTs: Long = 0L

    private var actionPlayer: KegelActionPlayer? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.skeletonOverlay)
        virtualCoachView = findViewById(R.id.coachGlbView)
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        poseEstimator = PoseEstimator(this)
        tts = TTSManager(this)
        val loaded = KegelActionLoader.loadFromAssets(this, "action_kegel_follow_33.json")
        if (loaded != null) {
            kegelAction = loaded
            actionDuration = (loaded.duration * 1000.0).toLong().coerceAtLeast(1L)
            Log.d(TAG, "KegelAction loaded from assets: id=${loaded.action_id}, durationMs=$actionDuration")
        } else {
            Log.w(TAG, "Failed to load action_kegel_follow_33.json")
        }

        // 尝试在 model ready 后初始化 player（会轮询直到 model ready 或超时）
        tryInitActionPlayer()
        virtualCoachView.post { virtualCoachView.applyDebugRotation("mixamorig:Hips", floatArrayOf(1f,0f,0f), 30f) }

    }
    // helper: 在 model 准备好后初始化 actionPlayer（非阻塞，安全）
    private fun tryInitActionPlayer(maxAttempts: Int = 50, delayMs: Long = 200L) {
        var attempts = 0
        val checker = object : Runnable {
            override fun run() {
                attempts++
                if (virtualCoachView.isModelReady() && kegelAction != null) {
                    if (actionPlayer == null) {
                        actionPlayer = KegelActionPlayer(virtualCoachView, kegelAction!!)
                        actionPlayer?.play()
                        Log.i(TAG, "KegelActionPlayer created and play() called")
                    }
                    return
                }
                if (attempts < maxAttempts) {
                    uiHandler.postDelayed(this, delayMs)
                } else {
                    Log.w(TAG, "tryInitActionPlayer: model not ready after ${attempts} attempts")
                }
            }
        }
        uiHandler.post(checker)
    }
    private fun fixVirtualCoachPosition() {
        virtualCoachView.post {
            val lp = virtualCoachView.layoutParams as FrameLayout.LayoutParams
            lp.gravity = Gravity.TOP or Gravity.END
            lp.topMargin = dp(12)
            lp.rightMargin = dp(12)
            lp.width = dp(320)  // 固定宽度
            lp.height = dp(180) // 固定高度
            virtualCoachView.layoutParams = lp
            virtualCoachView.translationX = 0f
            virtualCoachView.translationY = 0f
            Log.i("CoachPos", "Coach positioned at top-right with size 180x320dp")
        }
    }

    override fun onResume() {
        super.onResume()
        actionStartTime = System.currentTimeMillis()
        if (!hasPermission()) {
            requestPermissions(REQUIRED_PERMISSIONS, 1001)
            return
        }
        fixVirtualCoachPosition()
        startCameraAndAnalyzer()

        // UI Runnable 可以直接启动，但内部会检查 kegelAction 是否准备好
        uiHandler.post(uiRunnable)
    }


    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(uiRunnable)
        try { cameraProvider?.unbindAll() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        try { poseEstimator.close() } catch (_: Throwable) {}
        try { tts.shutdown() } catch (_: Throwable) {}
        try { cameraExecutor.shutdownNow() } catch (_: Throwable) {}
        actionPlayer?.stop()
    }

    private fun startCameraAndAnalyzer() {
        ProcessCameraProvider.getInstance(this).addListener({
            try {
                cameraProvider = ProcessCameraProvider.getInstance(this).get()
                val selector = chooseBestCameraSelector(cameraProvider!!)
                val rotation = Surface.ROTATION_90

                val preview = Preview.Builder()
                    .setTargetRotation(rotation)
                    .build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

                val analysis = ImageAnalysis.Builder()
                    .setTargetRotation(rotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    try {
                        val bmp = imageProxyToBitmap(imageProxy) ?: run {
                            imageProxy.close()
                            return@setAnalyzer
                        }
                        val rot = imageProxy.imageInfo.rotationDegrees
                        // 记录本帧的旋转角度（UI 线程会读取）
                        lastImageRotationDegrees = rot

                        // 你已有的旋转位图逻辑（保持）
                        val bmpRot = if (rot != 0) rotateBitmap(bmp, rot) else bmp

                        imageW = bmpRot.width
                        imageH = bmpRot.height

                        // 将旋转后的位图送给 poseEstimator（保持）
                        poseEstimator.detect(bmpRot)

                    } catch (t: Throwable) {
                        Log.w(TAG, "Analyzer error: ${t.message}")
                    } finally {
                        imageProxy.close()
                    }
                }


                cameraProvider!!.unbindAll()
                cameraProvider!!.bindToLifecycle(this, selector, preview, analysis)
                // 在 startCameraAndAnalyzer() 的成功分支，bindToLifecycle 之后：
                val isFront = selector == CameraSelector.DEFAULT_FRONT_CAMERA
                mirrorPreviewForFrontCamera = isFront

                previewView.post {
                    previewView.rotation = 0f
                }

                Log.d(TAG, "Camera started successfully")

            } catch (t: Throwable) {
                Log.e(TAG, "startCamera failed", t)
                Toast.makeText(this, "Camera init failed: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun chooseBestCameraSelector(provider: ProcessCameraProvider): CameraSelector {
        val infos = try { provider.availableCameraInfos } catch (_: Throwable) { emptyList() }
        var foundId: String? = null
        for (info in infos) {
            try {
                val camId = Camera2CameraInfo.from(info).cameraId
                val low = camId.lowercase()
                if (low.contains("usb") || low.contains("video") || low.contains("external")) {
                    foundId = camId
                    break
                }
            } catch (_: Throwable) {}
        }
        return if (foundId != null) {
            CameraSelector.Builder().addCameraFilter(object : CameraFilter {
                override fun filter(cameraInfos: MutableList<CameraInfo>): MutableList<CameraInfo> {
                    return cameraInfos.filter {
                        try { Camera2CameraInfo.from(it).cameraId == foundId } catch (_: Throwable) { false }
                    }.toMutableList()
                }
            }).build()
        } else when {
            provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
            provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
            else -> CameraSelector.Builder().build()
        }
    }

    private fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap? {
        val image: Image = imageProxy.image ?: return null
        val yBuffer: ByteBuffer = image.planes[0].buffer
        val uBuffer: ByteBuffer = image.planes[1].buffer
        val vBuffer: ByteBuffer = image.planes[2].buffer

        val ySize = yBuffer.remaining()
        val uSize = uBuffer.remaining()
        val vSize = vBuffer.remaining()

        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuffer.get(nv21, 0, ySize)
        vBuffer.get(nv21, ySize, vSize)
        uBuffer.get(nv21, ySize + vSize, uSize)

        val yuvImage = android.graphics.YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 90, out)
        val bytes = out.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix()
        m.postRotate(degrees.toFloat())
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun mapNormalizedToView(norm: List<Pair<Float, Float>>): List<PointF> {
        val vw = previewView.width
        val vh = previewView.height
        if (vw == 0 || vh == 0 || imageW == 0 || imageH == 0) return emptyList()
        val scale = max(vw.toFloat() / imageW.toFloat(), vh.toFloat() / imageH.toFloat())
        val drawW = imageW * scale
        val drawH = imageH * scale
        val offsetX = (vw - drawW) / 2f
        val offsetY = (vh - drawH) / 2f
        return norm.map { (nx, ny) ->
            val cx = nx.coerceIn(0f, 1f)
            val cy = ny.coerceIn(0f, 1f)
            val px = offsetX + cx * imageW * scale
            val py = offsetY + cy * imageH * scale
            PointF(px, py)
        }
    }

    private fun alignStandardNormalizedToUserNormalized(
        stdNorm: List<Pair<Float, Float>>,
        userNorm: List<Pair<Float, Float>>,
        minAnchors: Int = 4,
        maxAnchors: Int = 8
    ): List<Pair<Float, Float>> {

        data class Anchor(
            val idx: Int,
            val score: Float
        )

        val candidates = mutableListOf<Anchor>()

        val structureWeight = mapOf(
            11 to 1.5f,
            12 to 1.5f,
            23 to 1.5f,
            24 to 1.5f,
            25 to 1.2f,
            26 to 1.2f,
            0 to 1.0f
        )

        for (i in userNorm.indices) {
            if (i !in stdNorm.indices) continue

            val (ux, uy) = userNorm[i]
            val (sx, sy) = stdNorm[i]
            if (!ux.isFinite() || !uy.isFinite() || !sx.isFinite() || !sy.isFinite()) continue

            val visibility = kegelAction.frames.firstOrNull()
                ?.landmarks?.getOrNull(i)?.v ?: 1f

            if (visibility < 0.3f) continue

            val velocity = if (i in lastUserNorm.indices) {
                val (px, py) = lastUserNorm[i]
                hypot((ux - px).toDouble(), (uy - py).toDouble()).toFloat()
            } else 0f

            val baseScore = visibility / (1f + velocity * 10f)
            val weight = structureWeight[i] ?: 0.5f
            val finalScore = baseScore * weight

            candidates.add(Anchor(i, finalScore))
        }

        lastUserNorm = userNorm.map { Pair(it.first, it.second) }

        val anchors = candidates
            .sortedByDescending { it.score }
            .take(maxAnchors)
            .map { it.idx }

        if (anchors.size < minAnchors) {
            return alignWithFixedAnchors(stdNorm, userNorm, listOf(11, 12, 23, 24))
        }

        return alignWithFixedAnchors(stdNorm, userNorm, anchors)
    }

    private fun alignWithFixedAnchors(
        stdNorm: List<Pair<Float, Float>>,
        userNorm: List<Pair<Float, Float>>,
        anchorIndices: List<Int>
    ): List<Pair<Float, Float>> {

        val pairs = anchorIndices.mapNotNull { idx ->
            if (idx in stdNorm.indices && idx in userNorm.indices)
                Pair(stdNorm[idx], userNorm[idx])
            else null
        }

        if (pairs.size < 2) return stdNorm

        var sxSum = 0.0; var sySum = 0.0
        var uxSum = 0.0; var uySum = 0.0
        for ((s, u) in pairs) {
            sxSum += s.first; sySum += s.second
            uxSum += u.first; uySum += u.second
        }

        val n = pairs.size.toDouble()
        val cSx = sxSum / n; val cSy = sySum / n
        val cUx = uxSum / n; val cUy = uySum / n

        var numRe = 0.0; var numIm = 0.0; var denom = 0.0
        for ((s, u) in pairs) {
            val vx = s.first - cSx
            val vy = s.second - cSy
            val ux = u.first - cUx
            val uy = u.second - cUy
            numRe += ux * vx + uy * vy
            numIm += uy * vx - ux * vy
            denom += vx * vx + vy * vy
        }

        if (denom < 1e-6) return stdNorm

        val aRe = (numRe / denom).toFloat()
        val aIm = (numIm / denom).toFloat()

        val ax = aRe * cSx - aIm * cSy
        val ay = aIm * cSx + aRe * cSy
        val tx = (cUx - ax).toFloat()
        val ty = (cUy - ay).toFloat()

        return stdNorm.map { (x, y) ->
            Pair(
                (aRe * x - aIm * y + tx),
                (aIm * x + aRe * y + ty)
            )
        }
    }

    private fun computeSimilarityScorePercent(
        userNorm: List<Pair<Float, Float>>,
        stdAlignedNorm: List<Pair<Float, Float>>,
        anchorIndices: List<Int> = (0 until min(userNorm.size, stdAlignedNorm.size)).toList()
    ): Float {
        val countIndices = mutableListOf<Int>()
        for (i in anchorIndices) {
            if (i in userNorm.indices && i in stdAlignedNorm.indices) {
                val (ux, uy) = userNorm[i]; val (sx, sy) = stdAlignedNorm[i]
                if (ux.isFinite() && uy.isFinite() && sx.isFinite() && sy.isFinite()) countIndices.add(i)
            }
        }
        if (countIndices.isEmpty()) return 0f
        var sumDist = 0.0
        for (i in countIndices) {
            val (ux, uy) = userNorm[i]; val (sx, sy) = stdAlignedNorm[i]
            val dx = ux - sx; val dy = uy - sy
            sumDist += sqrt(dx * dx + dy * dy.toDouble())
        }
        val avgDist = (sumDist / countIndices.size).toFloat()
        val L_SH = 11; val R_SH = 12
        var shoulderDist = 0.2f
        if (L_SH in userNorm.indices && R_SH in userNorm.indices) {
            val (lx, ly) = userNorm[L_SH]; val (rx, ry) = userNorm[R_SH]
            shoulderDist = sqrt((lx - rx).toDouble().pow(2.0) + (ly - ry).toDouble().pow(2.0)).toFloat()
            if (shoulderDist < 1e-4f) shoulderDist = 0.2f
        }
        val tolerance = 0.25f
        val normalizedError = (avgDist / shoulderDist) / tolerance
        val score = (1f - normalizedError).coerceIn(0f, 1f) * 100f
        return score
    }

    private fun PointF.distanceTo(other: PointF): Float =
        hypot(this.x - other.x, this.y - other.y)

    private fun computeActionCompletionScore(userPoints: List<PointF>, stdPoints: List<PointF>): Float {
        if (userPoints.isEmpty() || stdPoints.isEmpty()) return 0f

        val jointWeights = mapOf(
            0 to 1.0f, 11 to 1.6f, 12 to 1.6f, 23 to 1.6f, 24 to 1.6f,
            13 to 1.2f, 14 to 1.2f, 15 to 1.2f, 16 to 1.2f,
            25 to 1.2f, 26 to 1.2f, 27 to 1.1f, 28 to 1.1f
        )

        var weightedError = 0.0
        var totalWeight = 0.0
        val maxIdx = min(userPoints.size, stdPoints.size)
        for (i in 0 until maxIdx) {
            val up = userPoints[i]
            val sp = stdPoints[i]
            if (!up.x.isFinite() || !up.y.isFinite() || !sp.x.isFinite() || !sp.y.isFinite()) continue
            val w = jointWeights[i] ?: 1.0f
            val d = up.distanceTo(sp).toDouble()
            weightedError += d * w
            totalWeight += w
        }
        if (totalWeight <= 0.0) return 0f

        var refScale = 1f
        if (11 in userPoints.indices && 12 in userPoints.indices) {
            val shoulderPx = userPoints[11].distanceTo(userPoints[12])
            if (shoulderPx > 1f) refScale = shoulderPx
        } else if (23 in userPoints.indices && 11 in userPoints.indices) {
            val torsoPx = userPoints[23].distanceTo(userPoints[11])
            if (torsoPx > 1f) refScale = torsoPx
        } else {
            refScale = hypot(width.toDouble(), height.toDouble()).toFloat() * 0.15f
            if (refScale < 1f) refScale = 100f
        }

        val avgError = (weightedError / totalWeight).toFloat()
        val tolerance = 0.30f
        val normalizedError = (avgError / refScale) / tolerance
        val score = ((1f - normalizedError).coerceIn(0f, 1f)) * 100f
        return score
    }

    private fun detectGuidance(userPoints: List<PointF>, stdPointsNoFloat: List<PointF>): Pair<String?, PointF?> {
        if (userPoints.isEmpty() || stdPointsNoFloat.isEmpty()) return Pair(null, null)

        val L_HIP = 23; val R_HIP = 24
        val L_SH = 11; val R_SH = 12
        val L_KNEE = 25; val R_KNEE = 26
        val L_ANKLE = 27; val R_ANKLE = 28

        var refScale = 100f
        if (L_SH in userPoints.indices && R_SH in userPoints.indices) {
            val shoulderPx = userPoints[L_SH].distanceTo(userPoints[R_SH])
            if (shoulderPx > 1f) refScale = shoulderPx
        } else if (L_HIP in userPoints.indices && R_HIP in userPoints.indices) {
            val hipPx = userPoints[L_HIP].distanceTo(userPoints[R_HIP])
            if (hipPx > 1f) refScale = hipPx
        } else {
            refScale = hypot(width.toDouble(), height.toDouble()).toFloat() * 0.12f
        }

        val smallThresh = refScale * 0.04f
        val medThresh = refScale * 0.08f
        val largeThresh = refScale * 0.12f

        if (L_HIP in userPoints.indices && R_HIP in userPoints.indices
            && L_HIP in stdPointsNoFloat.indices && R_HIP in stdPointsNoFloat.indices) {
            val userHipY = (userPoints[L_HIP].y + userPoints[R_HIP].y) / 2f
            val stdHipY = (stdPointsNoFloat[L_HIP].y + stdPointsNoFloat[R_HIP].y) / 2f
            val dy = userHipY - stdHipY
            if (dy > medThresh) {
                val hipCenter = PointF((userPoints[L_HIP].x + userPoints[R_HIP].x) / 2f,
                    (userPoints[L_HIP].y + userPoints[R_HIP].y) / 2f)
                val pos = PointF(hipCenter.x, hipCenter.y - refScale * 0.14f)
                return Pair("臀部往上抬一点", pos)
            }
        }

        if (L_SH in userPoints.indices && R_SH in userPoints.indices
            && L_SH in stdPointsNoFloat.indices && R_SH in stdPointsNoFloat.indices) {
            val userShY = (userPoints[L_SH].y + userPoints[R_SH].y) / 2f
            val stdShY = (stdPointsNoFloat[L_SH].y + stdPointsNoFloat[R_SH].y) / 2f
            val dy = userShY - stdShY
            val shCenter = PointF((userPoints[L_SH].x + userPoints[R_SH].x) / 2f,
                (userPoints[L_SH].y + userPoints[R_SH].y) / 2f)
            if (dy > medThresh) {
                val pos = PointF(shCenter.x, shCenter.y - refScale * 0.14f)
                return Pair("肩膀抬高一点", pos)
            } else if (dy < -largeThresh) {
                val pos = PointF(shCenter.x, shCenter.y - refScale * 0.14f)
                return Pair("放松肩膀，向下沉一点", pos)
            }
        }

        if (L_KNEE in userPoints.indices && R_KNEE in userPoints.indices
            && L_KNEE in stdPointsNoFloat.indices && R_KNEE in stdPointsNoFloat.indices) {
            val userKneeY = (userPoints[L_KNEE].y + userPoints[R_KNEE].y) / 2f
            val stdKneeY = (stdPointsNoFloat[L_KNEE].y + stdPointsNoFloat[R_KNEE].y) / 2f
            val dy = userKneeY - stdKneeY
            val kneeCenter = PointF((userPoints[L_KNEE].x + userPoints[R_KNEE].x) / 2f,
                (userPoints[L_KNEE].y + userPoints[R_KNEE].y) / 2f)
            if (dy < -medThresh) {
                val pos = PointF(kneeCenter.x, kneeCenter.y - refScale * 0.12f)
                return Pair("膝盖稍微弯曲一点", pos)
            } else if (dy > medThresh) {
                val pos = PointF(kneeCenter.x, kneeCenter.y - refScale * 0.12f)
                return Pair("膝盖伸直一点", pos)
            }
        }

        if ((L_ANKLE in userPoints.indices && R_ANKLE in userPoints.indices)
            && (L_ANKLE in stdPointsNoFloat.indices && R_ANKLE in stdPointsNoFloat.indices)) {
            val userAnkleY = (userPoints[L_ANKLE].y + userPoints[R_ANKLE].y) / 2f
            val stdAnkleY = (stdPointsNoFloat[L_ANKLE].y + stdPointsNoFloat[R_ANKLE].y) / 2f
            val dy = userAnkleY - stdAnkleY
            val ankleCenter = PointF((userPoints[L_ANKLE].x + userPoints[R_ANKLE].x) / 2f,
                (userPoints[L_ANKLE].y + userPoints[R_ANKLE].y) / 2f)
            if (dy < -medThresh) {
                val pos = PointF(ankleCenter.x, ankleCenter.y - refScale * 0.10f)
                return Pair("脚尖放平", pos)
            } else if (dy > medThresh) {
                val pos = PointF(ankleCenter.x, ankleCenter.y - refScale * 0.10f)
                return Pair("抬起脚尖一点", pos)
            }
        }

        return Pair(null, null)
    }
    /**
     * 将归一化点 (0..1) 按 rotationDegrees 旋转到与预览一致的方向。
     * rotationDegrees 取值通常是 0 / 90 / 180 / 270（顺时针旋转角度）。
     *
     * 注意：如果你的前置摄像头预览在 UI 上做了水平镜像（很多设备/PreviewView 在 front camera 时会镜像），
     * 则把 mirror = true 传入，函数将再对 x 做 1-x 翻转。
     */
    private fun rotateNormalizedPoints(
        norm: List<Pair<Float, Float>>,
        rotationDegrees: Int,
        mirror: Boolean = false
    ): List<Pair<Float, Float>> {
        if (norm.isEmpty()) return norm
        // normalize degrees into {0,90,180,270}
        val r = ((rotationDegrees % 360) + 360) % 360
        return norm.map { (x, y) ->
            val nx: Float
            val ny: Float
            when (r) {
                0 -> { nx = x; ny = y }
                90 -> { nx = 1f - y; ny = x }     // 90° CW
                180 -> { nx = 1f - x; ny = 1f - y }
                270 -> { nx = y; ny = 1f - x }    // 270° CW (or 90° CCW)
                else -> { nx = x; ny = y }
            }
            if (mirror) Pair(1f - nx, ny) else Pair(nx, ny)
        }
    }

    private fun consumePoseAndRender() {
        val now = System.currentTimeMillis()
        if (!::kegelAction.isInitialized) {
            // 动作数据还没准备好，跳过本帧
            Log.d(TAG, "kegelAction not initialized yet, skipping frame")
            return
        }
        // 1. 获取用户归一化骨架（注意：poseEstimator 返回的 coords 是相对于它接收到的位图）
        //    我们需要把这些归一化点按当前帧的 rotationDegrees 旋转到 preview 的坐标系。
        val rawUserNorm = poseEstimator.getLatestLandmarks() // List<Pair<Float,Float>> in [0..1]
        val rotatedUserNorm = if (rawUserNorm.isNotEmpty()) {
            rotateNormalizedPoints(rawUserNorm, lastImageRotationDegrees, mirrorPreviewForFrontCamera)
        } else emptyList()

        if (rotatedUserNorm.isNotEmpty()) {
            lastUserNorm = rotatedUserNorm
            lastUserTs = now
        }

        val userNorm = if (rotatedUserNorm.isNotEmpty()) {
            rotatedUserNorm
        } else if (now - lastUserTs <= USER_HOLD_MS) {
            lastUserNorm
        } else {
            emptyList()
        }

        // 2. 获取当前标准动作帧（3D关键点）
        val elapsedMs = if (actionDuration > 0) {
            (now - actionStartTime) % actionDuration
        } else 0L
        val frame = ShadowSkeletonGenerator.getFrameAtTime(kegelAction, elapsedMs)

        // 3. 直接把 JSON 帧中的原始数值读出来（保留 JSON 原始值）
        val rawJsonLandmarks = if (frame.landmarks.isNotEmpty()) {
            frame.landmarks.map { landmark ->
                Landmark3D(landmark.x, landmark.y, landmark.z, landmark.v)
            }
        } else emptyList()

        // 4. 安全估算 scale
        var scale = 2.0f
        try {
            val LEFT_HIP = 23
            val RIGHT_HIP = 24
            if (rawJsonLandmarks.size > RIGHT_HIP && virtualCoachView.isModelReady()) {
                val jL = rawJsonLandmarks[LEFT_HIP]
                val jR = rawJsonLandmarks[RIGHT_HIP]

                val dx = jL.x - jR.x
                val dy = jL.y - jR.y
                val dz = jL.z - jR.z

                // jsonHipDist 至少 1e-6f 避免除零
                val jsonHipDist = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-6f)

                // modelHipDist 至少 1e-6f 避免除零
                val modelHipDist = virtualCoachView.getModelHipDistance()?.coerceAtLeast(1e-6f) ?: 2.5f

                scale = modelHipDist / jsonHipDist
            } else {
                scale = 2.5f
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Scale estimate failed: ${e.message}")
            scale = 2.5f
        }

        // 5. 映射到模型坐标系
        val modelSpaceLandmarks = rawJsonLandmarks.map { lm ->
            Landmark3D(
                x = (lm.x - 0.5f) * scale,
                y = (0.5f - lm.y) * scale,
                z = lm.z * scale,
                v = lm.v
            )
        }

        val stdNorm = frame.landmarks.map { Pair(it.x, it.y) }

        // 6. 更新虚拟教练姿势
        if (modelSpaceLandmarks.isNotEmpty() && virtualCoachView.isModelReady()) {
            virtualCoachView.visibility = android.view.View.VISIBLE
            Log.d(TAG, "Coach pose updated with ${modelSpaceLandmarks.size} landmarks at ${elapsedMs}ms (scale=${"%.3f".format(scale)})")
        } else {
            virtualCoachView.resetPose()
            Log.d(TAG, "No JSON landmarks, coach reset to T-Pose")
        }

        // 7. 对齐标准骨架到用户骨架
        val alignedStdNorm = if (stdNorm.isNotEmpty()) {
            try {
                val aligned = alignStandardNormalizedToUserNormalized(stdNorm, userNorm)
                lastAlignedStdNorm = aligned
                lastAlignedTs = now
                aligned
            } catch (e: Throwable) {
                Log.w(TAG, "align error: ${e.message}")
                if (lastAlignedStdNorm.isNotEmpty() && now - lastAlignedTs <= USER_HOLD_MS) lastAlignedStdNorm else stdNorm
            }
        } else {
            if (lastAlignedStdNorm.isNotEmpty() && now - lastAlignedTs <= USER_HOLD_MS) lastAlignedStdNorm else emptyList()
        }

        // 8. 映射到 View 坐标
        val userPoints = mapNormalizedToView(userNorm)
        val stdPointsNoFloat = if (alignedStdNorm.isNotEmpty()) mapNormalizedToView(alignedStdNorm) else emptyList()

        // 9. 计算分数
        val completionScore = if (userPoints.isNotEmpty() && stdPointsNoFloat.isNotEmpty()) {
            computeActionCompletionScore(userPoints, stdPointsNoFloat)
        } else 0f
        val similarityScore = if (alignedStdNorm.isNotEmpty()) {
            computeSimilarityScorePercent(userNorm, alignedStdNorm)
        } else 0f

        // 10. Guidance 检测
        val (guideText, guidePos) = detectGuidance(userPoints, stdPointsNoFloat)
        if (guideText != null && now - lastVoiceTime >= GUIDANCE_COOLDOWN_MS) {
            tts.speak(guideText)
            lastVoiceTime = now
        }
        overlay.setGuidance(guideText, guidePos)

        // 11. 标准骨架渲染浮动
        val floatOffsetPx = overlay.height * 0.20f
        val standardPointsForRender = stdPointsNoFloat.map { PointF(it.x, it.y - floatOffsetPx) }

        // 12. 更新 Overlay
        overlay.userLandmarks = userPoints
        overlay.standardLandmarks = standardPointsForRender
        overlay.similarityScore = similarityScore
        overlay.completionScore = completionScore
        overlay.postInvalidateOnAnimation()

        // 13. 每 5 秒打印一次调试信息
        if (now % 5000 < UI_INTERVAL_MS) {
            if (userPoints.isNotEmpty() && stdPointsNoFloat.isNotEmpty()) {
                Log.i(TAG, "Frame time: ${elapsedMs}ms, Completion: ${"%.1f".format(completionScore)}%, Similarity: ${"%.1f".format(similarityScore)}%")
            }
        }
    }
}