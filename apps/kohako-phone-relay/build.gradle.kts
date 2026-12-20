plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 は Kotlin のコンパイルを内蔵する（:app では適用しない）。ここは使う Kotlin の版を決めるためだけに残す。
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}
