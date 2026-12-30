plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.leddmx03.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.leddmx03.remote"
        minSdk = 23
        targetSdk = 35
        versionCode = 19
        versionName = "1.7.1-test.1"
    }

    signingConfigs {
        create("release") {
            val p = System.getenv("ANDROID_KEYSTORE_PATH")
            if (!p.isNullOrBlank()) {
                storeFile = file(p)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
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
