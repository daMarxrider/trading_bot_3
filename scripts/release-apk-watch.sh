#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Signs the Android APK for every new GitHub Release automatically, on this machine, with your keystore.
# A git hook arms a systemd user timer when a fetch or pull brings a new origin/main or v* tag; the timer then checks
# every 5 minutes, signs each release without a tradebot-<version>.apk via release-apk.sh, and disarms itself once
# the commit at origin/main is tagged and its release has the APK (or after a failure, or 6 hours without a release).
# The keystore password is stored encrypted with systemd-creds (bound to this machine and user), never in plain text.
#
#   scripts/release-apk-watch.sh install     ask for the keystore password once (or TRADEBOT_KS_PASS), install the units and the git hook
#   scripts/release-apk-watch.sh uninstall   remove the units, the hook and the stored password
#   scripts/release-apk-watch.sh arm         start checking (what the hook runs)
#   scripts/release-apk-watch.sh             one check now (what the timer runs)
#
# Runs the scripts in this checkout; logs: journalctl --user -u tradebot-apk-sign. Failures and giving up also show a
# desktop notification.
set -euo pipefail

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
units=${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user
cred=${XDG_CONFIG_HOME:-$HOME/.config}/tradebot/keystore-pass.cred
name=tradebot-apk-sign
armed=${XDG_STATE_HOME:-$HOME/.local/state}/tradebot/apk-sign-armed  # holds the time the hook armed the timer
hook=$(git -C "$repo" rev-parse --path-format=absolute --git-common-dir)/hooks/reference-transaction
give_up=$((6 * 3600))

install() {
    local keystore=${TRADEBOT_KEYSTORE:-$HOME/keystores/release.jks} alias=${TRADEBOT_KEY_ALIAS:-release} sdk pass
    sdk=${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' "$repo/android/local.properties" 2>/dev/null || true)}
    sdk=${sdk:-/opt/android-sdk}
    [[ -f $keystore ]] || { echo "keystore not found: $keystore (set TRADEBOT_KEYSTORE)" >&2; exit 1; }
    [[ -d $sdk/build-tools ]] || { echo "Android SDK not found at $sdk (set ANDROID_HOME)" >&2; exit 1; }
    gh auth status >/dev/null || { echo "gh is not logged in" >&2; exit 1; }

    pass=${TRADEBOT_KS_PASS:-}
    if [[ -z $pass ]]; then
        [[ -t 0 ]] || { echo "no terminal to ask for the keystore password: run this in one, or set TRADEBOT_KS_PASS" >&2; exit 1; }
        pass=$(systemd-ask-password -n --timeout=0 --emoji=no "Password of $keystore:") \
            || { echo "no password entered (run this in a terminal, or set TRADEBOT_KS_PASS)" >&2; exit 1; }
    fi
    [[ -n $pass ]] || { echo "empty password" >&2; exit 1; }
    # check it against the keystore before storing it, so a typo fails here and not at the next release
    TRADEBOT_KS_PASS=$pass keytool -list -keystore "$keystore" -storepass:env TRADEBOT_KS_PASS -alias "$alias" >/dev/null \
        || { echo "wrong password, or no key '$alias' in $keystore" >&2; exit 1; }
    mkdir -p "$(dirname "$cred")" "$units"
    printf %s "$pass" | systemd-creds encrypt --user --name=keystore-pass - "$cred"
    chmod 600 "$cred"

    cat > "$units/$name.service" <<EOF
[Unit]
Description=Sign the tradebot Android APK for new GitHub Releases
After=network-online.target

[Service]
Type=oneshot
ExecStart=$repo/scripts/release-apk-watch.sh
LoadCredentialEncrypted=keystore-pass:$cred
Environment=TRADEBOT_KEYSTORE=$keystore TRADEBOT_KEY_ALIAS=$alias ANDROID_HOME=$sdk
Nice=10
EOF
    cat > "$units/$name.timer" <<EOF
[Unit]
Description=Check every 5 minutes for the new tradebot release to sign (armed by the git hook, disarms itself)

[Timer]
OnActiveSec=1min
OnUnitActiveSec=5min

[Install]
WantedBy=timers.target
EOF
    systemctl --user daemon-reload

    if [[ -e $hook ]] && ! grep -q "release-apk-watch.sh" "$hook"; then
        echo "$hook exists and isn't ours: add a call to '$repo/scripts/release-apk-watch.sh arm' to it by hand" >&2
    else
        mkdir -p "$(dirname "$hook")"
        cat > "$hook" <<EOF
#!/bin/sh
# Installed by scripts/release-apk-watch.sh: a new origin/main or v* tag means a release is coming, so arm the APK
# signing timer. Never fails the git command.
[ "\$1" = committed ] || { cat >/dev/null; exit 0; }
hit=
while read -r old new ref; do
    case \$ref in refs/remotes/origin/main|refs/tags/v*) case \$new in *[!0]*) hit=1 ;; esac ;; esac
done
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR
[ -n "\$hit" ] && [ -x "$repo/scripts/release-apk-watch.sh" ] && "$repo/scripts/release-apk-watch.sh" arm >/dev/null 2>&1
exit 0
EOF
        chmod +x "$hook"
    fi
    echo "installed: $name.service/.timer and the git hook (logs: journalctl --user -u $name)"
}

arm() {
    mkdir -p "$(dirname "$armed")"
    date +%s > "$armed"
    systemctl --user enable --now "$name.timer" >/dev/null
}

disarm() {
    rm -f "$armed"
    systemctl --user disable --now "$name.timer" >/dev/null 2>&1 || true
}

uninstall() {
    disarm
    rm -f "$units/$name.service" "$units/$name.timer" "$cred"
    [[ -e $hook ]] && grep -q "release-apk-watch.sh" "$hook" && rm -f "$hook"
    systemctl --user daemon-reload
    echo "removed $name, the git hook and the stored password"
}

fail() {  # disarm too: retrying every 5 minutes would only repeat the notification
    disarm
    echo "$1" >&2
    command -v notify-send >/dev/null && notify-send -a tradebot -u critical "APK signing failed" "$1" || true
    exit 1
}

check() {
    [[ -n ${CREDENTIALS_DIRECTORY:-} && -f $CREDENTIALS_DIRECTORY/keystore-pass ]] && \
        TRADEBOT_KS_PASS=$(<"$CREDENTIALS_DIRECTORY/keystore-pass") && export TRADEBOT_KS_PASS
    # fetching from here runs the hook too, which re-arms the timer we are about to judge; that is harmless
    git -C "$repo" fetch -q --tags origin main || fail "git fetch failed in $repo"
    local gh_repo tags tag version signed=0 latest
    gh_repo=$(git -C "$repo" remote get-url origin)
    tags=$(gh release list --repo "$gh_repo" --exclude-drafts --limit 20 --json tagName --jq '.[].tagName') \
        || fail "gh release list failed"
    for tag in $tags; do
        has_apk "$tag" && continue
        echo "signing $tag"
        (cd "$repo" && scripts/release-apk.sh "$tag") || fail "release-apk.sh $tag failed (journalctl --user -u $name)"
        signed=$((signed + 1))
    done
    echo "signed $signed release(s)"

    # done once the newest merge is tagged and its release carries the APK
    latest=$(git -C "$repo" tag --points-at origin/main --list 'v[0-9]*.[0-9]*.[0-9]*' --sort=-v:refname | head -n1)
    if [[ -n $latest ]] && has_apk "$latest"; then
        echo "$latest is signed: disarming"; disarm; return
    fi
    if [[ -f $armed ]] && (( $(date +%s) - $(<"$armed") > give_up )); then
        fail "no signed release for origin/main after $((give_up / 3600)) h (did release.yml fail?): stopped checking"
    fi
    echo "waiting for the release of origin/main ($(git -C "$repo" rev-parse --short origin/main))"
}

# true if the tag's release has its APK, or the tag doesn't need one (builds before the version came from the tag
# would ship as 0.1.0, so they're skipped)
has_apk() {
    git -C "$repo" show "$1:android/androidApp/build.gradle.kts" 2>/dev/null | grep -q tradebot.versionName || return 0
    gh release view "$1" --repo "$gh_repo" --json assets --jq '.assets[].name' 2>/dev/null | grep -qxF "tradebot-${1#v}.apk"
}

case ${1:-} in
    install) install ;;
    uninstall) uninstall ;;
    arm) arm ;;
    "") check ;;
    *) echo "usage: $0 [install|uninstall|arm]" >&2; exit 2 ;;
esac
