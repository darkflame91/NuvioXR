import java.net.URI
import java.security.MessageDigest

// NuvioXR runtime: OpenXR session, rendering and input for the xr flavor of the app. Only the xr flavor depends on this
// module (app/xr.gradle: xrImplementation project(":xr-runtime")).
plugins {
    // No version here: AGP is already on the build classpath through the app module (same as :ffmpeg-decoder-downmix).
    id("com.android.library")
    alias(libs.plugins.kotlin.android)
}

// Khronos OpenXR loader for Android (Apache-2.0). Ships libopenxr_loader.so for arm64-v8a, armeabi-v7a, x86 and
// x86_64, the OpenXR headers via prefab, and the global manifest entries (OPENXR permissions + broker <queries>).
val openXrLoaderVersion = "1.1.65"

// LiteRT runs the depth model on the graphics chip. The notices of the parts inside it go into the APK (assets/litert/,
// named in xr-licenses/NOTICE-NUVIOXR.md), taken from the library itself.
val liteRtVersion = "2.5.0"
val liteRtAar by configurations.creating { isTransitive = false }

abstract class LiteRtNoticeTask : DefaultTask() {
    @get:InputFiles abstract val aar: ConfigurableFileCollection
    @get:OutputDirectory abstract val assets: DirectoryProperty
    @get:Inject abstract val archives: ArchiveOperations
    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun extract() {
        files.delete { delete(assets.dir("litert")) }  // read-only in the AAR: an earlier copy can't be replaced
        files.sync {
            from(archives.zipTree(aar.singleFile)) {
                include("THIRD_PARTY_NOTICE.txt")
                filePermissions { unix("rw-r--r--") }
            }
            into(assets.dir("litert"))
        }
        check(assets.file("litert/THIRD_PARTY_NOTICE.txt").get().asFile.isFile) { "LiteRT's notice file is missing" }
    }
}
val liteRtNotice by tasks.registering(LiteRtNoticeTask::class) { aar.from(liteRtAar) }
androidComponents {
    onVariants { it.sources.assets?.addGeneratedSourceDirectory(liteRtNotice, LiteRtNoticeTask::assets) }
}

// ZipDepth inference: the ONNX Runtime C API headers (MIT) of the libonnxruntime.so the app already ships through the
// sherpa-onnx AAR (1.28.2), downloaded during the build (never at configuration time) and SHA-256 checked, like
// app/build.gradle.kts does for that AAR. Build-only: nothing is packaged.
val ortVersion = "1.28.2"
val ortHeaders = mapOf(
    "onnxruntime_c_api.h" to "b69a133143c0da61782b2b02cc8a620d21ac139231fd211719776d10385135c1",
    "onnxruntime_ep_c_api.h" to "db86df0f846b8d3bdbf429a5c76c5805293196575ca3c475878612591cd18e51",
    "onnxruntime_error_code.h" to "5ce3b054e798eced8d14f5b86e98692fd33470463f96194ce0700a2d53dd8721",
)
val ortHeadersDir = layout.buildDirectory.dir("ort-headers/$ortVersion")
val downloadOrtHeaders by tasks.registering {
    inputs.property("version", ortVersion)
    inputs.property("sha256", ortHeaders.toString())
    outputs.dir(ortHeadersDir)
    doLast {
        val dir = ortHeadersDir.get().asFile
        dir.mkdirs()
        fun sha256Of(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        ortHeaders.forEach { (name, sha256) ->
            val target = File(dir, name)
            // Gradle runs this again after every change of this file; no network needed then.
            if (target.isFile && sha256Of(target.readBytes()) == sha256) return@forEach
            val url = URI(
                "https://raw.githubusercontent.com/microsoft/onnxruntime/v$ortVersion/include/onnxruntime/core/session/$name",
            )
            val bytes = url.toURL().openConnection().apply {
                connectTimeout = 30_000
                readTimeout = 60_000
            }.getInputStream().use { it.readBytes() }
            check(sha256Of(bytes) == sha256) { "Checksum mismatch for $url" }
            target.writeBytes(bytes)
        }
    }
}
// Every CMake configure / build task needs the headers first.
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake") || name.startsWith("generateJsonModel")) {
        dependsOn(downloadOrtHeaders)
    }
}

android {
    namespace = "com.nuvio.xr.runtime"
    compileSdk = 36
    // Same NDK as the app (app/build.gradle.kts android.ndkVersion).
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            // The app's ABI splits; the loader exists for exactly these. arm64-v8a = headsets, x86_64 = emulator.
            // Other ABIs (e.g. riscv64) simply get no native code: XrRuntime.loadNative() returns false there.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DNUVIO_ORT_INCLUDE_DIR=${ortHeadersDir.get().asFile.absolutePath}",
                )
            }
        }
    }

    buildFeatures {
        prefab = true
        buildConfig = false
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    implementation("org.khronos.openxr:openxr_loader_for_android:$openXrLoaderVersion")
    // Diagnostics report JSON (JsonElement builders only, no serialization compiler plugin). Already a dependency of
    // the app (same catalog entry), so this adds nothing new to the APK.
    implementation(libs.kotlinx.serialization.json)
    // The depth model on the graphics chip (LiteRT, Apache-2.0).
    implementation("com.google.ai.edge.litert:litert:$liteRtVersion")
    implementation("com.google.ai.edge.litert:litert-gpu:$liteRtVersion")
    liteRtAar("com.google.ai.edge.litert:litert:$liteRtVersion@aar")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

// ColorGlslParityTest reads the shader include and quad_renderer.h from disk; declare them as inputs so a change to
// either re-runs the unit tests instead of leaving them UP-TO-DATE.
tasks.withType<Test>().configureEach {
    inputs.files("src/main/cpp/color_glsl.inc", "src/main/cpp/quad_renderer.h")
        .withPropertyName("glslSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// Some tests read the C++ sources to keep Kotlin and C++ in step: run them again when only those change.
tasks.withType<Test>().configureEach {
    inputs.dir("src/main/cpp").withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("nativeSources")
}
