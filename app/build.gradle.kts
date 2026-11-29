import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableLiteRt = providers.gradleProperty("enableLiteRt").orNull == "true"

android {
    namespace = "com.holos.reader"
    compileSdk = if (enableLiteRt) 36 else 35

    defaultConfig {
        applicationId = "com.holos.reader"
        minSdk = 29
        targetSdk = 35
        versionCode = 17
        versionName = "6.0.1"
        testInstrumentationRunner = "com.holos.reader.test.RegressionInstrumentation"
    }

    val keystorePath = System.getenv("KEYSTORE_FILE")
    val hasReleaseKeystore = !keystorePath.isNullOrBlank() && File(keystorePath).exists()
    if (project.hasProperty("requireReleaseSigning") && !hasReleaseKeystore) {
        throw GradleException("requireReleaseSigning is set but KEYSTORE_FILE is missing or unreadable")
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = File(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        create("diagnostic") {
            initWith(getByName("debug"))
            applicationIdSuffix = if (enableLiteRt) ".litertlab.diagnostic" else ".diagnostic"
            versionNameSuffix = "-diagnostic"
            matchingFallbacks += "debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    testBuildType = "diagnostic"

    sourceSets {
        getByName("main").java.srcDir(if (enableLiteRt) "src/liteRt/kotlin" else "src/noLiteRt/kotlin")
        getByName("debug").java.srcDir("src/noDiagnostics/kotlin")
        getByName("release").java.srcDir("src/noDiagnostics/kotlin")
    }

    splits {
        abi {
            isEnable = project.hasProperty("enableAbiSplits")
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    androidResources {
        noCompress += listOf("gz", "onnx")
    }

    packaging { jniLibs.useLegacyPackaging = enableLiteRt }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

dependencies {
    if (enableLiteRt) {
        implementation("com.google.ai.edge.litert:litert:2.3.2")
        implementation("com.google.ai.edge.litert:litert-gpu:2.3.2")
    }
    implementation(project(":holos-onnx"))
    implementation("org.jsoup:jsoup:1.21.2")
    testImplementation("junit:junit:4.13.2")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
