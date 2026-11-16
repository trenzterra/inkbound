plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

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
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so `assembleRelease` produces an installable APK out of the box.
            // Replace with your own signingConfig for a long-term install.
            signingConfig = signingConfigs.getByName("debug")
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
        jniLibs { pickFirsts += setOf("**/libc++_shared.so") }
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

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

configurations.all {
    // Pulled in transitively by onyxsdk-base; duplicates classes already provided by AndroidX.
    exclude(group = "com.android.support")
}

