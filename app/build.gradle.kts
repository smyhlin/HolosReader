import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

abstract class SyncLicensesToAssetsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceLicensesDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputAssetsDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun sync() {
        fs.sync {
            from(sourceLicensesDir)
            into(outputAssetsDir.dir("licenses"))
        }
    }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableLiteRt = providers.gradleProperty("enableLiteRt").orNull == "true"
val enableQnn = providers.gradleProperty("enableQnn").orNull == "true"

providers.gradleProperty("readerUnitTestMaxHeap").orNull?.let { heap ->
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        maxHeapSize = heap
    }
}

android {
    namespace = "com.holos.reader"
    compileSdk = if (enableLiteRt) 36 else 35

    defaultConfig {
        applicationId = "com.holos.reader"
        minSdk = 29
        targetSdk = 35
        versionCode = 20
        versionName = "6.2.0"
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
            applicationIdSuffix = when {
                enableLiteRt && enableQnn -> ".accellab.diagnostic"
                enableLiteRt -> ".litertlab.diagnostic"
                enableQnn -> ".qnnlab.diagnostic"
                else -> ".diagnostic"
            }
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
        getByName("main").java.srcDir(if (enableQnn) "src/qnn/kotlin" else "src/noQnn/kotlin")
        getByName("debug").java.srcDir("src/noDiagnostics/kotlin")
        getByName("release").java.srcDir("src/noDiagnostics/kotlin")
    }

    splits {
        abi {
            isEnable = project.hasProperty("enableAbiSplits") || enableQnn
            reset()
            if (enableQnn) {
                include("arm64-v8a")
                isUniversalApk = false
            } else {
                include("arm64-v8a", "armeabi-v7a", "x86_64")
                isUniversalApk = true
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    androidResources {
        noCompress += listOf("gz", "onnx")
    }

    // Legacy packaging extracts .so files to nativeLibraryDir, required for LiteRT OpenCL and QNN HTP Skel loading.
    packaging { jniLibs.useLegacyPackaging = enableLiteRt || enableQnn }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

androidComponents {
    onVariants { variant ->
        val taskName = "sync${variant.name.replaceFirstChar { it.uppercase() }}LicenseAssets"
        val syncTask = tasks.register<SyncLicensesToAssetsTask>(taskName) {
            sourceLicensesDir.set(rootProject.layout.projectDirectory.dir("licenses"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncTask,
            SyncLicensesToAssetsTask::outputAssetsDir,
        )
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
