plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.aslanchi.icefishing"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.aslanchi.icefishing"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
}
