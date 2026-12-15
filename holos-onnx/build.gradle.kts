plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val enableQnn = providers.gradleProperty("enableQnn").orNull == "true"

android {
    namespace = "com.holos.tts.onnx"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    if (enableQnn) {
        // Includes ONNX Runtime QNN EP + transitive com.qualcomm.qti:qnn-runtime (arm64-v8a HTP/GPU/DSP).
        api("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    } else {
        api("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
