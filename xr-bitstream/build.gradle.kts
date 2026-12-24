// NuvioXR bitstream library: pure Kotlin/JVM bit I/O and HEVC (incl. MV-HEVC) parameter-set and slice-header parsing,
// the base of the MV-HEVC / MVC rewriters (notes:ARCHITECTURE-bitstream). No Android dependencies, so the unit
// tests run on the plain JVM. Only the xr flavor depends on it (app/xr.gradle: xrImplementation project(":xr-bitstream")).
plugins {
    // No version here: the Kotlin Gradle plugin is already on the build classpath through the root build
    // (alias(libs.plugins.kotlin.android) apply false), and a plugin on the classpath must be requested without one.
    id("org.jetbrains.kotlin.jvm")
    // CLI harness `xr-bitstream` (P4.1: rewrite an elementary stream file on the Mac): ./gradlew :xr-bitstream:installDist,
    // then xr-bitstream/build/install/xr-bitstream/bin/xr-bitstream. Core Gradle plugin, no new dependency.
    application
}

application {
    mainClass.set("com.nuvio.xr.bitstream.cli.XrBitstreamCliKt")
    applicationName = "xr-bitstream"
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

// Test helpers that the app's xr unit tests use too (app/xr.gradle).
sourceSets.test { kotlin.srcDir("src/testShared/kotlin") }

// Tests that need test media only the developer's machine has are not in the repository: they live in the git-ignored
// xr-local/ folder and are built and run when it is there.
val localTests = rootProject.file("xr-local/xr-bitstream/test/kotlin")
if (localTests.isDirectory) sourceSets.test { kotlin.srcDir(localTests) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    if (localTests.isDirectory) {
        // The local tests skip what is not in the test media folder.
        systemProperty("xr.testMedia", System.getenv("XR_TEST_MEDIA") ?: "${System.getProperty("user.home")}/NuvioXR-test-media/media")
        // Regenerates the small fixtures in src/test/resources from the test media, only on request.
        System.getenv("XR_BITSTREAM_WRITE_FIXTURES")?.let { systemProperty("xr.writeFixtures", file("src/test/resources/hevc").absolutePath) }
    }
    // Test media and the image tools' variables are inputs outside the build; never treat an earlier run as up to date.
    outputs.upToDateWhen { false }
}
