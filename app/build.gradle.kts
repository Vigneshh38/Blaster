import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vignesh.phonepilot"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vignesh.phonepilot"
        minSdk = 31          // Android 12+ (needed for on-device speech + screenshots)
        targetSdk = 36
        versionCode = 4
        versionName = "3.1-personal"
        ndk { abiFilters += "arm64-v8a" }   // the wake word engine ships native code; phones today are 64-bit ARM
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // "Hey Blaster" wake word: Vosk offline speech engine (model is downloaded by the app)
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
