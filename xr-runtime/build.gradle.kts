// NuvioXR runtime: OpenXR session, rendering and (later) input/audio for the xr flavor of the app.
// Only the xr flavor depends on this module (app/xr.gradle: xrImplementation project(":xr-runtime")).
plugins {
    // No version here: AGP is already on the build classpath through the app module (same as :ffmpeg-decoder-downmix).
    id("com.android.library")
    alias(libs.plugins.kotlin.android)
}

// Khronos OpenXR loader for Android (Apache-2.0). Ships libopenxr_loader.so for arm64-v8a, armeabi-v7a, x86 and
// x86_64, the OpenXR headers via prefab, and the global manifest entries (OPENXR permissions + broker <queries>).
val openXrLoaderVersion = "1.1.65"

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
                arguments += listOf("-DANDROID_STL=c++_static")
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
