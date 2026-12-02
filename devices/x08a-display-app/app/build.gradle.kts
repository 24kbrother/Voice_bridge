plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.auragrid.x08a"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.auragrid.x08a"
        minSdk = 26
        targetSdk = 28
        versionCode = 23
        versionName = "0.9.14"
        ndk {
            abiFilters += listOf("armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val sherpaAar = listOf(
        "/root/test_sherpa/sherpa-onnx-2.0.1.aar",
        "$projectDir/libs/sherpa-onnx-2.0.1.aar"
    ).firstOrNull { file(it).exists() } ?: error("sherpa-onnx-2.0.1.aar not found")
    implementation(files(sherpaAar))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
}
