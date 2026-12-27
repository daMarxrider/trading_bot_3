# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
import logging

from tradebot.gui.ui_scale import CONFIG_KEY, apply, percent, undo


def _apply(config, environ=None, platform="linux"):
    environ = {} if environ is None else environ
    return apply(config, environ, platform), environ


def test_without_a_choice_the_app_keeps_the_size_the_desktop_reports():
    assert _apply({}) == (None, {})
    assert _apply({CONFIG_KEY: "system"}) == (None, {})
    assert _apply({CONFIG_KEY: "100"}) == (None, {})


def test_auto_from_an_older_version_now_means_the_desktops_size():
    assert _apply({CONFIG_KEY: "auto"}) == (None, {})


def test_a_chosen_size_scales_every_monitor_on_every_system():
    for platform in ("linux", "win32", "darwin"):
        assert _apply({CONFIG_KEY: "125"}, platform=platform)[1] == {"QT_SCALE_FACTOR": "1.25"}
    assert _apply({CONFIG_KEY: "90"})[1] == {"QT_SCALE_FACTOR": "0.9"}  # smaller works too
    assert _apply({CONFIG_KEY: 135})[1] == {"QT_SCALE_FACTOR": "1.35"}  # a number in the file


def test_the_users_own_qt_scale_setting_wins():
    assert _apply({CONFIG_KEY: "150"}, {"QT_SCALE_FACTOR": "2"}) == (None, {"QT_SCALE_FACTOR": "2"})
    assert _apply({CONFIG_KEY: "150"}, {"QT_ENABLE_HIGHDPI_SCALING": "0"})[1] == {
        "QT_ENABLE_HIGHDPI_SCALING": "0"}


WAYLAND = {"WAYLAND_DISPLAY": "wayland-1", "DISPLAY": ":1"}  #: a Wayland session with XWayland


def test_a_scaled_app_on_wayland_runs_on_xwayland_where_combo_lists_open_in_place():
    assert _apply({CONFIG_KEY: "150"}, {**WAYLAND, "QT_QPA_PLATFORM": "wayland;xcb"})[1][
        "QT_QPA_PLATFORM"] == "xcb"


def test_an_unscaled_app_or_one_without_xwayland_keeps_its_platform():
    assert _apply({}, dict(WAYLAND)) == (None, WAYLAND)
    assert "QT_QPA_PLATFORM" not in _apply({CONFIG_KEY: "150"}, {"WAYLAND_DISPLAY": "wayland-1"})[1]
    assert "QT_QPA_PLATFORM" not in _apply({CONFIG_KEY: "150"}, {"DISPLAY": ":1"})[1]  # X11


def test_an_unknown_or_out_of_range_value_is_logged_and_read_as_the_desktops_size(caplog):
    with caplog.at_level(logging.WARNING, logger="tradebot.gui.ui_scale"):
        assert percent({CONFIG_KEY: "huge"}) == 100
        assert percent({CONFIG_KEY: "1000"}) == 100
    assert "huge" in caplog.text and "1000" in caplog.text
    assert percent({CONFIG_KEY: "125 %"}) == 125


def test_undo_gives_a_restarted_app_the_environment_from_before():
    environ = {**WAYLAND, "QT_QPA_PLATFORM": "wayland;xcb"}
    before = dict(environ)
    _apply({CONFIG_KEY: "150"}, environ)
    undo(environ)
    assert environ == before
    assert _apply({CONFIG_KEY: "125"}, environ)[1]["QT_SCALE_FACTOR"] == "1.25"  # the new size counts
    undo(environ)


def test_apply_saves_the_size_and_asks_for_a_restart(tmp_path, monkeypatch):
    import pytest

    pytest.importorskip("PyQt6")
    from PyQt6.QtWidgets import QApplication

    from tradebot.config import load_config
    from tradebot.gui.settings import SettingsDialog
    from tradebot.gui.theme import ThemeManager

    app = QApplication.instance() or QApplication([])  # kept: an unreferenced one is deleted at once
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    themes = ThemeManager(user_dir=tmp_path / "themes")
    dialog = SettingsDialog(themes, "dark")
    restarts = []
    dialog.restart_requested.connect(lambda: restarts.append(load_config().get(CONFIG_KEY)))
    box, button = dialog.ui_scale_box, dialog.ui_scale_apply
    assert box.value() == 100 and not button.isEnabled()  # the desktop's size until the user picks one
    box.setValue(115)
    assert button.isEnabled() and CONFIG_KEY not in load_config()  # nothing happens before Apply
    button.click()
    assert restarts == ["115"]
    again = SettingsDialog(themes, "dark")
    assert again.ui_scale_box.value() == 115 and not again.ui_scale_apply.isEnabled()
    again.ui_scale_box.setValue(100)
    again.ui_scale_apply.click()
    assert load_config()[CONFIG_KEY] == "system"
    assert app is QApplication.instance()


def test_a_size_that_cannot_be_saved_does_not_restart(tmp_path, monkeypatch):
    import pytest

    pytest.importorskip("PyQt6")
    from PyQt6.QtWidgets import QApplication

    from tradebot.gui import settings
    from tradebot.gui.theme import ThemeManager

    app = QApplication.instance() or QApplication([])
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setattr(settings, "save_config_value", lambda *a, **k: False)
    dialog = settings.SettingsDialog(ThemeManager(user_dir=tmp_path / "themes"), "dark")
    said, restarts = [], []
    dialog.message.connect(said.append)
    dialog.restart_requested.connect(lambda: restarts.append(1))
    dialog.ui_scale_box.setValue(115)
    dialog.ui_scale_apply.click()
    assert "not saved" in said[-1] and not restarts
    assert app is QApplication.instance()
