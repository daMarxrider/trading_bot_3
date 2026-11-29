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

## Indicators

`composeApp/src/commonMain/.../indicators/` is a pure-Kotlin port of the desktop indicators (no UI): each has the
desktop's id, parameters (defaults and ranges), outputs and NaN warm-up, and `Indicators.all` lists them for the
chart. `Pairs` and `Reversion` port the pairs page: rolling / Kalman z-score, half-life, and the Feynman–Kac chance
that the gap closes before the stop.

The tests compare every indicator with values the desktop code computes. After changing an indicator on either
side, regenerate them from the repository root with the desktop venv:

```sh
PYTHONPATH=$PWD/src .venv/bin/python android/tools/indicator_goldens.py
```

This rewrites `composeApp/src/commonTest/resources/indicators/golden.json` (deterministic: same code, same file).
Not ported: the market-data indicators (funding, open interest, Fear & Greed, MVRV, active addresses, exchange
netflow, news sentiment; they need a data feed the app doesn't have yet), Elliott waves, chart patterns, support /
resistance and volume levels.

## Screener

`composeApp/src/commonMain/.../screener/` ports the desktop screener: the same columns per symbol from daily candles,
the desktop's filter text (`rsi < 30`, `close > sma50`) and its presets, minus market cap and fundamentals (no data
source on the phone). The index universes are bundled lists of each index's largest members. The tests compare rows
and preset matches with the desktop; regenerate them with

```sh
PYTHONPATH=$PWD/src .venv/bin/python android/tools/screener_goldens.py
```

## Install

With USB debugging on and the phone connected:

```sh
./gradlew :androidApp:installDebug
# or: adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

## Market data

The phone fetches public market data itself, no API keys, from the same sources as the desktop app
(`composeApp/.../data/`): crypto from Binance spot (`api.binance.com`, with Yahoo as the fallback), stocks, ETFs,
indices and forex from Yahoo's chart and search endpoints. Answers are kept in memory for a few seconds
(`CachedMarketData`); watchlists and the last chart symbol live in SharedPreferences. Tests use Ktor's `MockEngine`,
so they never touch the network.

## Fonts

IBM Plex Sans and Mono are bundled under `composeApp/src/commonMain/composeResources/font/`, licensed under the SIL
Open Font License 1.1 (`composeResources/files/OFL.txt`, shipped inside the app).
