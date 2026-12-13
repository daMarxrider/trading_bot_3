plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(21)
}

android {
    namespace = "io.github.damarxrider.tradebot"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.damarxrider.tradebot"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // scripts/release-apk.sh passes the release tag's version; local and CI builds keep the defaults
        versionCode = providers.gradleProperty("tradebot.versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("tradebot.versionName").orNull ?: "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        release {
            // R8 (#358): shrinks and optimises the code (Compose's debug paths too); mapping.txt decodes stack traces
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation(project(":composeApp"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.runtime)
}
