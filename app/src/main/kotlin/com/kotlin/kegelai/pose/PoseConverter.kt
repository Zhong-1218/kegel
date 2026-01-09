package com.kotlin.kegelai.pose

import com.kotlin.kegelai.kegelai.Landmark3D
import kotlin.math.*

/**
 * PoseConverter (Coordinate System Fixed)
 *
 * 核心修复：
 * 1. 【坐标系修正】：MainActivity 已经将 Y 轴转为向上 (Y-Up)，此处不应再取反。
 * toModelVec 改为 (x, y, -z)。保留 Z 反转是因为 MP Z是指向屏幕内，Filament Z是指向屏幕外。
 * 2. 【堆叠修复】：使用局部投影法 (InvParent * Child) 计算子骨骼旋转。
 * 3. 【视角】：Hips 叠加 45 度 Y 轴旋转。
 */
object PoseConverter {

    // 关键点索引
    private const val LEFT_SHOULDER = 11
    private const val RIGHT_SHOULDER = 12
    private const val LEFT_ELBOW = 13
    private const val RIGHT_ELBOW = 14
    private const val LEFT_WRIST = 15
    private const val RIGHT_WRIST = 16
    private const val LEFT_HIP = 23
    private const val RIGHT_HIP = 24
    private const val LEFT_KNEE = 25
    private const val RIGHT_KNEE = 26
    private const val LEFT_ANKLE = 27
    private const val RIGHT_ANKLE = 28

    fun convertLandmarksToBoneRotations(landmarks: List<Landmark3D>): Map<String, FloatArray> {
        val rotations = mutableMapOf<String, FloatArray>()
        if (landmarks.size < 33) return rotations

        // 1. 转换坐标系 (Filament Space)
        val modelPoints = landmarks.map { toModelVec(it) }

        // 2. 构建身体坐标系 & 计算 Hips 姿态 (qBody)
        val bodyBasis = calculateBodyBasis(modelPoints)
        val qBody = basisToQuaternion(bodyBasis)

        // 3. 视角修正 (qView) -> 45度
        val viewRad = Math.toRadians(45.0)
        val s = sin(viewRad / 2.0).toFloat()
        val c = cos(viewRad / 2.0).toFloat()
        val qView = floatArrayOf(0f, s, 0f, c) // 绕 Y 轴

        // 4. Hips 最终输出
        rotations["mixamorig:Hips"] = multiplyQuaternions(qView, qBody)

        // 5. 脊柱保持 Identity
        val identity = floatArrayOf(0f, 0f, 0f, 1f)
        rotations["mixamorig:Spine"] = identity
        rotations["mixamorig:Spine1"] = identity
        rotations["mixamorig:Spine2"] = identity
        rotations["mixamorig:Neck"] = identity
        rotations["mixamorig:Head"] = identity
        rotations["mixamorig:LeftShoulder"] = identity
        rotations["mixamorig:RightShoulder"] = identity

        // 6. 四肢计算
        val invBody = inverseQuaternion(qBody)

        val defLeg = floatArrayOf(0f, -1f, 0f)
        val defArmL = floatArrayOf(-1f, 0f, 0f) // 修正：T-Pose 左臂通常向左 (-x)
        val defArmR = floatArrayOf(1f, 0f, 0f)  // 修正：T-Pose 右臂通常向右 (+x)

        // --- 腿部 ---
        val vLeftUpLeg = getVector(modelPoints[LEFT_HIP], modelPoints[LEFT_KNEE])
        rotations["mixamorig:LeftUpLeg"] = solveLocalRotation(invBody, vLeftUpLeg, defLeg)

        val vRightUpLeg = getVector(modelPoints[RIGHT_HIP], modelPoints[RIGHT_KNEE])
        rotations["mixamorig:RightUpLeg"] = solveLocalRotation(invBody, vRightUpLeg, defLeg)

        val vLeftLeg = getVector(modelPoints[LEFT_KNEE], modelPoints[LEFT_ANKLE])
        rotations["mixamorig:LeftLeg"] = solveLocalRotation(invBody, vLeftLeg, defLeg)

        val vRightLeg = getVector(modelPoints[RIGHT_KNEE], modelPoints[RIGHT_ANKLE])
        rotations["mixamorig:RightLeg"] = solveLocalRotation(invBody, vRightLeg, defLeg)

        // --- 手臂 ---
        val vLeftArm = getVector(modelPoints[LEFT_SHOULDER], modelPoints[LEFT_ELBOW])
        rotations["mixamorig:LeftArm"] = solveLocalRotation(invBody, vLeftArm, defArmL)

        val vLeftForeArm = getVector(modelPoints[LEFT_ELBOW], modelPoints[LEFT_WRIST])
        rotations["mixamorig:LeftForeArm"] = solveLocalRotation(invBody, vLeftForeArm, defArmL)

        val vRightArm = getVector(modelPoints[RIGHT_SHOULDER], modelPoints[RIGHT_ELBOW])
        rotations["mixamorig:RightArm"] = solveLocalRotation(invBody, vRightArm, defArmR)

        val vRightForeArm = getVector(modelPoints[RIGHT_ELBOW], modelPoints[RIGHT_WRIST])
        rotations["mixamorig:RightForeArm"] = solveLocalRotation(invBody, vRightForeArm, defArmR)

        // 手脚保底
        rotations["mixamorig:LeftHand"] = identity
        rotations["mixamorig:RightHand"] = identity
        rotations["mixamorig:LeftFoot"] = identity
        rotations["mixamorig:RightFoot"] = identity

        return rotations
    }

    private fun solveLocalRotation(invParent: FloatArray, vWorld: FloatArray, vDefault: FloatArray): FloatArray {
        val vLocal = rotateVector(invParent, vWorld)
        return calculateRotation(vDefault, vLocal)
    }

    private data class Basis(val x: FloatArray, val y: FloatArray, val z: FloatArray)

    private fun calculateBodyBasis(points: List<FloatArray>): Basis {
        val leftHip = points[LEFT_HIP]
        val rightHip = points[RIGHT_HIP]
        val leftSh = points[LEFT_SHOULDER]
        val rightSh = points[RIGHT_SHOULDER]

        val hipCenter = midPoint(leftHip, rightHip)
        val shCenter = midPoint(leftSh, rightSh)

        // Y轴 (Up): 屁股 -> 肩膀
        var yAxis = getVector(hipCenter, shCenter)
        yAxis = normalize(yAxis)

        // 临时 X 轴: 右屁股 -> 左屁股
        var tempXAxis = getVector(rightHip, leftHip)
        tempXAxis = normalize(tempXAxis)

        // Z轴 (Forward): X cross Y
        var zAxis = cross(tempXAxis, yAxis)
        zAxis = normalize(zAxis)

        // 修正 X 轴
        val xAxis = cross(yAxis, zAxis)

        return Basis(xAxis, yAxis, zAxis)
    }

    private fun basisToQuaternion(b: Basis): FloatArray {
        return matrixToQuaternion(b.x, b.y, b.z)
    }

    // --- 核心修复：坐标系转换 ---
    private fun toModelVec(lm: Landmark3D): FloatArray {
        // MainActivity 已经处理了 Y (0.5 - lm.y)，所以这里 Y 不需要取反。
        // Z 需要取反 (MP Z-in -> Filament Z-out)。
        return floatArrayOf(lm.x, lm.y, -lm.z)
    }

    private fun midPoint(p1: FloatArray, p2: FloatArray): FloatArray {
        return floatArrayOf((p1[0]+p2[0])/2f, (p1[1]+p2[1])/2f, (p1[2]+p2[2])/2f)
    }

    private fun getVector(from: FloatArray, to: FloatArray): FloatArray {
        return floatArrayOf(to[0] - from[0], to[1] - from[1], to[2] - from[2])
    }

    private fun calculateRotation(vFrom: FloatArray, vTo: FloatArray): FloatArray {
        val a = normalize(vFrom)
        val b = normalize(vTo)
        val d = dot(a, b)

        if (d > 0.99999f) return floatArrayOf(0f, 0f, 0f, 1f)
        if (d < -0.99999f) {
            var axis = cross(floatArrayOf(1f, 0f, 0f), a)
            if (length(axis) < 0.001f) axis = cross(floatArrayOf(0f, 1f, 0f), a)
            axis = normalize(axis)
            return floatArrayOf(axis[0], axis[1], axis[2], 0f)
        }

        val axis = cross(a, b)
        val qAxis = normalize(axis)
        val angle = acos(max(-1f, min(1f, d)))
        val s = sin(angle / 2f)
        val w = cos(angle / 2f)
        return floatArrayOf(qAxis[0]*s, qAxis[1]*s, qAxis[2]*s, w)
    }

    private fun rotateVector(q: FloatArray, v: FloatArray): FloatArray {
        val qx = q[0]; val qy = q[1]; val qz = q[2]; val qw = q[3]
        val vx = v[0]; val vy = v[1]; val vz = v[2]

        val uvx = qy*vz - qz*vy
        val uvy = qz*vx - qx*vz
        val uvz = qx*vy - qy*vx
        val uuvx = qy*uvz - qz*uvy
        val uuvy = qz*uvx - qx*uvz
        val uuvz = qx*uvy - qy*uvx
        val w2 = qw * 2f
        return floatArrayOf(
            vx + w2*uvx + 2f*uuvx,
            vy + w2*uvy + 2f*uuvy,
            vz + w2*uvz + 2f*uuvz
        )
    }

    private fun multiplyQuaternions(q1: FloatArray, q2: FloatArray): FloatArray {
        val x1 = q1[0]; val y1 = q1[1]; val z1 = q1[2]; val w1 = q1[3]
        val x2 = q2[0]; val y2 = q2[1]; val z2 = q2[2]; val w2 = q2[3]
        return floatArrayOf(
            w1*x2 + x1*w2 + y1*z2 - z1*y2,
            w1*y2 - x1*z2 + y1*w2 + z1*x2,
            w1*z2 + x1*y2 - y1*x2 + z1*w2,
            w1*w2 - x1*x2 - y1*y2 - z1*z2
        )
    }

    private fun inverseQuaternion(q: FloatArray): FloatArray {
        return floatArrayOf(-q[0], -q[1], -q[2], q[3])
    }

    private fun matrixToQuaternion(x: FloatArray, y: FloatArray, z: FloatArray): FloatArray {
        val m00 = x[0]; val m01 = y[0]; val m02 = z[0]
        val m10 = x[1]; val m11 = y[1]; val m12 = z[1]
        val m20 = x[2]; val m21 = y[2]; val m22 = z[2]
        val tr = m00 + m11 + m22
        var qx: Float; var qy: Float; var qz: Float; var qw: Float

        if (tr > 0) {
            val S = sqrt(tr + 1.0f) * 2f
            qw = 0.25f * S
            qx = (m21 - m12) / S
            qy = (m02 - m20) / S
            qz = (m10 - m01) / S
        } else if ((m00 > m11) && (m00 > m22)) {
            val S = sqrt(1.0f + m00 - m11 - m22) * 2f
            qw = (m21 - m12) / S
            qx = 0.25f * S
            qy = (m01 + m10) / S
            qz = (m02 + m20) / S
        } else if (m11 > m22) {
            val S = sqrt(1.0f + m11 - m00 - m22) * 2f
            qw = (m02 - m20) / S
            qx = (m01 + m10) / S
            qy = 0.25f * S
            qz = (m12 + m21) / S
        } else {
            val S = sqrt(1.0f + m22 - m00 - m11) * 2f
            qw = (m10 - m01) / S
            qx = (m02 + m20) / S
            qy = (m12 + m21) / S
            qz = 0.25f * S
        }
        return floatArrayOf(qx, qy, qz, qw)
    }

    fun quaternionToMatrix(q: FloatArray): FloatArray {
        val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        return floatArrayOf(
            1 - 2*(yy + zz),  2*(xy + wz),      2*(xz - wy),      0f,
            2*(xy - wz),      1 - 2*(xx + zz),  2*(yz + wx),      0f,
            2*(xz + wy),      2*(yz - wx),      1 - 2*(xx + yy),  0f,
            0f,               0f,               0f,               1f
        )
    }

    private fun cross(a: FloatArray, b: FloatArray): FloatArray {
        return floatArrayOf(
            a[1]*b[2] - a[2]*b[1],
            a[2]*b[0] - a[0]*b[2],
            a[0]*b[1] - a[1]*b[0]
        )
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        return a[0]*b[0] + a[1]*b[1] + a[2]*b[2]
    }

    private fun normalize(v: FloatArray): FloatArray {
        val l = length(v)
        return if (l > 1e-6f) floatArrayOf(v[0]/l, v[1]/l, v[2]/l) else floatArrayOf(0f, 0f, 0f)
    }

    private fun length(v: FloatArray): Float = sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
}