plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.npuchat"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.npuchat"
        minSdk = 31
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "com.example.npuchat.DeviceTest"
    }

    buildTypes {
        release {
            // 与调试版用同一个签名，两者可以互相覆盖安装，不丢数据
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // LiteRT 从 nativeLibraryDir 目录里找 NPU 库，所以安装时必须把 .so 解压出来
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    // 这两个版本是配套的：LiteRT-LM 0.21.0 基于 LiteRT 2.5.0 构建，升级时要一起换
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-mediatek:2.5.0")
    implementation("androidx.core:core:1.13.1") // FileProvider，拍照时把文件交给相机
    implementation("androidx.drawerlayout:drawerlayout:1.2.0") // 左侧的历史对话
    testImplementation("junit:junit:4.13.2")
}
