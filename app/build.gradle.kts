plugins {
    id("com.android.application")
}

android {
    namespace = "com.boxvpn.tv"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.boxvpn.tv"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Keep libbox.so compressed inside the APK: it is ~57 MB per ABI uncompressed.
            useLegacyPackaging = true
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    // Only the sing-box core (libbox.aar). The UI uses plain android.* views, so there are
    // no AndroidX / Compose artifacts to resolve — a fast, small build with nothing to break.
    implementation(files("libs/libbox.aar"))
}
