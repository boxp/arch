// BOXP-1304: コハコ用 Android 中継アプリ（仕様 Obsidian Projects/kohako-android-relay/relay-spec.md）。
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "kohako-phone-relay"
include(":app")
