plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.b0xp.kohako.relay"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.b0xp.kohako.relay"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // アプリ本体は Android フレームワークと Kotlin 標準ライブラリだけを使う（追加のライブラリなし）。
    testImplementation("junit:junit:4.13.2")
    // 単体テストでは android.jar の org.json が空の stub なので、本物を入れる。
    testImplementation("org.json:json:20240303")
    // TD-02: 画面が開いて表示・作り直しまで落ちないことを JVM 上の Android（Robolectric）で確かめる。
    testImplementation("org.robolectric:robolectric:4.18.1")
}
