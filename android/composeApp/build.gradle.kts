plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(21)

    android {
        namespace = "io.github.damarxrider.tradebot.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        androidResources { enable = true } // Compose resources (Plex fonts) ship as Android assets
        withHostTest { // commonTest runs on the JVM: ./gradlew :composeApp:testAndroidHostTest
            isIncludeAndroidResources = true // Robolectric draws real Material popups, which read their strings
        }
    }

    // iOS later: add iosArm64() / iosSimulatorArm64() here; commonMain holds no Android imports.

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json) // JSON tree API only, no compiler plugin
            implementation(libs.ktor.client.core)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.androidx.work.runtime) // background alert checks (#234)
            implementation(libs.androidx.glance.appwidget) // the watchlist home-screen widget (#234)
            // scanning the computer's QR code under Sync Devices (#336): the camera, and the decoder
            implementation(libs.androidx.camera.camera2)
            implementation(libs.androidx.camera.lifecycle)
            implementation(libs.androidx.camera.view)
            implementation(libs.zxing.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        getByName("androidHostTest").dependencies {
            implementation(libs.robolectric) // what a popup really paints, and where (EdgeSheetPaintTest)
        }
    }
}

compose.resources {
    packageOfResClass = "io.github.damarxrider.tradebot.resources"
}
