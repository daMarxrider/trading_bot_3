# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The update strip and the Updates settings page (#302); no network, no real download."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
from PyQt6.QtCore import QThreadPool  # noqa: E402
from PyQt6.QtWidgets import QApplication, QWidget  # noqa: E402

from .conftest import assert_usable  # noqa: E402
from tradebot import updater  # noqa: E402
from tradebot.config import load_config  # noqa: E402
from tradebot.gui.settings import SettingsDialog  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.gui.updates import UpdateBanner  # noqa: E402

RELEASE = updater.Release("99.0.0", "notes", "https://example.invalid/r", "tradebot-v99-linux-x86_64.tar.gz",
                          "https://example.invalid/a", "https://example.invalid/a.sha256")


@pytest.fixture
def env(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    return QApplication.instance() or QApplication([])


def wait(app):
    QThreadPool.globalInstance().waitForDone(5000)
    app.processEvents()


def shown(banner):
    host = QWidget()
    banner.setParent(host)
    host.resize(1024, 200)
    host.show()
    return host


def test_banner_stays_hidden_when_nothing_newer(env):
    banner = UpdateBanner(fetch=lambda: None)
    host = shown(banner)
    banner.check()
    wait(env)
    assert banner.isHidden() and host


def test_banner_says_so_after_a_manual_check_with_nothing_new(env):
    banner = UpdateBanner(fetch=lambda: None)
    seen = []
    banner.message.connect(seen.append)
    banner.check(manual=True)
    wait(env)
    assert seen and "up to date" in seen[0]


def test_banner_offers_the_release_and_fits_a_small_window(env, monkeypatch):
    monkeypatch.setattr(updater, "can_self_update", lambda: True)
    banner = UpdateBanner(fetch=lambda: RELEASE)
    host = shown(banner)
    banner.check()
    wait(env)
    assert "99.0.0" in banner.text.text()
    for button in (banner.notes, banner.install, banner.later):
        assert_usable(button)
    assert banner.sizeHint().width() <= 1024 and host


def test_install_stages_then_says_when_it_applies(env, monkeypatch):
    monkeypatch.setattr(updater, "can_self_update", lambda: True)
    staged = []
    banner = UpdateBanner(fetch=lambda: RELEASE, stage=staged.append)
    host = shown(banner)
    banner.check()
    wait(env)
    banner.install.click()
    wait(env)
    assert host and staged == [RELEASE] and "next time" in banner.text.text() and banner.install.isHidden()


def test_auto_update_stages_without_a_click(env, monkeypatch):
    monkeypatch.setattr(updater, "can_self_update", lambda: True)
    from tradebot.config import save_config_value
    save_config_value("update_auto", True)
    staged = []
    banner = UpdateBanner(fetch=lambda: RELEASE, stage=staged.append)
    host = shown(banner)
    banner.check()
    wait(env)
    wait(env)
    assert staged == [RELEASE] and host


def test_failed_download_is_reported_not_raised(env, monkeypatch):
    monkeypatch.setattr(updater, "can_self_update", lambda: True)

    def boom(release):
        raise RuntimeError("the download does not match its checksum")

    banner = UpdateBanner(fetch=lambda: RELEASE, stage=boom)
    host = shown(banner)
    banner.check()
    wait(env)
    banner.install.click()
    wait(env)
    assert "checksum" in banner.text.text() and host


def test_without_self_update_only_the_notice_and_page_show(env, monkeypatch):
    monkeypatch.setattr(updater, "can_self_update", lambda: False)
    banner = UpdateBanner(fetch=lambda: RELEASE)
    host = shown(banner)
    banner.check()
    wait(env)
    assert banner.install.isHidden() and not banner.notes.isHidden() and host


def test_settings_page_saves_both_toggles(env, tmp_path):
    dlg = SettingsDialog(ThemeManager(user_dir=tmp_path / "themes"), "graphite", embedded=True)
    dlg.update_check_box.setChecked(False)
    dlg.update_auto_box.setEnabled(True)
    dlg.update_auto_box.setChecked(True)
    conf = load_config()
    assert conf["update_check"] is False and conf["update_auto"] is True
    asked = []
    dlg.update_check_requested.connect(lambda: asked.append(1))
    dlg.show_page("Updates")
    dlg.update_check_requested.emit()
    assert asked == [1]
