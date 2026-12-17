# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
import logging

from tradebot.gui.ui_scale import CONFIG_KEY, Screen, apply, auto_factor

UHD_28 = Screen("DP-3", 3840, 2160, 610.0, 1.0)  #: a 28" 4K monitor at scale 1 (158 ppi)
FHD_24 = Screen("HDMI-1", 1920, 1080, 531.0, 1.0)  #: a 24" 1080p monitor (92 ppi)
LAPTOP_13 = Screen("eDP-1", 1920, 1080, 294.0, 1.0)  #: a 13" 1080p laptop panel (166 ppi)


def test_auto_gives_a_4k_monitor_at_scale_1_the_designed_size_in_quarter_steps():
    assert auto_factor(UHD_28) == 1.5  # 158 / 96 = 1.65, rounded down


def test_auto_never_shrinks_a_low_density_monitor():
    assert auto_factor(FHD_24) == 1.0


def test_auto_leaves_at_least_1280x800_of_a_small_dense_screen():
    assert auto_factor(LAPTOP_13) == 1.25  # 1.73 by density, but 1080 / 1.25 = 864 rows left


def test_auto_keeps_the_scale_of_a_monitor_the_desktop_already_scales():
    assert auto_factor(Screen("DP-3", 2560, 1440, 610.0, 1.5)) == 1.0


def test_auto_ignores_a_monitor_that_reports_no_or_an_impossible_size():
    assert auto_factor(Screen("HDMI-A-1", 3840, 2160, 0.0, 1.0)) == 1.0
    assert auto_factor(Screen("HDMI-A-1", 3840, 2160, 160.0, 1.0)) == 1.0  # 610 ppi: a TV's EDID


def _apply(config, environ=None, platform="linux", screens=(UHD_28, FHD_24)):
    environ = {} if environ is None else environ
    return apply(config, environ, platform, lambda: list(screens)), environ


def test_auto_on_linux_sets_a_factor_per_monitor():
    _, env = _apply({})
    assert env == {"QT_SCREEN_SCALE_FACTORS": "DP-3=1.5;HDMI-1=1"}


def test_auto_sets_nothing_when_no_monitor_needs_it():
    assert _apply({}, screens=(FHD_24,)) == (None, {})


def test_auto_leaves_windows_and_macos_to_the_system():
    assert _apply({}, platform="win32") == (None, {})
    assert _apply({}, platform="darwin") == (None, {})


def test_a_percentage_scales_every_monitor_on_every_system():
    _, env = _apply({CONFIG_KEY: "125"}, platform="win32")
    assert env == {"QT_SCALE_FACTOR": "1.25"}
    assert _apply({CONFIG_KEY: "100"}) == (None, {})  # the system's own size


def test_the_users_own_qt_scale_setting_wins():
    assert _apply({CONFIG_KEY: "150"}, {"QT_SCALE_FACTOR": "2"}) == (None, {"QT_SCALE_FACTOR": "2"})
    assert _apply({}, {"QT_ENABLE_HIGHDPI_SCALING": "0"})[1] == {"QT_ENABLE_HIGHDPI_SCALING": "0"}


WAYLAND = {"WAYLAND_DISPLAY": "wayland-1", "DISPLAY": ":1"}  #: a Wayland session with XWayland


def test_a_scaled_app_on_wayland_runs_on_xwayland_where_combo_lists_open_in_place():
    assert _apply({}, dict(WAYLAND))[1]["QT_QPA_PLATFORM"] == "xcb"
    assert _apply({CONFIG_KEY: "150"}, {**WAYLAND, "QT_QPA_PLATFORM": "wayland;xcb"})[1][
        "QT_QPA_PLATFORM"] == "xcb"


def test_an_unscaled_app_or_one_without_xwayland_keeps_its_platform():
    assert _apply({CONFIG_KEY: "100"}, dict(WAYLAND)) == (None, WAYLAND)
    assert "QT_QPA_PLATFORM" not in _apply({}, {"WAYLAND_DISPLAY": "wayland-1"})[1]
    assert "QT_QPA_PLATFORM" not in _apply({}, {"DISPLAY": ":1"})[1]  # X11: already right


def test_an_unknown_value_is_logged_and_treated_as_auto(caplog):
    with caplog.at_level(logging.WARNING, logger="tradebot.gui.ui_scale"):
        _, env = _apply({CONFIG_KEY: "huge"})
    assert "huge" in caplog.text
    assert env == {"QT_SCREEN_SCALE_FACTORS": "DP-3=1.5;HDMI-1=1"}


def test_the_settings_save_the_chosen_size_and_say_it_applies_after_a_restart(tmp_path, monkeypatch):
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
    messages = []
    dialog.message.connect(messages.append)
    box = dialog.ui_scale_box
    assert box.currentData() == "auto"  # the default
    box.setCurrentIndex(box.findData("150"))
    assert load_config()[CONFIG_KEY] == "150" and "restart" in messages[-1]
    assert SettingsDialog(themes, "dark").ui_scale_box.currentData() == "150"  # shown as saved
    assert app is QApplication.instance()
