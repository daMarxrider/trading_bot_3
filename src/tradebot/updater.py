# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Update check and self-update from GitHub Releases (#302), no Qt.

The running version is ``tradebot.__version__``, which release.yml stamps from the tag, so there is no second copy.
The comparison follows the Android updater (``update/Updates.kt``): a leading ``v`` and anything after ``-`` or ``+``
are ignored, and a missing part counts as 0.

Only frozen (PyInstaller) Linux builds replace themselves: the new one-dir bundle is downloaded, checked against the
release's ``.sha256`` asset, unpacked next to the install and swapped in at the next start. Every other install
(pip, source, Windows, macOS) is only told that a release exists.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from tradebot import __version__

log = logging.getLogger(__name__)

LATEST_RELEASE_URL = "https://api.github.com/repos/daMarxrider/trading_bot_3/releases/latest"
TIMEOUT = 10
STAGE_DIR = ".tradebot-update"  # next to the install dir, so the swap is a rename on one filesystem
OLD_SUFFIX = ".old"


@dataclass(frozen=True)
class Release:
    version: str
    notes: str
    page: str  #: the release's web page
    asset_name: str  #: the archive for this platform; "" when the release has none
    asset_url: str
    checksum_url: str  #: the ``.sha256`` next to it; "" when missing


def parse_version(text: str) -> list[int] | None:
    """``"v2.27.1"`` -> ``[2, 27, 1]``; None when it isn't a version."""
    core = text.strip().removeprefix("v").removeprefix("V").split("-")[0].split("+")[0]
    parts = core.split(".")
    if not all(p.isascii() and p.isdigit() for p in parts):
        return None
    return [int(p) for p in parts]


def is_newer(candidate: str, current: str) -> bool:
    a, b = parse_version(candidate), parse_version(current)
    if a is None or b is None:
        return False
    n = max(len(a), len(b))
    return a + [0] * (n - len(a)) > b + [0] * (n - len(b))


def platform_key() -> str | None:
    """The release workflow's platform suffix for this machine (``linux-x86_64``...); None when unknown."""
    machine = platform.machine().lower()
    arch = {"amd64": "x86_64", "x86_64": "x86_64", "arm64": "arm64", "aarch64": "arm64"}.get(machine)
    system = {"linux": "linux", "win32": "windows", "darwin": "macos"}.get(sys.platform)
    return f"{system}-{arch}" if system and arch else None


def install_dir() -> Path:
    return Path(sys.executable).resolve().parent


def can_self_update() -> bool:
    """A frozen Linux build in a folder the user can write to; everything else just gets the notice."""
    if not getattr(sys, "frozen", False) or not sys.platform.startswith("linux"):
        return False
    return os.access(install_dir().parent, os.W_OK)


def parse_release(data: object, key: str | None = None) -> Release | None:
    """The release in GitHub's answer; None for a draft, a pre-release or an answer without a version."""
    if not isinstance(data, dict) or data.get("draft") or data.get("prerelease"):
        return None
    tag = str(data.get("tag_name") or "")
    if parse_version(tag) is None:
        return None
    key = key if key is not None else platform_key()
    assets = {a.get("name"): a.get("browser_download_url") for a in data.get("assets") or [] if isinstance(a, dict)}
    name = next((n for n in assets if isinstance(n, str) and n.startswith("tradebot-") and key
                 and n.endswith((f"-{key}.tar.gz", f"-{key}.zip"))), "")
    url = str(assets.get(name) or "")
    sums = str(assets.get(f"{name}.sha256") or "")
    if not url.startswith("https://"):
        name = url = ""
    return Release(tag.removeprefix("v").removeprefix("V"), str(data.get("body") or "").strip(),
                   str(data.get("html_url") or ""), name, url, sums if sums.startswith("https://") else "")


def _get(url: str, accept: str | None = None) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "tradebot-updater", **({"Accept": accept} if accept else {})})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:  # https URLs only (parse_release)
        return resp.read()


def check_for_update(current: str = __version__, url: str = LATEST_RELEASE_URL,
                     fetch: Callable[..., bytes] = _get) -> Release | None:
    """One request; the latest release when it is newer than ``current``, None when not or when the check fails."""
    try:
        release = parse_release(json.loads(fetch(url, "application/vnd.github+json").decode("utf-8")))
    except Exception as exc:  # offline, rate limited, malformed: quiet, the next start tries again
        log.info("update check failed: %s", exc)
        return None
    return release if release and is_newer(release.version, current) else None


def expected_checksum(text: str) -> str | None:
    """The hash in a ``sha256sum`` line (``<hex>  <name>``)."""
    words = text.split()
    word = words[0].lower() if words else ""
    return word if len(word) == 64 and all(c in "0123456789abcdef" for c in word) else None


def stage(release: Release, dest: Path | None = None, fetch: Callable[..., bytes] = _get) -> Path:
    """Download, verify and unpack ``release`` into the stage folder; returns the unpacked bundle.

    Raises ``RuntimeError`` (nothing is left half-staged) when the release has no archive or checksum for this
    platform, the hash differs or the archive is unsafe.
    """
    if not release.asset_url or not release.checksum_url or not release.asset_name.endswith(".tar.gz"):
        raise RuntimeError("this release has no verifiable download for this platform")
    dest = dest or install_dir().parent / STAGE_DIR
    shutil.rmtree(dest, ignore_errors=True)
    dest.mkdir(parents=True)
    try:
        data = fetch(release.asset_url)
        want = expected_checksum(fetch(release.checksum_url).decode("utf-8", "replace"))
        if want is None or hashlib.sha256(data).hexdigest() != want:
            raise RuntimeError("the download does not match its checksum")
        archive = dest / release.asset_name
        archive.write_bytes(data)
        with tarfile.open(archive) as tar:
            tar.extractall(dest, filter="data")  # refuses links and paths outside dest
        archive.unlink()
        bundle = dest / "tradebot"
        if not (bundle / "tradebot").is_file():
            raise RuntimeError("the archive has no tradebot program")
        (dest / "VERSION").write_text(release.version, encoding="utf-8")
        return bundle
    except Exception:
        shutil.rmtree(dest, ignore_errors=True)
        raise


def apply_pending() -> bool:
    """At startup: swap a staged bundle in for the install dir. True when it did, so the caller restarts."""
    if not can_self_update():
        return False
    current = install_dir()
    stage_dir = current.parent / STAGE_DIR
    old = current.with_name(current.name + OLD_SUFFIX)
    shutil.rmtree(old, ignore_errors=True)  # left from the last swap
    return swap(stage_dir, current, old)


def swap(stage_dir: Path, current: Path, old: Path, running: str = __version__) -> bool:
    bundle = stage_dir / "tradebot"
    try:
        version = (stage_dir / "VERSION").read_text(encoding="utf-8").strip()
    except OSError:
        return False
    if not (bundle / "tradebot").is_file() or not is_newer(version, running):
        shutil.rmtree(stage_dir, ignore_errors=True)  # stale or broken stage
        return False
    try:
        current.rename(old)
        try:
            bundle.rename(current)
        except OSError:
            old.rename(current)  # put the working one back
            raise
    except OSError as exc:
        log.warning("could not install the update: %s", exc)
        return False
    shutil.rmtree(stage_dir, ignore_errors=True)
    return True


def restart() -> None:
    """Start the program again in place of this process, with the same arguments."""
    if getattr(sys, "frozen", False):
        exe = str(install_dir() / Path(sys.executable).name)  # by path: an update may have replaced it
        command = [exe, *sys.argv[1:]]
    else:
        command = [sys.executable, *sys.orig_argv[1:]]
    if sys.platform == "win32":  # execv there starts a second process and doesn't quote spaces
        subprocess.Popen(command)
        sys.exit(0)
    os.execv(command[0], command)
