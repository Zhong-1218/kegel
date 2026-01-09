buildscript {
    repositories {
        // 优先使用国内镜像加速下载
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        // 官方仓库作为备份
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        // Android Gradle插件（与Gradle 8.13兼容的版本）
        classpath("com.android.tools.build:gradle:8.4.0")
        // Kotlin Gradle插件（与项目中使用的Kotlin版本匹配）
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:1.9.23")
    }
}

allprojects {
    repositories {
        // 阿里云镜像（优先）
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://jitpack.io")}
        // 官方仓库（备份）
        jcenter()
        google()
        mavenCentral()

        // 移除或降低清华镜像优先级（避免超时）
        // maven { url = uri("https://mirrors.tuna.tsinghua.edu.cn/maven/") }
    }
}
// 清理构建目录的任务
tasks.register("clean", Delete::class) {
    delete(rootProject.buildDir)
}

