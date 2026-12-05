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
        versionCode = 4
        versionName = "1.3.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
}
