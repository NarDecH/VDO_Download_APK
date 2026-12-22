import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vdograbber.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.vdograbber.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 68
        versionName = "1.9.42"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // youtubedl-android ships big per-ABI native libs (yt-dlp + ffmpeg);
    // split APKs keep each download ~1/3 the size of a universal build.
    // CI renames and attaches the per-ABI APKs (android.yml).
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // v1.9.41: the CI emulator runs without KVM (TCG), so its ADB shell can
    // answer slower than ddmlib's default timeout ("ShellCommandUnresponsive
    // Exception getting properties" -> "Unknown API Level" -> connected tests
    // find 0 compatible devices, v1.9.39 tag). AGP applies this timeout to
    // ddmlib (DdmPreferences.setTimeOut) for install and connected tests.
    installation {
        timeOutInMs = 120_000
    }
    packaging {
        resources.excludes += "META-INF/*"
        // youtubedl-android exec()s the python/ffmpeg binaries it ships, so
        // they must be extracted to disk (nativeLibraryDir) - same as Seal
        jniLibs.useLegacyPackaging = true
    }
}

// v1.9.23: the old `android { kotlinOptions { jvmTarget } }` DSL is a hard
// error on Kotlin 2.4 - the project-level compilerOptions DSL replaces it
// (import JvmTarget at the top of this file).
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // 1.19.1 requires minCompileSdk 37 (issue #11, step B); only FileProvider,
    // ContextCompat and NotificationCompat are used, so the API surface is stable.
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    // yt-dlp engine on-device (HLS/DASH + every yt-dlp-supported site).
    // v1.9.22: 0.17.3 -> 0.17.4 - field log 2026-11-03 still reported the
    // 2024.09.27 binary, so "Unsupported URL"/403 on ordinary sites could not
    // be fixed by extractor updates; 0.17.4 also kills the whole engine
    // process tree on pause/cancel. 0.18.x is still a pre-release.
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.4")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.4")
    testImplementation("junit:junit:4.13.2")
    // v1.9.9: the real org.json classes for JVM tests - the android.jar stub
    // throws "not mocked" (TelemetryParityTest needs JSONObject/put/get for
    // the origin-tag parity checks)
    testImplementation("org.json:json:20260814")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
