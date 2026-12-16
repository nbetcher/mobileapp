import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :tasker-bridge — in-app automation bridge (HLDD-001).
// Android-only; namespace is deliberately Tasker-neutral (ADR-008) so the module is upstreamable
// verbatim as a generic "automation" API.
//
// Plain Android library rather than KMP: AGP 9 forbids com.android.library alongside
// kotlin.multiplatform, and the KMP replacement (com.android.kotlin.multiplatform.library) exposes
// no AIDL build feature, which this module's Binder data plane requires. Same trade-off
// :cactus-native makes for the NDK. Source layout stays androidMain/ so the module keeps its KMP
// shape for upstreaming.
plugins {
    // AGP 9 compiles Kotlin itself; the kotlin.android plugin is not applied (and is rejected).
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "coredevices.coreapp.automation"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    buildFeatures {
        aidl = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("src/androidMain/AndroidManifest.xml")
            // commonMain holds the platform-neutral contract (envelopes, catalogs, ClientRecord);
            // it stays a separate directory so the module keeps its KMP shape for upstreaming.
            kotlin.srcDirs("src/commonMain/kotlin", "src/androidMain/kotlin")
            aidl.srcDirs("src/androidMain/aidl")
            res.srcDirs("src/androidMain/res")
        }
        getByName("test") {
            kotlin.srcDirs("src/androidUnitTest/kotlin")
            resources.srcDirs("src/androidUnitTest/resources")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.addAll("kotlin.uuid.ExperimentalUuidApi", "kotlin.time.ExperimentalTime")
    }
}

// The SDK 34 and 35 runtimes robolectric 4.14.1 loads; bump them together with robolectric. One
// configuration each, or version conflict resolution would keep only the newest.
val robolectricRuntimes = listOf("14-robolectric-10818077-i7", "15-robolectric-12650502-i7").map { version ->
    configurations.detachedConfiguration(
        dependencies.create("org.robolectric:android-all-instrumented:$version"),
    ).apply { isTransitive = false }
}

val robolectricRuntimeDir = layout.buildDirectory.dir("robolectric-runtime")
val syncRobolectricRuntime = tasks.register<Sync>("syncRobolectricRuntime") {
    from(robolectricRuntimes)
    into(robolectricRuntimeDir)
}

// Robolectric's own downloader fetches these once per test class and gets HTTP 429 from Maven Central
// on CI runners; Gradle resolves (with retries) and caches them instead.
tasks.withType<Test>().configureEach {
    inputs.files(syncRobolectricRuntime).withPropertyName("robolectricRuntime")
    val runtimeDir = robolectricRuntimeDir
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Drobolectric.offline=true",
            "-Drobolectric.dependency.dir=${runtimeDir.get().asFile.absolutePath}",
        )
    })
}

dependencies {
    implementation(project(":libpebble3"))
    implementation(libs.koin.core)
    implementation(libs.kermit)
    implementation(libs.serialization)
    implementation(libs.coroutines)
    implementation(libs.androidx.core.ktx)
    // Screenshots arrive as a Compose ImageBitmap from libpebble3.
    implementation(libs.compose.ui)

    // kotlin-test-junit, not plain kotlin-test: the KMP variant resolution that binds a framework
    // to kotlin.test.Test isn't there for a plain Android unit-test source set.
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.coroutines.test)
    // Relaxed mocks let the handler/collector tests simulate a connected watch (LibPebble) without
    // a physical device — the only piece that genuinely needs hardware.
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
