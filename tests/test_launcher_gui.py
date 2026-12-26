# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The app-launcher strip of a downloaded build (#436); the menu is a temporary folder or a fake, never the real one."""

import os
import sys
import threading

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
from PyQt6.QtCore import QThreadPool  # noqa: E402
from PyQt6.QtWidgets import QApplication, QWidget  # noqa: E402

from .conftest import assert_usable  # noqa: E402
from tradebot import desktop  # noqa: E402
from tradebot.config import load_config  # noqa: E402
from tradebot.gui import launcher  # noqa: E402
from tradebot.gui.launcher import CONFIG_KEY, LauncherBanner  # noqa: E402

linux_only = pytest.mark.skipif(not sys.platform.startswith("linux"), reason="Linux only")


@pytest.fixture
def env(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    return QApplication.instance() or QApplication([])


class Menu:
    """A fake launcher; ``found`` is what the check answers, ``broken`` makes the file work fail."""

    def __init__(self, found, broken=None):
        self.found, self.broken, self.calls, self.offers, self.threads = found, broken, [], [], set()

    def check(self, offer):
        self.offers.append(offer)
        return self.found if offer or self.found not in ("ask", "add") else ""

    def _work(self, name):
        self.threads.add(threading.current_thread())
        self.calls.append(name)
        if self.broken:
            raise self.broken

    def add(self):
        self._work("add")

    def remove(self):
        self._work("remove")


def wait(app):
    for _ in range(3):  # a check can start the adding
        QThreadPool.globalInstance().waitForDone(5000)
        app.processEvents()


def started(app, menu, windows=False):
    """A banner in a window of the page area's smallest width, after its check; ``.said`` holds the status lines."""
    banner = LauncherBanner(check=menu.check, add=menu.add, remove=menu.remove)
    banner._windows, banner._place = windows, "Start menu" if windows else "app launcher"
    banner.said = []
    banner.message.connect(banner.said.append)
    banner.host = QWidget()
    banner.setParent(banner.host)
    banner.host.resize(1024 - 192, 200)
    banner.host.show()
    banner.start()
    wait(app)
    return banner


def buttons(banner):
    return [b for b in (banner.add, banner.undo, banner.later, banner.never) if not b.isHidden()]


def test_linux_asks_and_adds_only_after_a_click(env):
    menu = Menu("ask")
    banner = started(env, menu)
    assert banner.text.text() == "Add tradebot to your app launcher?" and menu.calls == []
    assert buttons(banner) == [banner.add, banner.later, banner.never]
    for button in buttons(banner):
        assert_usable(button)
    assert banner.sizeHint().width() <= 1024 - 192
    banner.add.click()
    wait(env)
    assert menu.calls == ["add"] and banner.isHidden() and "now in your app launcher" in banner.said[0]
    assert threading.main_thread() not in menu.threads


def test_not_now_asks_again_at_the_next_start(env):
    menu = Menu("ask")
    banner = started(env, menu)
    banner.later.click()
    assert banner.isHidden() and CONFIG_KEY not in load_config()
    assert not started(env, menu).isHidden() and menu.calls == []


def test_dont_ask_again_is_remembered(env):
    menu = Menu("ask")
    banner = started(env, menu)
    banner.never.click()
    assert banner.isHidden() and load_config()[CONFIG_KEY] is False
    assert started(env, menu).isHidden() and menu.offers == [True, False] and menu.calls == []


def test_dont_ask_again_says_so_when_it_cannot_be_saved(env, monkeypatch):
    monkeypatch.setattr(launcher, "save_config_value", lambda *a: False)
    banner = started(env, Menu("ask"))
    banner.never.click()
    assert banner.isHidden() and "could not be saved" in banner.said[0]


@pytest.mark.parametrize("windows", [True, False])
def test_nothing_shows_when_there_is_nothing_to_do(env, windows):
    for found in ("", "present"):
        menu = Menu(found)
        banner = started(env, menu, windows)
        assert banner.isHidden() and banner.said == [] and menu.calls == []


def test_windows_adds_without_asking_and_undo_is_final(env):
    menu = Menu("add")
    banner = started(env, menu, windows=True)
    assert menu.calls == ["add"] and "added to your Start menu" in banner.text.text()
    assert buttons(banner) == [banner.undo, banner.later] and banner.later.text() == "Close"
    banner.undo.click()
    wait(env)
    assert menu.calls == ["add", "remove"] and banner.isHidden() and "not be added again" in banner.said[0]
    assert started(env, menu, windows=True).isHidden() and menu.calls == ["add", "remove"]


def test_windows_does_not_add_again_what_the_user_removed_from_the_menu(env):
    started(env, Menu("add"), windows=True).later.click()
    menu = Menu("add")
    assert started(env, menu, windows=True).isHidden() and menu.calls == []


def test_windows_remembers_an_entry_made_by_the_installer(env):
    started(env, Menu("present"), windows=True)
    assert load_config()[CONFIG_KEY] is False


def test_linux_entry_that_exists_changes_no_settings(env):
    started(env, Menu("present"))
    assert CONFIG_KEY not in load_config()


def test_a_renewed_entry_is_one_status_line(env):
    banner = started(env, Menu("renewed"))
    assert banner.isHidden() and "new folder" in banner.said[0]


@pytest.mark.parametrize("windows", [True, False])
def test_a_failed_add_is_a_short_message_that_fits(env, windows):
    error = RuntimeError("no permission to write /" + "long-folder-name/" * 20)
    error.__cause__ = PermissionError(13, "Permission denied", "/x")
    menu = Menu("add" if windows else "ask", error)
    banner = started(env, menu, windows)
    if not windows:
        banner.add.click()
        wait(env)
    assert banner.text.text().endswith(": Permission denied") and "long-folder-name" in banner.text.toolTip()
    assert banner.minimumSizeHint().width() <= 1024 - 192 and CONFIG_KEY not in load_config()
    menu.broken = None
    banner.add.click()  # Try again
    wait(env)
    assert menu.calls == ["add", "add"]


def test_a_failed_undo_can_be_tried_again(env):
    menu = Menu("add")
    banner = started(env, menu, windows=True)
    menu.broken = OSError(30, "Read-only file system")
    banner.undo.click()
    wait(env)
    assert "could not be removed: Read-only file system" in banner.text.text() and banner.undo.isEnabled()


def test_a_failed_check_is_a_status_line(env):
    def boom(offer):
        raise RuntimeError("%APPDATA% is not set")

    menu = Menu("")
    menu.check = boom
    banner = started(env, menu)
    assert banner.isHidden() and "%APPDATA% is not set" in banner.said[0]


@linux_only
def test_the_whole_way_on_linux_with_real_files(env, tmp_path, monkeypatch):
    program = tmp_path / "tb" / "tradebot"
    program.parent.mkdir()
    program.write_text("")
    monkeypatch.setenv("XDG_DATA_HOME", str(tmp_path / "xdg"))
    monkeypatch.setenv("XDG_DATA_DIRS", str(tmp_path / "sys"))
    monkeypatch.setattr(desktop, "refresh_caches", lambda base: None)
    real = Menu("")
    real.check, real.add, real.remove = desktop.first_start, desktop.install, desktop.uninstall
    assert started(env, real).isHidden()  # not frozen: no question
    monkeypatch.setattr(desktop.sys, "frozen", True, raising=False)
    monkeypatch.setattr(desktop.sys, "executable", str(program))
    banner = started(env, real)
    banner.add.click()
    wait(env)
    entry = tmp_path / "xdg" / "applications" / "tradebot.desktop"
    assert desktop.exec_argv(entry) == [str(program), "gui"]
    assert started(env, real).isHidden()
