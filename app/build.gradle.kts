plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.zeekrprobe.camprobe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zeekrprobe.camprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.2.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
