plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.dpibypass"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.dpibypass.phone"
        minSdk = 24
        targetSdk = 33
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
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

    // Бинарник tpws лежит в APK под именем libtpws.so и запускается как процесс,
    // поэтому библиотеки нужно распаковывать на диск при установке.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}
