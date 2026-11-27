plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.mxdlna"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.mxdlna"
        minSdk = 23
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }
}
dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
