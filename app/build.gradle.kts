plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 固定签名：CI 上由 workflow 把 keystore 解码到 $RUNNER_TEMP 并通过环境变量传入，
// 本地没有这些变量时自动回退到默认 debug 签名，不会构建失败。
val keystorePath = System.getenv("KEYSTORE_FILE")
val fixedSigningReady = !keystorePath.isNullOrBlank() && file(keystorePath).exists()

android {
    namespace = "com.example.lazycapture"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.lazycapture"
        minSdk = 28
        targetSdk = 34
        versionCode = 11
        versionName = "2.0"
    }

    signingConfigs {
        if (fixedSigningReady) {
            create("fixed") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            if (fixedSigningReady) signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("release") {
            isMinifyEnabled = false
            if (fixedSigningReady) signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
}
