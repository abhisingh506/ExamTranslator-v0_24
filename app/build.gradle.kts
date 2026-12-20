plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.examtranslator.demo"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.examtranslator.demo"
        minSdk = 26
        targetSdk = 34
        versionCode = 24
        versionName = "0.24-demo"

        // API server address. Override at build time:  gradle assembleDebug -PAPI_BASE_URL=http://192.168.1.10:8080/
        // (can also be changed inside the app: Login screen -> tap "Server: ...")
        val apiUrl = (project.findProperty("API_BASE_URL") as String?) ?: "https://api.vtaai.in/"
        buildConfigField("String", "API_BASE_URL", "\"$apiUrl\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Free, on-device translation (English -> Hindi / Tagalog / Japanese / Arabic / Urdu).
    // Malayalam is not supported by ML Kit: the server translates it online (backend: TRANSLATE_PROVIDER).
    implementation("com.google.mlkit:translate:17.0.3")
    // Free, offline English speech-to-text (continuous, no beeps)
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
}
