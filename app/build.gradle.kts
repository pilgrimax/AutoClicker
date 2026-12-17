plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 固定签名（安全版）：签名文件不进仓库。
// CI 中 workflow 把 Secret KEYSTORE_BASE64 解码到工程根目录 keystore/autoclicker.p12 后打包；
// 本地没有该文件时不配置签名，debug 包用默认 debug 签名，不报错。
val fixedKeystore = file("../keystore/autoclicker.p12")
val hasFixedKeystore = fixedKeystore.exists()

android {
    namespace = "com.example.autoclicker"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.autoclicker"
        minSdk = 26
        targetSdk = 34
        versionCode = 16
        versionName = "1.7.0"
    }

    signingConfigs {
        if (hasFixedKeystore) {
            create("fixed") {
                storeFile = fixedKeystore
                storePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
                    ?: "autoclicker"
                keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
                    ?: "autoclicker"
                keyPassword = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
                    ?: "autoclicker"
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            if (hasFixedKeystore) {
                signingConfig = signingConfigs.getByName("fixed")
            }
        }
        release {
            if (hasFixedKeystore) {
                signingConfig = signingConfigs.getByName("fixed")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
