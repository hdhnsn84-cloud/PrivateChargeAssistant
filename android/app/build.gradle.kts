plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.baicprivatepile"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.baicprivatepile"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.8.0-manual"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin {
    jvmToolchain(17)
}
