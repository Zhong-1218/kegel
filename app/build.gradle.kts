plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
repositories {
    google()
    mavenCentral()
    flatDir {
        dirs("app/libs") // 如果用本地 .aar
    }
}
android {
    namespace = "com.kotlin.kegelai"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kotlin.kegelai"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            isShrinkResources = false
        }
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // 启用 core library desugaring
        isCoreLibraryDesugaringEnabled = true
    }

    // Kotlin 编译选项（只写一次）
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs = listOf(
            "-opt-in=kotlin.RequiresOptIn",
            "-Xjvm-default=all"
        )
    }

    buildFeatures {
        compose = true
        viewBinding = true
    }

    composeOptions {
        // 请与项目使用的 Compose Compiler 版本匹配
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md"
            )
        }
    }

}

dependencies {
    // libs 目录 aars
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.7.0")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("com.google.android.material:material:1.8.0")
    // Core library desugaring 库（启用后需要 compileOptions.isCoreLibraryDesugaringEnabled = true）
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    implementation("androidx.compose.material:material-icons-extended:1.5.0")
    // 串口库（你原来使用的）
    implementation("com.licheedev:android-serialport:2.1.4")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    // Compose BOM & UI
    implementation(platform("androidx.compose:compose-bom:2024.02.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    // CameraX
    implementation ("androidx.camera:camera-core:1.4.0")
    implementation ("androidx.camera:camera-camera2:1.4.0")
    implementation ("androidx.camera:camera-lifecycle:1.4.0")
    implementation ("androidx.camera:camera-view:1.4.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.herohan:UVCAndroid:1.0.11")

    implementation("com.google.code.gson:gson:2.10.1")
    implementation("io.coil-kt:coil-compose:2.2.2")
    implementation("io.coil-kt:coil-svg:2.2.2")

    // 可选：TextToSpeech 扩展
    implementation("androidx.core:core-splashscreen:1.0.1") // 如果需要 splash 或 TTS 初始化优化
    // Filament & gltfio (版本示例，按需调整)
    implementation(files("libs/filament-android-1.57.1.aar"))
    implementation(files("libs/gltfio-android-1.57.1.aar"))
    implementation(files("libs/filament-utils-android-1.57.1.aar"))
    // 可选：动画和矢量箭头绘制
    implementation("androidx.compose.animation:animation:1.5.1")
    implementation("androidx.compose.foundation:foundation:1.5.1")

}
