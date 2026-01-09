package com.kotlin.kegelai.ui

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceView
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.google.android.filament.*
import com.google.android.filament.utils.KTX1Loader
import com.google.android.filament.utils.ModelViewer
import com.kotlin.kegelai.kegelai.Landmark3D
import com.kotlin.kegelai.pose.PoseConverter
import java.nio.ByteBuffer
import kotlin.math.*
import kotlin.math.sqrt
import com.google.android.filament.gltfio.Animator
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.Filament

class CoachGlbView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs), Choreographer.FrameCallback {
    private val TAG = "CoachGlbView"
    private val surfaceView = SurfaceView(context)
    private var modelViewer: ModelViewer? = null
    private var started = false
    private var modelLoaded = false
    // Bone mappings
    private val boneNameToEntity = mutableMapOf<String, Int>()
    private val boneNameToTransform = mutableMapOf<String, Int>()
    private val initialTransforms = mutableMapOf<String, FloatArray>()
    // 相机参数 - 更合理的默认值
    private var cameraEyeX = 0.0
    private var cameraEyeY = 2.0
    private var cameraEyeZ = 5.0  // 从前方观察
    private var cameraCenterX = 0.0
    private var cameraCenterY = 1.0
    private var cameraCenterZ = 0.0
    private var cameraUpX = 0.0
    private var cameraUpY = 1.0
    private var cameraUpZ = 0.0
    // Animator 验证开关与计时
    private var animatorTestEnabled = true            // true 表示启用 Animator 验证路径
    private var animatorStartTimeNs: Long = 0L        // 验证用的起始时间（在 GLB 加载后设置）
    private var gltfAnimator: Animator? = null         // Animator cache (反射得到的 Animator 实例或 null)

    init {
        Filament.init()
        try {
            System.loadLibrary("filament-jni")
            System.loadLibrary("filament-utils-jni")
            System.loadLibrary("gltfio-jni")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load Filament native libs", t)
        }
        setBackgroundColor(Color.TRANSPARENT)
        surfaceView.setBackgroundColor(Color.TRANSPARENT)
        surfaceView.setZOrderOnTop(true)
        surfaceView.holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                viewTreeObserver.removeOnGlobalLayoutListener(this)
                ensureModelViewerInitialized()
            }
        })

    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateCamera()
    }
    private fun fixModelRootOrientation() {
        val viewer = modelViewer ?: return
        val engine = viewer.engine
        val tm = engine.transformManager
        val asset = viewer.asset ?: return
        val root = asset.root
        if (!tm.hasComponent(root)) return
        val inst = tm.getInstance(root)
        val mat = FloatArray(16)
        tm.getTransform(inst, mat)
        // ✅ +90° X（关键）
        val rad = (90f * Math.PI / 180f).toFloat()
        val cos = cos(rad)
        val sin = sin(rad)
        val rotX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, cos, -sin, 0f,
            0f, sin, cos, 0f,
            0f, 0f, 0f, 1f
        )
        val out = FloatArray(16)
        for (r in 0..3) {
            for (c in 0..3) {
                out[r * 4 + c] =
                    rotX[r * 4 + 0] * mat[0 * 4 + c] +
                            rotX[r * 4 + 1] * mat[1 * 4 + c] +
                            rotX[r * 4 + 2] * mat[2 * 4 + c] +
                            rotX[r * 4 + 3] * mat[3 * 4 + c]
            }
        }
        tm.setTransform(inst, out)
        Log.i(TAG, "Model root orientation fixed (+90° X)")
    }
    private fun logSkinInfo() {
        val viewer = modelViewer ?: return
        val asset = try { viewer.asset } catch (_: Throwable) { null } ?: return
        val cls = asset.javaClass
        try {
            // 常见方法名尝试
            val skinMethods = listOf("getSkinCount","getSkins","getSkinEntities","getSkinJoints","getSkin")
            for (name in skinMethods) {
                try {
                    val m = cls.methods.firstOrNull { it.name == name }
                    if (m != null) {
                        val res = m.invoke(asset)
                        Log.i(TAG, "Asset.$name() -> $res")
                    }
                } catch (t: Throwable) { /* ignore per-method */ }
            }
            // 试探 getEntities / getEntitiesByName 已有，可打印 renderable entities
            try {
                val rendables = cls.methods.firstOrNull { it.name == "getRenderableEntities" }?.invoke(asset)
                Log.i(TAG, "Asset.getRenderableEntities() -> $rendables")
            } catch (_: Throwable) {}
        } catch (t: Throwable) {
            Log.w(TAG, "logSkinInfo failed: ${t.message}")
        }
    }

    private fun ensureModelViewerInitialized() {
        if (modelViewer != null) return
        try {
            modelViewer = ModelViewer(surfaceView)
            loadIBLAndSkybox()
            loadGLBModel("T-Pose.glb")
            // 重要：先让Filament自动居中缩放模型
            modelViewer!!.transformToUnitCube()
            fixModelRootOrientation()
            discoverBonesNodeBased()
            // 调试：打印所有骨骼的位置
            logAllBonePositions()
            // 手动调整模型位置（如果仍然太远）
            manuallyCenterModel()
            // 设置相机
            setDefaultCamera()
            logAssetAnimationInfo()
            logSkinInfo()
            // 在 ensureModelViewerInitialized() 的合适位置（加载模型之后）替换为：
            val assetForCheck = try { modelViewer?.asset } catch (_: Throwable) { null }
            if (assetForCheck == null) {
                Log.w(TAG, "AnimatorCheck: asset is null")
            } else {
                // 反射尝试获取 animator 对象
                val animObj = try {
                    val m = assetForCheck.javaClass.methods.firstOrNull { it.name == "getAnimator" && it.parameterTypes.isEmpty() }
                    m?.invoke(assetForCheck)
                } catch (t: Throwable) {
                    Log.w(TAG, "AnimatorCheck: getAnimator invoke failed: ${t.message}")
                    null
                }

                // 如果没有直接方法，再尝试 field
                val animObj2 = animObj ?: try {
                    val f = assetForCheck.javaClass.declaredFields.firstOrNull { it.name == "animator" }
                    f?.apply { isAccessible = true }?.get(assetForCheck)
                } catch (t: Throwable) {
                    null
                }

                Log.d("AnimatorCheck", "animator = $animObj2")

                // 尝试获取 animation count（优先从 animator 再从 asset）
                val animCount = try {
                    val fromAnim = animObj2?.javaClass?.methods?.firstOrNull { it.name == "getAnimationCount" && it.parameterTypes.isEmpty() }?.let {
                        (it.invoke(animObj2) as? Number)?.toInt()
                    }
                    fromAnim ?: assetForCheck.javaClass.methods.firstOrNull { it.name == "getAnimationCount" && it.parameterTypes.isEmpty() }?.let {
                        (it.invoke(assetForCheck) as? Number)?.toInt()
                    } ?: 0
                } catch (t: Throwable) {
                    Log.w(TAG, "AnimatorCheck getAnimationCount failed: ${t.message}")
                    0
                }

                Log.d("AnimatorCheck", "animationCount = $animCount")
            }
            Log.d(TAG, "ModelViewer initialized successfully")
        } catch (t: Throwable) {
            Log.e(TAG, "ModelViewer init failed: ${t.message}", t)
        }
    }

    private fun loadIBLAndSkybox() {
        val engine = modelViewer!!.engine
        try {
            context.assets.open("venetian_crossroads_2k_ibl.ktx").use { iblStream ->
                val iblBytes = iblStream.readBytes()
                val ibl = KTX1Loader.createIndirectLight(engine, ByteBuffer.wrap(iblBytes))
                ibl.intensity = 20000f
                modelViewer!!.scene.setIndirectLight(ibl)
            }
            Log.i(TAG, "IBL applied")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load IBL: ${e.message}")
            val sunlight = EntityManager.get().create()
            LightManager.Builder(LightManager.Type.SUN)
                .color(1.0f, 1.0f, 1.0f)
                .intensity(50000.0f)
                .direction(0.0f, -1.0f, -1.0f)
                .build(engine, sunlight)
            modelViewer!!.scene.addEntity(sunlight)
            Log.i(TAG, "Using simple sunlight")
        }
        try {
            context.assets.open("venetian_crossroads_2k_skybox.ktx").use { skyStream ->
                val skyBytes = skyStream.readBytes()
                val sky = KTX1Loader.createSkybox(engine, ByteBuffer.wrap(skyBytes))
                modelViewer!!.scene.setSkybox(sky)
            }
            Log.i(TAG, "Skybox applied")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load skybox: ${e.message}")
        }
    }
    private fun dumpGlbStructure() {
        val asset = modelViewer?.asset ?: run {
            Log.e(TAG, "dumpGlbStructure: asset is null")
            return
        }
        Log.i(TAG, "========== GLB STRUCTURE DUMP BEGIN ==========")
        // ---------- 1. Nodes ----------
        Log.i(TAG, "---- Nodes (Entities with names) ----")
        val allEntities = asset.entities
        val nameMap = mutableMapOf<Int, String>()
        for (e in allEntities) {
            val name = asset.getName(e)
            if (!name.isNullOrBlank()) {
                nameMap[e] = name
                Log.i(TAG, "Node: entity=$e name=$name")
            }
        }

        // ---------- 2. Skins ----------
        Log.i(TAG, "---- Skins & Joints ----")
        try {
            val skinsField = asset.javaClass.getDeclaredField("mSkins")
            skinsField.isAccessible = true
            val skins = skinsField.get(asset) as? IntArray

            if (skins == null || skins.isEmpty()) {
                Log.w(TAG, "No skins found in this GLB")
            } else {
                skins.forEachIndexed { skinIndex, skinEntity ->
                    Log.i(TAG, "Skin[$skinIndex]: entity=$skinEntity")
                    try {
                        val getJointsMethod =
                            asset.javaClass.getDeclaredMethod(
                                "getSkinJoints",
                                Int::class.java
                            )
                        getJointsMethod.isAccessible = true
                        val joints = getJointsMethod.invoke(asset, skinEntity) as IntArray
                        joints.forEachIndexed { i, joint ->
                            val jointName = asset.getName(joint)
                            Log.i(
                                TAG,
                                "  Joint[$i]: entity=$joint name=${jointName ?: "<?>"}"
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to read joints for skin $skinEntity", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to access skins via reflection", e)
        }
        // ---------- 3. TransformManager ownership ----------
        Log.i(TAG, "---- TransformManager instances ----")
        val tm = modelViewer!!.engine.transformManager
        for ((entity, name) in nameMap) {
            if (tm.hasComponent(entity)) {
                val inst = tm.getInstance(entity)
                Log.i(TAG, "TM: entity=$entity name=$name instance=$inst")
            }
        }

        Log.i(TAG, "========== GLB STRUCTURE DUMP END ==========")
    }

    private fun loadGLBModel(fileName: String) {
        try {
            Log.d(TAG, "Loading GLB model: $fileName")
            val glbBytes = context.assets.open(fileName).use { it.readBytes() }
            modelViewer!!.loadModelGlb(ByteBuffer.wrap(glbBytes))
            modelLoaded = true
            Log.i(TAG, "GLB loaded: $fileName")
            animatorStartTimeNs = System.nanoTime()
            dumpGlbStructure()
            initGltfAnimatorIfNeeded()
        } catch (t: Throwable) {
            Log.e(TAG, "GLB load failed: ${t.message}", t)
        }
    }

    /**
     * 手动居中模型 - 解决模型太远的问题
     */
    private fun manuallyCenterModel() {
        val viewer = modelViewer ?: return
        val engine = viewer.engine
        val tm = engine.transformManager
        // 计算所有骨骼的平均位置
        var totalX = 0f
        var totalY = 0f
        var totalZ = 0f
        var boneCount = 0
        boneNameToTransform.forEach { (boneName, instance) ->
            val transform = FloatArray(16)
            tm.getTransform(instance, transform)
            totalX += transform[12]
            totalY += transform[13]
            totalZ += transform[14]
            boneCount++
        }

        if (boneCount == 0) return
        val centerX = totalX / boneCount
        val centerY = totalY / boneCount
        val centerZ = totalZ / boneCount
        Log.d(TAG, "Model center calculated: ($centerX, $centerY, $centerZ)")
        // 将所有骨骼移动到原点附近
        boneNameToTransform.forEach { (boneName, instance) ->
            val transform = FloatArray(16)
            tm.getTransform(instance, transform)
            // 移动到以原点为中心
            transform[12] -= centerX
            transform[13] -= centerY
            transform[14] -= centerZ
            // 如果模型太大，缩小一点
            val scale = 0.02f  // 调整这个值来缩放模型大小
            transform[0] *= scale
            transform[5] *= scale
            transform[10] *= scale
            tm.setTransform(instance, transform)
            // 更新初始变换
            initialTransforms[boneName] = transform.copyOf()
        }
        Log.i(TAG, "Model manually centered and scaled")
    }

    private fun logAllBonePositions() {
        val viewer = modelViewer ?: return
        val tm = viewer.engine.transformManager
        boneNameToTransform.forEach { (boneName, instance) ->
            val transform = FloatArray(16)
            tm.getTransform(instance, transform)
            Log.d(TAG, "$boneName position: (${transform[12]}, ${transform[13]}, ${transform[14]})")
        }
    }

    private fun setDefaultCamera() {
        // 从 +X 方向看模型（沿 -X 轴预览）
        cameraEyeX = 3.0
        cameraEyeY = 1.5
        cameraEyeZ = 0.0
        cameraCenterX = 0.0
        cameraCenterY = 1.2
        cameraCenterZ = 0.0
        cameraUpX = 0.0
        cameraUpY = 1.0
        cameraUpZ = 0.0
        updateCamera()
        Log.i(TAG, "Camera set to -X view")
    }


    private fun updateCamera() {
        val w = surfaceView.width.takeIf { it > 0 } ?: width.coerceAtLeast(1)
        val h = surfaceView.height.takeIf { it > 0 } ?: height.coerceAtLeast(1)
        val aspect = w.toDouble() / h.toDouble()
        // 设置更大的可视范围
        modelViewer?.camera?.setProjection(45.0, aspect, 0.1, 1000.0, Camera.Fov.VERTICAL)
        modelViewer?.camera?.lookAt(
            cameraEyeX, cameraEyeY, cameraEyeZ,
            cameraCenterX, cameraCenterY, cameraCenterZ,
            cameraUpX, cameraUpY, cameraUpZ
        )

        Log.d(TAG, "Camera updated: w=$w, h=$h, aspect=$aspect, eye=($cameraEyeX,$cameraEyeY,$cameraEyeZ)")
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (modelViewer == null) ensureModelViewerInitialized()
        if (!started) {
            started = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        started = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        try {
            if (visibility == VISIBLE && modelViewer != null) {
                // 在 render 之前尝试 Animator 驱动（如果启用）
                if (animatorTestEnabled) {
                    try {
                        attemptAnimatorVerification()
                    } catch (t: Throwable) {
                        Log.w(TAG, "Animator verification failed: ${t.message}")
                    }
                }
                modelViewer?.render(frameTimeNanos)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Render error: ${e.message}")
        }
        if (started && visibility == VISIBLE) {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    /**
     * 尝试用 Animator 驱动动画（反射调用，兼容不同签名）
     * - 通过 asset.getAnimationCount() 检查是否存在动画
     * - 使用 animator.applyAnimation(index, t) + animator.updateBoneMatrices()
     * - 如果没有 animator 或没有动画，会打印对应日志
     */
    private fun attemptAnimatorVerification() {
        val viewer = modelViewer ?: return
        val asset = try { viewer.asset } catch (_: Throwable) { null } ?: run {
            Log.w(TAG, "attemptAnimatorVerification: asset is null")
            return
        }
        // 1) 尝试通过 asset.getAnimationCount() 判断有无动画
        val animCount = try {
            val m = asset.javaClass.methods.firstOrNull { it.name == "getAnimationCount" && it.parameterTypes.isEmpty() }
            if (m != null) {
                (m.invoke(asset) as? Number)?.toInt() ?: 0
            } else {
                // 某些版本不提供，尝试通过 animator 再查
                val animator = asset.javaClass.methods.firstOrNull { it.name == "getAnimator" }?.invoke(asset)
                animator?.javaClass?.methods?.firstOrNull { it.name == "getAnimationCount" }?.invoke(animator)?.let { (it as? Number)?.toInt() } ?: 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to get animation count: ${t.message}")
            0
        }
        if (animCount <= 0) {
            Log.i(TAG, "Animator check: no animations present (count=$animCount)")
            return
        } else {
            Log.i(TAG, "Animator check: animations present (count=$animCount)")
        }
        // 2) 获取 animator 对象（反射）
        val animator = try {
            val m = asset.javaClass.methods.firstOrNull { it.name == "getAnimator" && it.parameterTypes.isEmpty() }
            m?.invoke(asset)
        } catch (t: Throwable) {
            null
        }
        if (animator == null) {
            Log.w(TAG, "Animator object is null (asset.getAnimator() failed)")
            return
        } else {
            Log.d(TAG, "Animator object: ${animator.javaClass.name}")
        }
        // 3) 获取动画时长（若可用）
        val durationSec = try {
            // common signature: float getAnimationDuration(int)
            val m = animator.javaClass.methods.firstOrNull { it.name == "getAnimationDuration" && it.parameterTypes.size == 1 }
            if (m != null) {
                val res = m.invoke(animator, 0)
                when (res) {
                    is Number -> res.toFloat()
                    else -> 1.0f
                }
            } else {
                // fallback 固定1s
                1.0f
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to get animation duration: ${t.message}")
            1.0f
        }
        // 4) 计算当前时间位置 t（s）
        if (animatorStartTimeNs == 0L) animatorStartTimeNs = System.nanoTime()
        val elapsedSec = (System.nanoTime() - animatorStartTimeNs) / 1_000_000_000f
        val t = if (durationSec > 0f) (elapsedSec % durationSec) else elapsedSec % 1.0f
        // 5) 尝试调用 applyAnimation(int, float) 的多种签名
        var applied = false
        try {
            val cands = animator.javaClass.methods.filter { it.name == "applyAnimation" }
            for (m in cands) {
                val params = m.parameterTypes
                if (params.size == 2) {
                    // (int, float) or (int, double) or (int, long)
                    try {
                        if (params[0] == Int::class.javaPrimitiveType) {
                            if (params[1] == Float::class.javaPrimitiveType) {
                                m.invoke(animator, 0, t)
                                applied = true; break
                            } else if (params[1] == Double::class.javaPrimitiveType) {
                                m.invoke(animator, 0, t.toDouble())
                                applied = true; break
                            } else if (params[1] == Long::class.javaPrimitiveType) {
                                // some variant might expect time in ms or ns; try ms
                                m.invoke(animator, 0, (elapsedSec * 1000).toLong())
                                applied = true; break
                            } else if (params[1] == java.lang.Float::class.java) {
                                m.invoke(animator, 0, java.lang.Float.valueOf(t))
                                applied = true; break
                            }
                        }
                    } catch (_: Throwable) {
                        // try next overload
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "applyAnimation reflection failed: ${t.message}")
        }
        if (!applied) {
            // 另一个常见 API 是 animator.applyAnimation(animIndex, t, weight) etc ——尝试包含 float/double 参数数量为 3 的方法
            try {
                val cands3 = animator.javaClass.methods.filter { it.name == "applyAnimation" && it.parameterTypes.size == 3 }
                for (m in cands3) {
                    try {
                        val params = m.parameterTypes
                        if (params[0] == Int::class.javaPrimitiveType && (params[1] == Float::class.javaPrimitiveType || params[1] == Double::class.javaPrimitiveType)) {
                            // 尝试传 (0, t, 1.0f)
                            if (params[1] == Float::class.javaPrimitiveType && params[2] == Float::class.javaPrimitiveType) {
                                m.invoke(animator, 0, t, 1.0f)
                            } else if (params[1] == Double::class.javaPrimitiveType && params[2] == Double::class.javaPrimitiveType) {
                                m.invoke(animator, 0, t.toDouble(), 1.0)
                            } else {
                                m.invoke(animator, 0, t, 1.0f)
                            }
                            applied = true
                            break
                        }
                    } catch (_: Throwable) { }
                }
            } catch (_: Throwable) {}
        }
        if (!applied) {
            Log.w(TAG, "applyAnimation not invoked (no compatible method found). Animator may be present but cannot be driven reflectively.")
        } else {
            Log.d(TAG, "applyAnimation invoked for t=${"%.4f".format(t)} (durationSec=${"%.4f".format(durationSec)})")
        }
        // 6) 调用 updateBoneMatrices / update / applySkinning 等更新方法
        var updated = false
        val updateNames = listOf("updateBoneMatrices", "updateBoneMatrix", "updateBones", "updateSkeleton", "update", "apply", "applySkinning")
        for (name in updateNames) {
            try {
                val m = animator.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
                if (m != null) {
                    m.invoke(animator)
                    updated = true
                    Log.d(TAG, "Animator: called $name()")
                    break
                }
                // try method with asset parameter: apply(asset)
                val m2 = animator.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == 1 && it.parameterTypes[0].isAssignableFrom(asset.javaClass) }
                if (m2 != null) {
                    m2.invoke(animator, asset)
                    updated = true
                    Log.d(TAG, "Animator: called $name(asset)")
                    break
                }
            } catch (_: Throwable) {
                // ignore and keep trying other method names
            }
        }

        if (!updated) {
            Log.w(TAG, "Animator update method not found/called; skinning might not be updated.")
        } else {
            // 成功调用后，骨骼矩阵应该在下一帧被用于渲染：可通过打印一个骨骼位置来感知改变
            try {
                val tm = viewer.engine.transformManager
                val inst = boneNameToTransform["mixamorig:Hips"]
                if (inst != null) {
                    val mat = FloatArray(16)
                    tm.getTransform(inst, mat)
                    Log.i(TAG, "Animator check Hips transform after update: tx=${"%.4f".format(mat[12])} ty=${"%.4f".format(mat[13])} tz=${"%.4f".format(mat[14])}")
                }
            } catch (_: Throwable) {}
        }
    }

    // 在 CoachGlbView 的 loadModelGlb 后或 ensureModelViewerInitialized 完成时调用
    private fun logAssetAnimationInfo() {
        val viewer = modelViewer ?: return
        val asset = viewer.asset ?: run {
            Log.w(TAG, "asset is null")
            return
        }
        try {
            // 通过反射查询可用方法并打印，兼容不同版本的 gltfio/filament 绑定
            val cls = asset.javaClass
            val methods = cls.methods.map { it.name }
            Log.d(TAG, "Asset methods: ${methods.joinToString(",")}")
            // 一些 gltfio 构建里有 getAnimationCount/getAnimationName/getAnimator 方法
            try {
                val getAnimCount = cls.getMethod("getAnimationCount")
                val count = getAnimCount.invoke(asset) as Int
                Log.i(TAG, "asset.getAnimationCount() = $count")
            } catch (_: Throwable) { /* ignore */ }
            try {
                val animatorField = cls.getMethod("getAnimator")
                val animator = animatorField.invoke(asset)
                Log.i(TAG, "asset.getAnimator() -> $animator")
            } catch (_: Throwable) { /* ignore */ }
            try {
                val getAnimations = cls.getMethod("getAnimations")
                val anims = getAnimations.invoke(asset)
                Log.i(TAG, "asset.getAnimations() -> $anims")
            } catch (_: Throwable) { /* ignore */ }

        } catch (e: Throwable) {
            Log.w(TAG, "Reflection check failed: ${e.message}")
        }
    }
    private fun applyBoneRotationsDirectly(rotations: Map<String, FloatArray>) {
        val modelViewer = this.modelViewer ?: return
        val tm = modelViewer.engine.transformManager

        tm.openLocalTransformTransaction()
        rotations.forEach { (boneName, q) ->
            val entity = boneNameToEntity[boneName] ?: return@forEach
            val instance = tm.getInstance(entity)
            if (instance == 0) return@forEach

            // 1. 获取模型原始的 Local Transform (为了保留 T-Pose 下的位移/长度)
            val localTransform = FloatArray(16)
            tm.getTransform(instance, localTransform)

            // 2. 将 PoseConverter 的四元数转为旋转矩阵 (3x3部分)
            val rotMat = PoseConverter.quaternionToMatrix(q)

            // 3. 组合新矩阵：保留 [12,13,14] 的位移，替换旋转部分
            val finalMat = FloatArray(16)
            // 复制旋转
            for (i in 0..10) finalMat[i] = rotMat[i]
            // 恢复位移 (重要：Mixamo 骨骼靠位移维持肢体长度)
            finalMat[12] = localTransform[12]
            finalMat[13] = localTransform[13]
            finalMat[14] = localTransform[14]
            finalMat[15] = 1.0f

            tm.setTransform(instance, finalMat)
        }
        tm.commitLocalTransformTransaction()
        // 强制通知 Animator 更新，否则模型可能“由于没有内置动画播放”而不刷新顶点
        modelViewer.animator?.updateBoneMatrices()
    }
    private fun initGltfAnimatorIfNeeded() {
        val viewer = modelViewer ?: return
        val assetAny = try { viewer.asset } catch (_: Throwable) { null } ?: return

        if (gltfAnimator != null) return

        // 1) 优先尝试 asset.getAnimator()（反射）
        try {
            val getAnimMethod = assetAny.javaClass.methods.firstOrNull {
                it.name == "getAnimator" && it.parameterTypes.isEmpty()
            }
            if (getAnimMethod != null) {
                val animObj = try { getAnimMethod.invoke(assetAny) } catch (t: Throwable) { null }
                if (animObj is Animator) {
                    gltfAnimator = animObj
                    Log.i(TAG, "initGltfAnimatorIfNeeded: obtained Animator via asset.getAnimator()")
                    logAnimatorMethods(animObj)
                    return
                } else if (animObj != null) {
                    Log.i(TAG, "initGltfAnimatorIfNeeded: getAnimator() returned ${animObj::class.java.name}")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "initGltfAnimatorIfNeeded: getAnimator() reflection failed: ${t.message}")
        }

        // 2) 尝试 asset 上名为 'animator' 的 field（部分绑定可能暴露）
        try {
            val field = assetAny.javaClass.declaredFields.firstOrNull { it.name == "animator" }
            if (field != null) {
                field.isAccessible = true
                val obj = try { field.get(assetAny) } catch (t: Throwable) { null }
                if (obj is Animator) {
                    gltfAnimator = obj
                    Log.i(TAG, "initGltfAnimatorIfNeeded: obtained Animator via asset.animator field")
                    logAnimatorMethods(obj)
                    return
                } else if (obj != null) {
                    Log.i(TAG, "initGltfAnimatorIfNeeded: animator field returned ${obj::class.java.name}")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "initGltfAnimatorIfNeeded: reading 'animator' field failed: ${t.message}")
        }
        Log.w(TAG, "initGltfAnimatorIfNeeded: no Animator available (will use TransformManager fallback)")
    }

    private fun logAnimatorMethods(animator: Any) {
        try {
            val names = animator.javaClass.methods.map { it.name }.sorted().distinct()
            Log.i(TAG, "Animator methods: ${names.joinToString(",")}")
        } catch (t: Throwable) {
            Log.w(TAG, "logAnimatorMethods failed: ${t.message}")
        }
    }

    /**
     * 临时测试：把 boneName 绕 axis (x,y,z) 旋转 deg 度并立即写入 TransformManager（无 Animator）
     * 使用示例： applyDebugRotation("mixamorig:Hips", floatArrayOf(1f,0f,0f), 30f)
     */
    fun applyDebugRotation(boneName: String, axis: FloatArray, deg: Float) {
        val viewer = modelViewer ?: return
        val tm = viewer.engine.transformManager
        val ent = boneNameToEntity[boneName] ?: run { Log.w(TAG, "Debug rotate: bone not found $boneName"); return }
        val inst = tm.getInstance(ent)
        val src = FloatArray(16)
        try { tm.getTransform(inst, src) } catch (t: Throwable) { Log.w(TAG, "getTransform failed: ${t.message}"); return }
        // build quat from axis-angle
        val rad = deg * Math.PI.toFloat() / 180f
        val s = sin(rad * 0.5f)
        val w = cos(rad * 0.5f)
        val x = axis[0] * s; val y = axis[1] * s; val z = axis[2] * s
        val q = floatArrayOf(w,x,y,z)
        val rotMat = PoseConverter.quaternionToMatrix(q)
        // keep original scale
        val col0Len = sqrt(src[0]*src[0] + src[1]*src[1] + src[2]*src[2]).coerceAtLeast(1e-6f)
        val col1Len = sqrt(src[4]*src[4] + src[5]*src[5] + src[6]*src[6]).coerceAtLeast(1e-6f)
        val col2Len = sqrt(src[8]*src[8] + src[9]*src[9] + src[10]*src[10]).coerceAtLeast(1e-6f)
        val out = FloatArray(16)
        out[0] = rotMat[0]*col0Len; out[1] = rotMat[1]*col0Len; out[2] = rotMat[2]*col0Len; out[3] = 0f
        out[4] = rotMat[4]*col1Len; out[5] = rotMat[5]*col1Len; out[6] = rotMat[6]*col1Len; out[7] = 0f
        out[8] = rotMat[8]*col2Len; out[9] = rotMat[9]*col2Len; out[10] = rotMat[10]*col2Len; out[11] = 0f
        out[12] = src[12]; out[13] = src[13]; out[14] = src[14]; out[15] = 1f
        tm.setTransform(inst, out)
        Log.i(TAG, "Debug rotation applied to $boneName (deg=$deg)")
    }

    fun getModelHipDistance(): Float? {
        try {
            val left = initialTransforms["mixamorig:LeftUpLeg"] ?: return null
            val right = initialTransforms["mixamorig:RightUpLeg"] ?: return null
            val lx = left[12]; val ly = left[13]; val lz = left[14]
            val rx = right[12]; val ry = right[13]; val rz = right[14]
            return sqrt((lx - rx) * (lx - rx) + (ly - ry) * (ly - ry) + (lz - rz) * (lz - rz))
        } catch (e: Throwable) {
            Log.w("CoachGlbView", "getModelHipDistance failed: ${e.message}")
            return null
        }
    }
    fun updatePoseFrom3DLandmarks(landmarks: List<Landmark3D>) {
        if (landmarks.isEmpty() || modelViewer == null || initialTransforms.isEmpty()) {
            Log.w(TAG, "Cannot update pose: landmarks=${landmarks.size}, initialTransforms=${initialTransforms.size}")
            return
        }
        if (visibility != VISIBLE) {
            visibility = VISIBLE
        }
        try {
            val boneRotations = PoseConverter.convertLandmarksToBoneRotations(landmarks)
            Log.d(TAG, "boneRotations size=${boneRotations.size}, hips=${boneRotations["mixamorig:Hips"]?.joinToString(",")}")
            // 优先尝试 animator 路径（更可靠），失败再回退到 transformManager
            applyBoneRotationsDirectly(boneRotations)

        } catch (e: Exception) {
            Log.e(TAG, "Error updating pose: ${e.message}", e)
        }
    }

    fun resetPose() {
        val engine = modelViewer?.engine ?: return
        val tm = engine.transformManager
        initialTransforms.forEach { (boneName, transform) ->
            val instance = boneNameToTransform[boneName]
            if (instance != null) {
                try {
                    tm.setTransform(instance, transform)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to reset bone $boneName: ${e.message}")
                }
            }
        }
        Log.d(TAG, "Pose reset to initial state")
    }

    fun isModelReady(): Boolean {
        return modelViewer != null && modelLoaded && initialTransforms.isNotEmpty()
    }
    // 以下是原有的辅助方法，需要保留
    private fun discoverBonesNodeBased() {
        val viewer = modelViewer ?: run {
            Log.w(TAG, "discoverBonesNodeBased: modelViewer is null")
            return
        }
        val asset = try {
            val a = viewer.asset
            a
        } catch (e: Throwable) {
            Log.w(TAG, "discoverBonesNodeBased: cannot access viewer.asset: ${e.message}")
            null
        } ?: run {
            Log.w(TAG, "discoverBonesNodeBased: asset is null")
            return
        }
        val engine = viewer.engine
        val tm = engine.transformManager
        boneNameToEntity.clear()
        boneNameToTransform.clear()
        initialTransforms.clear()
        val targetBones = listOf(
            "mixamorig:Hips",
            "mixamorig:Spine",
            "mixamorig:Spine1",
            "mixamorig:Spine2",
            "mixamorig:Neck",
            "mixamorig:Head",
            "mixamorig:LeftShoulder",
            "mixamorig:LeftArm",
            "mixamorig:LeftForeArm",
            "mixamorig:LeftHand",
            "mixamorig:RightShoulder",
            "mixamorig:RightArm",
            "mixamorig:RightForeArm",
            "mixamorig:RightHand",
            "mixamorig:LeftUpLeg",
            "mixamorig:LeftLeg",
            "mixamorig:LeftFoot",
            "mixamorig:RightUpLeg",
            "mixamorig:RightLeg",
            "mixamorig:RightFoot"
        )
        Log.d(TAG, "Attempting to map bones by asset name helpers (reflection)")
        for (bone in targetBones) {
            val ent = tryGetEntityForNameFromAsset(asset, bone)
            if (ent != null && ent != 0 && tm.hasComponent(ent)) {
                val instance = tm.getInstance(ent)
                val transform = FloatArray(16)
                tm.getTransform(instance, transform)
                boneNameToEntity[bone] = ent
                boneNameToTransform[bone] = instance
                initialTransforms[bone] = transform.copyOf()
                Log.d(TAG, "Mapped bone via asset helper: $bone -> entity=$ent")
            }
        }
        if (boneNameToEntity.size < 4) {
            Log.d(TAG, "Few bones found via helpers (${boneNameToEntity.size}), trying looser name scan")
            val looseTargets = targetBones.map { it.replace("mixamorig:", "") }
            for (candidate in looseTargets) {
                val variants = listOf(candidate, "mixamorig:$candidate", candidate.lowercase(), candidate.replace("_", ""))
                for (v in variants) {
                    val ent = tryGetEntityForNameFromAsset(asset, v)
                    if (ent != null && ent != 0 && tm.hasComponent(ent)) {
                        if (!boneNameToEntity.containsKey(v)) {
                            val instance = tm.getInstance(ent)
                            val transform = FloatArray(16)
                            tm.getTransform(instance, transform)
                            val canonical = if (v.startsWith("mixamorig:")) v else "mixamorig:$candidate"
                            boneNameToEntity[canonical] = ent
                            boneNameToTransform[canonical] = instance
                            initialTransforms[canonical] = transform.copyOf()
                            Log.d(TAG, "Mapped bone via loose variant: $canonical -> entity=$ent (found as $v)")
                        }
                    }
                }
            }
        }
        Log.i(TAG, "Bone discovery finished. mapped=${boneNameToEntity.size} bones: ${boneNameToEntity.keys}")
    }

    private fun tryGetEntityForNameFromAsset(asset: Any, name: String): Int? {
        try {
            val m1 = asset.javaClass.methods.firstOrNull { it.name == "getFirstEntityByName" && it.parameterTypes.size == 1 }
            if (m1 != null) {
                val ent = m1.invoke(asset, name) as? Int
                if (ent != null && ent != 0) return ent
            }
        } catch (_: Throwable) { }
        try {
            val m2 = asset.javaClass.methods.firstOrNull { it.name == "getEntitiesByName" && it.parameterTypes.size == 1 }
            if (m2 != null) {
                val res = m2.invoke(asset, name)
                if (res is IntArray && res.isNotEmpty()) return res[0]
                if (res is List<*>) {
                    val first = res.firstOrNull()
                    if (first is Int) return first
                }
            }
        } catch (_: Throwable) { }
        try {
            val m3 = asset.javaClass.methods.firstOrNull { it.name == "getEntityByName" && it.parameterTypes.size == 1 }
            if (m3 != null) {
                val ent = m3.invoke(asset, name) as? Int
                if (ent != null && ent != 0) return ent
            }
        } catch (_: Throwable) { }

        return null
    }
}