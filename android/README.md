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

### Release APK

Release APKs are signed on your machine, never in CI. After `release.yml` has created the GitHub Release for a tag:

```sh
scripts/release-apk.sh v2.24.0   # default: the newest v* tag
```

It builds the tag's `android/` (not the working tree) with `versionName` 2.24.0 and `versionCode` 2024000, signs it
with `~/keystores/release.jks` (alias `release`; override with `TRADEBOT_KEYSTORE` / `TRADEBOT_KEY_ALIAS`), asks for
the keystore password unless `TRADEBOT_KS_PASS` is set, and attaches `tradebot-2.24.0.apk` to the release.
`NO_UPLOAD=1` only builds and signs (into `android/build/release/`). Run it in a real terminal: the password prompt
needs one. Keep a backup of the keystore: updates to installed apps must be signed with the same key.

To sign every release automatically, install the watcher once, from a checkout on `main`, in a real terminal:

```sh
scripts/release-apk-watch.sh install     # asks for the keystore password once
```

This installs a git hook (`reference-transaction`) and a systemd user timer that is off by default. When a fetch or
pull brings a new `origin/main` or `v*` tag, the hook arms the timer. While armed it checks every 5 minutes, runs
`release-apk.sh` for each GitHub Release without `tradebot-<version>.apk`, and disarms itself once the commit at
`origin/main` is tagged and its release has the APK. It also disarms after a failure, or after 6 hours without that
release (for example when `release.yml` failed), with a desktop notification. Armed, it survives a reboot.

So the APK follows within about 5 minutes of the release once you pull `main` after a merge (`gh pr merge` from
the checkout pulls it for you); `scripts/release-apk-watch.sh arm` starts it by hand, and running the script with no
argument checks once. The password is checked against the keystore, then stored encrypted with `systemd-creds`
(`~/.config/tradebot/keystore-pass.cred`, readable only on this machine by this user); the keystore never leaves the
machine. Logs: `journalctl --user -u tradebot-apk-sign`. `uninstall` removes the timer, the hook and the stored
password. After changing the keystore password, run `install` again.
