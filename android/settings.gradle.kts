rootProject.name = "tradebot"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

// composeApp: shared Kotlin Multiplatform UI (commonMain + androidMain; an iOS target can be added later).
// androidApp: the Android application that hosts it.
include(":composeApp")
include(":androidApp")
