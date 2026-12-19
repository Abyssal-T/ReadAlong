plugins {
    alias(libs.plugins.android.application)
}
android {
    namespace = "com.example.readalongbackup"
    compileSdk { version = release(36) }
    defaultConfig {
        applicationId = "com.example.readalongbackup"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
