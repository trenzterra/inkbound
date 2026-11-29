import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Transcriber: a phone app that transcribes an audio file on the device, optionally saying who
 * spoke when. It reuses OnyxNotes' speech engine (whisper.cpp, built from app/src/main/cpp) and
 * is signed with the same release key (see app/build.gradle.kts).
 */
val signingProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? =
    signingProps.getProperty(prop) ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("storeFile", "ONYXNOTES_KEYSTORE_FILE")
val hasReleaseKey = releaseStoreFile != null && file(releaseStoreFile).exists()

android {
    namespace = "com.onyxnotes.transcriber"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.onyxnotes.transcriber"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // Phones from the last several years are all 64-bit ARM.
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release") }
        }
    }

    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            // The same whisper.cpp build as OnyxNotes.
            path = file("../app/src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = signingValue("storePassword", "ONYXNOTES_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "ONYXNOTES_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "ONYXNOTES_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else {
                logger.warn("WARNING: no release key configured; signing Transcriber with the DEBUG key.")
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { viewBinding = true }

    testOptions { unitTests.isIncludeAndroidResources = true }

    packaging {
        jniLibs {
            // Unpacked on install so the speech engine can find the CPU variant that suits the phone.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
}

val onnxRuntime = "1.31.1"

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Runs the two small speaker models (who is speaking when, and whose voice it is).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:$onnxRuntime")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    // Unit tests run on the computer, so they use the desktop build of the same ONNX Runtime API.
    testImplementation("com.microsoft.onnxruntime:onnxruntime:$onnxRuntime")
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") || it.name.endsWith("UnitTestCompileClasspath") }.configureEach {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
}
