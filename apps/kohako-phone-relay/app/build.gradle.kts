plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.b0xp.kohako.relay"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "io.b0xp.kohako.relay"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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
    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

dependencies {
    // アプリ本体は Android フレームワークと Kotlin 標準ライブラリだけを使う（追加のライブラリなし）。
    testImplementation("junit:junit:4.13.2")
    // 単体テストでは android.jar の org.json が空の stub なので、本物を入れる。
    testImplementation("org.json:json:20240303")
}
