plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.findmybike.finder"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.findmybike.finder"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    // The detection model must stay uncompressed so MediaPipe can load it straight from the APK.
    androidResources {
        noCompress += listOf("tflite")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.mediapipe.tasks.vision)
    implementation(libs.litert)
    implementation(libs.mlkit.text.recognition)
}
