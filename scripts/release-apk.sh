#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds the Android release APK for a v* tag, signs it with your local keystore and attaches it to that tag's GitHub
# Release (which release.yml creates). The keystore and its password never leave this machine.
#
#   scripts/release-apk.sh [vX.Y.Z]        default: the newest v* tag
#
# Environment: TRADEBOT_KEYSTORE (default ~/keystores/release.jks), TRADEBOT_KEY_ALIAS (default release),
# TRADEBOT_KS_PASS (keystore password; asked for on the terminal if unset), ANDROID_HOME (else android/local.properties),
# NO_UPLOAD=1 to only build and sign.
set -euo pipefail

repo=$(git rev-parse --show-toplevel)
tag=${1:-$(git -C "$repo" tag --list 'v[0-9]*.[0-9]*.[0-9]*' --sort=-v:refname | head -n1)}
[[ $tag =~ ^v([0-9]+)\.([0-9]+)\.([0-9]+)$ ]] || { echo "not a vX.Y.Z tag: '$tag'" >&2; exit 1; }
version=${tag#v}
# monotonic in semver order while minor and patch stay below 1000
code=$(( BASH_REMATCH[1] * 1000000 + BASH_REMATCH[2] * 1000 + BASH_REMATCH[3] ))
keystore=${TRADEBOT_KEYSTORE:-$HOME/keystores/release.jks}
alias=${TRADEBOT_KEY_ALIAS:-release}
[[ -f $keystore ]] || { echo "keystore not found: $keystore (set TRADEBOT_KEYSTORE)" >&2; exit 1; }

sdk=${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' "$repo/android/local.properties" 2>/dev/null || true)}
[[ -d $sdk ]] || { echo "Android SDK not found: set ANDROID_HOME or sdk.dir in android/local.properties" >&2; exit 1; }
apksigner=$(ls -d "$sdk"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n1)
[[ -x $apksigner ]] || { echo "apksigner not found under $sdk/build-tools" >&2; exit 1; }

if [[ -z ${NO_UPLOAD:-} ]] && ! gh release view "$tag" >/dev/null 2>&1; then
    echo "GitHub Release $tag doesn't exist yet: wait for release.yml, or run with NO_UPLOAD=1" >&2; exit 1
fi

# build exactly what the tag holds, not the working tree
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git -C "$repo" archive "$tag" android | tar -x -C "$work"
[[ -x $work/android/gradlew ]] || { echo "$tag has no android/ app" >&2; exit 1; }
(cd "$work/android" && ANDROID_HOME=$sdk ./gradlew -q --no-configuration-cache :androidApp:assembleRelease \
    -Ptradebot.versionName="$version" -Ptradebot.versionCode="$code")

unsigned=$(ls "$work"/android/androidApp/build/outputs/apk/release/*-unsigned.apk)
out="$repo/android/build/release/tradebot-$version.apk"
mkdir -p "$(dirname "$out")"
# R8's mapping decodes this release's stack traces (#358); the build folder above is deleted on exit. Tags from before
# R8 have none.
mapping=$work/android/androidApp/build/outputs/mapping/release/mapping.txt
kept_mapping="${out%.apk}-mapping.txt"
rm -f "$kept_mapping"
[[ -f $mapping ]] && cp "$mapping" "$kept_mapping"
pass=(); [[ -n ${TRADEBOT_KS_PASS:-} ]] && pass=(--ks-pass env:TRADEBOT_KS_PASS)
"$apksigner" sign --ks "$keystore" --ks-key-alias "$alias" "${pass[@]}" --out "$out" "$unsigned"
"$apksigner" verify --print-certs "$out" | grep -m1 'SHA-256'
rm -f "$out.idsig"
echo "signed: $out ($version, versionCode $code)"

if [[ -z ${NO_UPLOAD:-} ]]; then
    gh release upload "$tag" "$out" --clobber
    [[ -f $kept_mapping ]] && gh release upload "$tag" "$kept_mapping" --clobber
fi
exit 0
