import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * Release signing key. Read from (first match wins):
 *  1. keystore.properties in the project root (gitignored) — for local builds
 *  2. ONYXNOTES_KEYSTORE_FILE / _PASSWORD, ONYXNOTES_KEY_ALIAS / _PASSWORD env vars — for CI
 * The key itself must never be committed.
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
    namespace = "com.onyxnotes"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.onyxnotes"
        minSdk = 26
        // Onyx's raw-drawing SDK relies on hidden system APIs; Boox's own guidance is to keep
        // targetSdk at or below the device's Android version (Air 4C ships Android 13 / API 33 → 34 OK).
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        // The Air 4C (and every recent Boox) is 64-bit ARM; that's also the only ABI the
        // on-device transcription is built for.
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                // Always optimise: an unoptimised speech model is far too slow, even for testing.
                arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release")
            }
        }
    }

    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                logger.warn(
                    "WARNING: no release key configured (keystore.properties / ONYXNOTES_KEYSTORE_FILE). " +
                        "Signing the release APK with the DEBUG key — it will NOT install over a properly signed copy."
                )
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
        // Several Onyx SDK modules each bundle the C++ runtime.
        jniLibs {
            pickFirsts += setOf("**/libc++_shared.so")
            // Native libraries are unpacked on install so the speech engine can find (and load) the
            // CPU variant that suits the device. Also makes the APK smaller.
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/*.kotlin_module", "META-INF/INDEX.LIST",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Onyx Boox SDK: TouchHelper raw drawing (the low-latency "no refresh lag" pen layer used by
    // the built-in Notes app) and EpdController for e-ink refresh modes.
    implementation("com.onyx.android.sdk:onyxsdk-pen:1.5.9")
    implementation("com.onyx.android.sdk:onyxsdk-device:1.3.7")
    // Lets the Onyx SDK reach the hidden framework APIs it needs on Android 9+.
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")

    // Reads PDF links and the table of contents when importing a PDF (rendering uses Android's
    // built-in PdfRenderer; Android 13 on the Air 4C has no link API of its own).
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("androidx.work:work-testing:2.9.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

configurations.all {
    // Pulled in transitively by onyxsdk-base; duplicates classes already provided by AndroidX.
    exclude(group = "com.android.support")
}

