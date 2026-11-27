plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "az.screentranslator"
    compileSdk = 35

    defaultConfig {
        applicationId = "az.screentranslator"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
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
    // OCR: китайский + латиница, модель встроена в APK (работает офлайн)
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // Перевод на устройстве (модель ~30 МБ скачивается при первом запуске)
    implementation("com.google.mlkit:translate:17.0.3")
}
