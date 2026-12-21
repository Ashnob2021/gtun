plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.ashnob.gtun"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.ashnob.gtun"
        minSdk = 26
        targetSdk = 34
        versionCode = 11
        versionName = "0.1.10"
    }
    signingConfigs {
        // Fixed debug keystore committed to the repo (debug only, public on
        // purpose): CI runners otherwise generate a fresh debug key per run
        // and Android refuses to install the new APK over the previous one.
        getByName("debug") {
            storeFile = file("keystore/debug.p12")
            storeType = "PKCS12"
            storePassword = "android"
            keyAlias = "gtundebug"
            keyPassword = "android"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    testImplementation("junit:junit:4.13.2")
}
