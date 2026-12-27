# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The update check and self-update core (#302); the network is always a fake."""

import hashlib
import io
import json
import tarfile

import pytest

from tradebot import updater


def release_json(tag="v2.30.0", key="linux-x86_64", sums=True, **extra):
    name = f"tradebot-{tag}-{key}.tar.gz"
    base = "https://github.com/x/releases/download/" + tag
    assets = [{"name": name, "browser_download_url": f"{base}/{name}"}]
    if sums:
        assets.append({"name": name + ".sha256", "browser_download_url": f"{base}/{name}.sha256"})
    return {"tag_name": tag, "body": "notes", "html_url": "https://github.com/x/releases/tag/" + tag,
            "assets": assets, **extra}


def bundle_tar(version_file=True) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        if version_file:
            body = b"#!/bin/sh\n"
            info = tarfile.TarInfo("tradebot/tradebot")
            info.size = len(body)
            info.mode = 0o755
            tar.addfile(info, io.BytesIO(body))
    return buf.getvalue()


@pytest.mark.parametrize("text, parsed", [("v2.27.1", [2, 27, 1]), ("2.28", [2, 28]), ("V1.0.0-rc1+b", [1, 0, 0]),
                                          ("", None), ("v2..1", None), ("latest", None)])
def test_parse_version(text, parsed):
    assert updater.parse_version(text) == parsed


@pytest.mark.parametrize("candidate, current, newer", [("2.28", "2.27.9", True), ("2.28", "2.28.0", False),
                                                       ("v2.28.1", "2.28", True), ("2.9", "2.10", False),
                                                       ("junk", "1.0", False)])
def test_is_newer_matches_the_android_updater(candidate, current, newer):
    assert updater.is_newer(candidate, current) is newer


def test_parse_release_picks_this_platforms_archive_and_checksum():
    rel = updater.parse_release(release_json(), key="linux-x86_64")
    assert rel.version == "2.30.0" and rel.asset_name.endswith("linux-x86_64.tar.gz") and rel.checksum_url.endswith(".sha256")
    other = updater.parse_release(release_json(), key="windows-x86_64")
    assert other.asset_url == "" and other.version == "2.30.0"  # still worth a notice


@pytest.mark.parametrize("extra", [{"draft": True}, {"prerelease": True}, {"tag_name": "nightly"}])
def test_drafts_prereleases_and_untagged_are_ignored(extra):
    assert updater.parse_release({**release_json(), **extra}) is None


def test_check_returns_only_a_newer_release():
    def fetch(url, accept=None):
        return json.dumps(release_json("v2.30.0")).encode()

    assert updater.check_for_update("2.29.0", fetch=fetch).version == "2.30.0"
    assert updater.check_for_update("2.30.0", fetch=fetch) is None


def test_check_fails_quietly_offline_and_on_garbage():
    def offline(url, accept=None):
        raise OSError("no network")

    assert updater.check_for_update("1.0", fetch=offline) is None
    assert updater.check_for_update("1.0", fetch=lambda url, accept=None: b"<html>") is None


def stage_with(tmp_path, data, checksum, **kw):
    rel = updater.parse_release(release_json(**kw), key="linux-x86_64")
    files = {rel.asset_url: data, rel.checksum_url: f"{checksum}  {rel.asset_name}\n".encode()}
    return rel, lambda url, accept=None: files[url]


def test_stage_verifies_and_unpacks(tmp_path):
    data = bundle_tar()
    rel, fetch = stage_with(tmp_path, data, hashlib.sha256(data).hexdigest())
    bundle = updater.stage(rel, tmp_path / "stage", fetch)
    assert (bundle / "tradebot").is_file() and (tmp_path / "stage" / "VERSION").read_text(encoding="utf-8") == "2.30.0"


def test_stage_refuses_a_wrong_checksum_and_leaves_nothing(tmp_path):
    rel, fetch = stage_with(tmp_path, bundle_tar(), "0" * 64)
    with pytest.raises(RuntimeError, match="checksum"):
        updater.stage(rel, tmp_path / "stage", fetch)
    assert not (tmp_path / "stage").exists()


def test_stage_refuses_a_release_without_checksum(tmp_path):
    rel = updater.parse_release(release_json(sums=False), key="linux-x86_64")
    with pytest.raises(RuntimeError, match="verifiable"):
        updater.stage(rel, tmp_path / "stage", lambda url, accept=None: b"")


def test_stage_refuses_an_archive_that_escapes(tmp_path):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        info = tarfile.TarInfo("../evil")
        info.size = 1
        tar.addfile(info, io.BytesIO(b"x"))
    data = buf.getvalue()
    rel, fetch = stage_with(tmp_path, data, hashlib.sha256(data).hexdigest())
    with pytest.raises(tarfile.TarError):
        updater.stage(rel, tmp_path / "stage", fetch)
    assert not (tmp_path / "evil").exists() and not (tmp_path / "stage").exists()


def layout(tmp_path, staged_version):
    current = tmp_path / "tradebot"
    current.mkdir()
    (current / "tradebot").write_text("old", encoding="utf-8")
    stage_dir = tmp_path / updater.STAGE_DIR
    (stage_dir / "tradebot").mkdir(parents=True)
    (stage_dir / "tradebot" / "tradebot").write_text("new", encoding="utf-8")
    (stage_dir / "VERSION").write_text(staged_version, encoding="utf-8")
    return stage_dir, current, tmp_path / "tradebot.old"


def test_swap_installs_a_newer_stage(tmp_path):
    stage_dir, current, old = layout(tmp_path, "2.30.0")
    assert updater.swap(stage_dir, current, old, running="2.29.0")
    assert (current / "tradebot").read_text(encoding="utf-8") == "new"
    assert (old / "tradebot").read_text(encoding="utf-8") == "old" and not stage_dir.exists()


def test_swap_drops_a_stage_that_is_not_newer(tmp_path):
    stage_dir, current, old = layout(tmp_path, "2.29.0")
    assert not updater.swap(stage_dir, current, old, running="2.29.0")
    assert (current / "tradebot").read_text(encoding="utf-8") == "old" and not stage_dir.exists()


def test_the_macos_disk_image_is_not_taken_for_the_archive():
    base = "https://github.com/x/releases/download/v2.30.0/"
    names = [f"tradebot-v2.30.0-macos-arm64.{ext}" for ext in ("dmg", "dmg.sha256", "zip", "zip.sha256")]
    data = {"tag_name": "v2.30.0", "assets": [{"name": n, "browser_download_url": base + n} for n in names]}
    release = updater.parse_release(data, "macos-arm64")
    assert release.asset_name == names[2] and release.checksum_url == base + names[3]


def test_a_restart_runs_the_same_command_again(monkeypatch):
    ran = []
    monkeypatch.setattr(updater.os, "execv", lambda exe, args: ran.append((exe, args)))
    monkeypatch.setattr(updater.sys, "platform", "linux")
    monkeypatch.setattr(updater.sys, "executable", "/opt/tradebot/tradebot")
    monkeypatch.setattr(updater.sys, "orig_argv", ["python", "/venv/bin/tradebot", "gui"])
    monkeypatch.setattr(updater.sys, "argv", ["tradebot", "gui"])
    monkeypatch.delattr(updater.sys, "frozen", raising=False)
    updater.restart()  # from source: the interpreter, then the script and its arguments
    assert ran.pop() == ("/opt/tradebot/tradebot", ["/opt/tradebot/tradebot", "/venv/bin/tradebot", "gui"])
    monkeypatch.setattr(updater.sys, "frozen", True, raising=False)
    monkeypatch.setattr(updater, "install_dir", lambda: updater.Path("/opt/tradebot"))
    updater.restart()  # the binary: itself and its arguments
    exe = str(updater.Path("/opt/tradebot") / "tradebot")
    assert ran.pop() == (exe, [exe, "gui"])


def test_a_restart_on_windows_starts_a_new_process(monkeypatch):
    ran = []
    monkeypatch.setattr(updater.subprocess, "Popen", ran.append)
    monkeypatch.setattr(updater.sys, "platform", "win32")
    monkeypatch.setattr(updater.sys, "executable", r"C:\Program Files\py\python.exe")
    monkeypatch.setattr(updater.sys, "orig_argv", ["python", "tradebot", "gui"])
    monkeypatch.delattr(updater.sys, "frozen", raising=False)
    with pytest.raises(SystemExit):
        updater.restart()
    assert ran == [[r"C:\Program Files\py\python.exe", "tradebot", "gui"]]
