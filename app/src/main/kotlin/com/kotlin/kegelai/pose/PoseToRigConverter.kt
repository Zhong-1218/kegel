package com.kotlin.kegelai.pose

import android.util.Log
import com.kotlin.kegelai.kegelai.Landmark3D
import kotlin.math.*

class PoseToRigConverter {
    companion object {
        private const val TAG = "PoseToRigConverter"

        // 骨骼父子关系映射
        data class BoneMapping(
            val boneName: String,
            val startPointIndex: Int,
            val endPointIndex: Int? = null, // 如果没有结束点，使用方向计算
            val parentBone: String? = null,
            val isRoot: Boolean = false
        )

        // MediaPipe 33关键点到Mixamorig骨骼的映射
        val boneMappings = listOf(
            // 核心骨架
            BoneMapping("mixamorig:Hips", -1, null, null, true),

            // 脊柱链
            BoneMapping("mixamorig:Spine", 23, 24, "mixamorig:Hips"), // 使用髋部计算
            BoneMapping("mixamorig:Spine1", 11, 12, "mixamorig:Spine"), // 使用肩部计算
            BoneMapping("mixamorig:Spine2", -1, null, "mixamorig:Spine1"),

            // 头部链
            BoneMapping("mixamorig:Neck", 0, null, "mixamorig:Spine2"), // 鼻子作为方向参考
            BoneMapping("mixamorig:Head", 0, null, "mixamorig:Neck"),

            // 左臂链
            BoneMapping("mixamorig:LeftShoulder", 11, 13, "mixamorig:Spine2"),
            BoneMapping("mixamorig:LeftArm", 11, 13, "mixamorig:LeftShoulder"),
            BoneMapping("mixamorig:LeftForeArm", 13, 15, "mixamorig:LeftArm"),
            BoneMapping("mixamorig:LeftHand", 15, 19, "mixamorig:LeftForeArm"), // 使用手腕到食指

            // 右臂链
            BoneMapping("mixamorig:RightShoulder", 12, 14, "mixamorig:Spine2"),
            BoneMapping("mixamorig:RightArm", 12, 14, "mixamorig:RightShoulder"),
            BoneMapping("mixamorig:RightForeArm", 14, 16, "mixamorig:RightArm"),
            BoneMapping("mixamorig:RightHand", 16, 20, "mixamorig:RightForeArm"),

            // 左腿链
            BoneMapping("mixamorig:LeftUpLeg", 23, 25, "mixamorig:Hips"),
            BoneMapping("mixamorig:LeftLeg", 25, 27, "mixamorig:LeftUpLeg"),
            BoneMapping("mixamorig:LeftFoot", 27, 31, "mixamorig:LeftLeg"), // 脚踝到脚尖

            // 右腿链
            BoneMapping("mixamorig:RightUpLeg", 24, 26, "mixamorig:Hips"),
            BoneMapping("mixamorig:RightLeg", 26, 28, "mixamorig:RightUpLeg"),
            BoneMapping("mixamorig:RightFoot", 28, 32, "mixamorig:RightLeg")
        )

        // 计算两个向量的旋转四元数
        fun calculateRotation(from: FloatArray, to: FloatArray): FloatArray {
            val fromNorm = normalize(from)
            val toNorm = normalize(to)

            val dot = fromNorm[0]*toNorm[0] + fromNorm[1]*toNorm[1] + fromNorm[2]*toNorm[2]

            // 如果向量相同或相反
            if (abs(dot - 1.0f) < 0.000001f) {
                return floatArrayOf(0f, 0f, 0f, 1f) // 无旋转
            }
            if (abs(dot + 1.0f) < 0.000001f) {
                return floatArrayOf(0f, 1f, 0f, 0f) // 绕Y轴旋转180度
            }

            val angle = acos(dot.coerceIn(-1f, 1f))
            val axis = floatArrayOf(
                fromNorm[1]*toNorm[2] - fromNorm[2]*toNorm[1],
                fromNorm[2]*toNorm[0] - fromNorm[0]*toNorm[2],
                fromNorm[0]*toNorm[1] - fromNorm[1]*toNorm[0]
            )

            val axisNorm = normalize(axis)
            val halfAngle = angle / 2.0f
            val sinHalf = sin(halfAngle)

            return floatArrayOf(
                axisNorm[0] * sinHalf,
                axisNorm[1] * sinHalf,
                axisNorm[2] * sinHalf,
                cos(halfAngle)
            )
        }

        private fun normalize(v: FloatArray): FloatArray {
            val length = sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
            return if (length < 0.001f) floatArrayOf(0f, 0f, 0f)
            else floatArrayOf(v[0]/length, v[1]/length, v[2]/length)
        }

        // 四元数转矩阵
        fun quaternionToMatrix(q: FloatArray): FloatArray {
            val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]

            val xx = x * x; val xy = x * y; val xz = x * z; val xw = x * w
            val yy = y * y; val yz = y * z; val yw = y * w
            val zz = z * z; val zw = z * w

            return floatArrayOf(
                1 - 2 * (yy + zz), 2 * (xy - zw), 2 * (xz + yw), 0f,
                2 * (xy + zw), 1 - 2 * (xx + zz), 2 * (yz - xw), 0f,
                2 * (xz - yw), 2 * (yz + xw), 1 - 2 * (xx + yy), 0f,
                0f, 0f, 0f, 1f
            )
        }

        // 计算髋部位置和旋转
        fun calculateHipTransform(
            leftHip: Landmark3D,
            rightHip: Landmark3D,
            leftShoulder: Landmark3D,
            rightShoulder: Landmark3D
        ): Pair<FloatArray, FloatArray> {
            // 计算髋部中心位置
            val hipCenterX = (leftHip.x + rightHip.x) / 2
            val hipCenterY = (leftHip.y + rightHip.y) / 2
            val hipCenterZ = (leftHip.z + rightHip.z) / 2

            // 计算肩部中心
            val shoulderCenterX = (leftShoulder.x + rightShoulder.x) / 2
            val shoulderCenterY = (leftShoulder.y + rightShoulder.y) / 2
            val shoulderCenterZ = (leftShoulder.z + rightShoulder.z) / 2

            // 计算身体朝向（脊柱方向）
            val spineVec = floatArrayOf(
                shoulderCenterX - hipCenterX,
                shoulderCenterY - hipCenterY,
                shoulderCenterZ - hipCenterZ
            )

            // 默认朝向为Y轴向上
            val defaultUp = floatArrayOf(0f, 1f, 0f)

            // 计算旋转
            val rotation = calculateRotation(defaultUp, spineVec)

            // 创建变换矩阵
            val rotationMat = quaternionToMatrix(rotation)

            // 添加平移
            val transform = rotationMat.copyOf()
            transform[12] = hipCenterX
            transform[13] = hipCenterY
            transform[14] = hipCenterZ

            return Pair(transform, rotation)
        }

        // 计算骨骼旋转
        fun calculateBoneRotation(
            startPoint: Landmark3D,
            endPoint: Landmark3D?,
            boneName: String,
            parentRotation: FloatArray? = null
        ): FloatArray {
            val defaultDirections = mapOf(
                // 脊柱方向
                "mixamorig:Spine" to floatArrayOf(0f, 1f, 0f),
                "mixamorig:Spine1" to floatArrayOf(0f, 1f, 0f),
                "mixamorig:Spine2" to floatArrayOf(0f, 1f, 0f),

                // 手臂
                "mixamorig:LeftArm" to floatArrayOf(-1f, 0f, 0f),
                "mixamorig:RightArm" to floatArrayOf(1f, 0f, 0f),
                "mixamorig:LeftForeArm" to floatArrayOf(-1f, 0f, 0f),
                "mixamorig:RightForeArm" to floatArrayOf(1f, 0f, 0f),

                // 腿部
                "mixamorig:LeftUpLeg" to floatArrayOf(0f, -1f, 0f),
                "mixamorig:RightUpLeg" to floatArrayOf(0f, -1f, 0f),
                "mixamorig:LeftLeg" to floatArrayOf(0f, -1f, 0f),
                "mixamorig:RightLeg" to floatArrayOf(0f, -1f, 0f)
            )

            val defaultDir = defaultDirections[boneName] ?: floatArrayOf(0f, 1f, 0f)

            return if (endPoint != null) {
                // 计算从起点到终点的方向向量
                val direction = floatArrayOf(
                    endPoint.x - startPoint.x,
                    endPoint.y - startPoint.y,
                    endPoint.z - startPoint.z
                )

                calculateRotation(defaultDir, direction)
            } else {
                // 如果没有结束点，使用父骨骼的旋转或默认
                parentRotation ?: floatArrayOf(0f, 0f, 0f, 1f)
            }
        }
    }
}