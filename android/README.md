# tradebot for Android

Kotlin Multiplatform + Compose Multiplatform app, built from the mockups in `mockups/android/` (issue #234).

- `composeApp/`: the shared UI (`commonMain`, plus `androidMain` for Android-only bits). An iOS target can be added
  here later; `commonMain` has no Android imports.
- `androidApp/`: the Android application that hosts it (`MainActivity`).

## Build

Needs JDK 21 and the Android SDK (platform 37). Point Gradle at the SDK with `ANDROID_HOME` or a `local.properties`
file containing `sdk.dir=/path/to/android-sdk` (not committed).

```sh
cd android
./gradlew :composeApp:testAndroidHostTest   # unit tests (commonTest, on the JVM)
./gradlew :androidApp:assembleDebug         # debug APK
```

The APK lands in `androidApp/build/outputs/apk/debug/androidApp-debug.apk`. CI (`.github/workflows/android.yml`)
runs both tasks when `android/` changes and uploads the APK as an artifact.

## Install

With USB debugging on and the phone connected:

```sh
./gradlew :androidApp:installDebug
# or: adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

## Fonts

IBM Plex Sans and Mono are bundled under `composeApp/src/commonMain/composeResources/font/`, licensed under the SIL
Open Font License 1.1 (`composeResources/files/OFL.txt`, shipped inside the app).
