# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
import gc
import os

# Forced, not setdefault: a shell that exports QT_QPA_PLATFORM (a Wayland session does) would
# make the GUI tests open real windows, and the compositor's "application not responding"
# dialog fires whenever one blocks the event loop. conftest loads before any Qt import.
os.environ["QT_QPA_PLATFORM"] = "offscreen"
# The CLI's rich console takes its size from COLUMNS/LINES once, when tradebot.cli.main is imported, and keeps it.
# CLI tests set COLUMNS for each call instead, so the size of the terminal pytest started in must not stick: a
# pytest-xdist worker on Linux starts with COLUMNS=80 and LINES=24 already set (#361), which froze the console at
# 80 columns. Drop them before anything imports the CLI.
for _var in ("COLUMNS", "LINES"):
    os.environ.pop(_var, None)

import numpy as np
import pandas as pd
import pytest

# yfinance works out its cache folder with platformdirs when it is first imported, and the CLI imports it lazily.
# Several tests fake sys.platform = "linux"; on Windows, a first import inside one of them makes platformdirs'
# Windows resolver raise NotImplementedError and the command exits with 1 (#361: with pytest-xdist such a module can
# be a worker's first). Import it here, on the real platform.
import yfinance  # noqa: E402, F401


def pytest_addoption(parser):
    parser.addoption("--slow", action="store_true", help="also run the tests marked slow (minutes long)")
    parser.addoption("--contract", action="store_true",
                     help="also run the contract tests that call the real block explorers (#312)")
    parser.addoption("--network", action="store_true",
                     help="also run the contract tests of the real lookup sources (online)")


def pytest_sessionfinish(session):
    """Let background work that GUI tests started (``run_async`` on Qt's global thread pool) finish before Python
    shuts down; a task still running then emits on a signal object that is already gone, which once printed
    "wrapped C/C++ object of type _Signals has been deleted" at the end of a pytest-xdist worker (#361)."""
    import sys
    if "PyQt6.QtCore" in sys.modules:
        from PyQt6.QtCore import QThreadPool
        pool = QThreadPool.globalInstance()  # None when no test made a Qt application
        if pool is not None:
            pool.waitForDone(10_000)


def pytest_collection_modifyitems(config, items):
    """Tests marked ``slow`` only run with ``--slow``, ``contract`` with ``--contract``, ``network`` with ``--network``."""
    for mark, option in (("slow", "--slow"), ("contract", "--contract"), ("network", "--network")):
        if config.getoption(option):
            continue
        skip = pytest.mark.skip(reason=f"{mark}: run with {option}")
        for item in items:
            if mark in item.keywords:
                item.add_marker(skip)


@pytest.fixture(autouse=True)
def _no_wikidata_in_tests(request, monkeypatch):
    """The ISIN lookup asks Wikidata when nothing else covers a security; tests never go online
    (only the ``network`` contract tests do)."""
    if "network" not in request.keywords:
        monkeypatch.setattr("tradebot.isin.wikidata_symbols", lambda isin: [])


def _flush_deferred_deletes(module):
    """deleteLater() is not honoured by a bare processEvents(): destroy those widgets now, in order, not at exit."""
    from PyQt6.QtCore import QEvent
    from PyQt6.QtWidgets import QApplication
    qapp = QApplication.instance()
    if qapp is not None:
        qapp.sendPostedEvents(None, QEvent.Type.DeferredDelete)
        qapp.processEvents()


_application = []  #: the session's QApplication, see _keep_the_application


def _keep_the_application():
    """Keep the first QApplication for the whole session. A GUI module's ``app`` fixture holds the only reference
    to the application it creates, so at the end of that module Qt destroys it and the next GUI module builds a
    new one, without the fonts the first had registered (and a collected QApplication can crash Qt). Which module
    comes first depends on the order, and with pytest-xdist on how the modules are split between workers (#361)."""
    from PyQt6.QtWidgets import QApplication
    app = QApplication.instance()
    if app is not None and not _application:
        _application.append(app)


@pytest.fixture(autouse=True)
def _collect_garbage_between_gui_tests(request):
    """Free reference cycles between GUI tests, never in the middle of one.

    GUI views form cycles (signal lambdas), so the cyclic GC destroys them at an arbitrary
    later moment. When that falls inside Qt's event processing in a later test, Qt can touch
    a half-destroyed widget and segfault. Pausing automatic collection during a GUI test and
    collecting afterwards makes destruction happen at a safe, deterministic point.
    """
    if not hasattr(request.module, "QApplication"):  # only GUI test modules run Qt's event loop
        yield
        return
    _keep_the_application()
    gc.disable()
    try:
        yield
    finally:
        _keep_the_application()  # also one the test made itself
        _flush_deferred_deletes(request.module)
        gc.enable()
        gc.collect()
        _flush_deferred_deletes(request.module)


@pytest.fixture(autouse=True, scope="session")
def _never_the_users_folders(tmp_path_factory):
    """Background work that outlives its test (a chart's name lookup in a thread) runs after the test's own
    monkeypatched folders are restored. Without this it would then read and write the user's real cache and
    config, e.g. take a chart title from ~/.cache/tradebot and leak it into a later test. The per-test fixtures
    below still give every test its own folders."""
    base = tmp_path_factory.mktemp("session-home")
    with pytest.MonkeyPatch.context() as mp:
        for var in ("TRADEBOT_CACHE_DIR", "TRADEBOT_PAIR_STATE_DIR", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "APPDATA",
                    "LOCALAPPDATA"):
            mp.setenv(var, str(base / var.lower()))
        mp.setenv("TRADEBOT_CONFIG", str(base / "config.toml"))
        mp.setenv("TRADEBOT_JOURNAL", str(base / "journal.sqlite"))
        yield


@pytest.fixture(autouse=True)
def _no_symbol_name_lookups(monkeypatch):
    """The chart looks up the instrument's full name online after loading; tests stay offline, and a name found
    by an earlier test (``symbol_name`` keeps them in memory) never shows up in a later one."""
    import tradebot.symbols

    def offline(*args, **kwargs):
        raise ConnectionError("network disabled in tests")

    monkeypatch.setattr(tradebot.symbols, "yahoo_search_http", offline)
    monkeypatch.setattr(tradebot.symbols, "yahoo_chart_name", offline)
    from tradebot.names import NAMES

    tradebot.symbols.symbol_name.cache_clear()
    NAMES.clear()
    yield
    tradebot.symbols.symbol_name.cache_clear()
    NAMES.clear()


#: the smallest control a pointer hits reliably, and one a finger does (touch mode)
MIN_TARGET, MIN_TOUCH_TARGET = 20, 40


def assert_usable(widget, touch: bool = False):
    """A control the user can see and use, wherever the layout puts it: shown on screen (not clipped away or
    covered), its label and icon not cut, and big enough to hit. GUI tests check this instead of positions, orders
    or exact sizes, so a layout change doesn't break them."""
    from PyQt6.QtCore import Qt

    assert widget.isVisibleTo(widget.window()), f"{widget!r} is hidden"
    assert not widget.visibleRegion().isEmpty(), f"{widget!r} is clipped away or covered"
    text = widget.text() if hasattr(widget, "text") else ""
    icon_only = getattr(widget, "toolButtonStyle", lambda: None)() == Qt.ToolButtonStyle.ToolButtonIconOnly
    if text and not icon_only:  # the label is not cut
        shown = text.replace("&&", "&")
        assert widget.fontMetrics().horizontalAdvance(shown) <= widget.width(), f"{widget!r} cuts {text!r}"
    if hasattr(widget, "iconSize") and not widget.icon().isNull():  # nor the icon
        assert widget.iconSize().width() <= widget.width() and widget.iconSize().height() <= widget.height()
    least = MIN_TOUCH_TARGET if touch else MIN_TARGET
    assert min(widget.width(), widget.height()) >= least, f"{widget!r} is too small to hit: {widget.size()}"


def make_ohlc(n: int = 400, seed: int = 0, freq: str = "D") -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    close = 100 * np.exp(np.cumsum(rng.normal(0, 0.02, n)))
    open_ = np.r_[close[0], close[:-1]]
    spread = np.abs(rng.normal(0, 0.01, n)) * close
    high = np.maximum(open_, close) + spread
    low = np.minimum(open_, close) - spread
    idx = pd.date_range("2020-01-01", periods=n, freq=freq, tz="UTC")
    return pd.DataFrame(
        {"open": open_, "high": high, "low": low, "close": close, "volume": rng.uniform(1e3, 1e4, n)}, index=idx
    )


@pytest.fixture
def ohlc() -> pd.DataFrame:
    return make_ohlc()


@pytest.fixture(autouse=True)
def _private_cache_dir(tmp_path_factory, monkeypatch):
    """Each test gets its own empty disk cache (#63), never the user's."""
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path_factory.mktemp("cache")))


@pytest.fixture(autouse=True)
def _private_config(tmp_path_factory, monkeypatch):
    """Each test gets its own (missing) config.toml, never the user's: the chart's watchlists write to it (#67)."""
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path_factory.mktemp("config") / "config.toml"))


@pytest.fixture(autouse=True)
def _private_journal(tmp_path_factory, monkeypatch):
    """Each test gets its own trade journal database (#159), never the user's."""
    monkeypatch.setenv("TRADEBOT_JOURNAL", str(tmp_path_factory.mktemp("journal") / "journal.sqlite"))


@pytest.fixture(autouse=True)
def _private_pair_state(tmp_path_factory, monkeypatch):
    """Each test gets its own folder for the live pair bot's saved pairs (#122), never the user's."""
    monkeypatch.setenv("TRADEBOT_PAIR_STATE_DIR", str(tmp_path_factory.mktemp("pair_bots")))


@pytest.fixture(autouse=True)
def _no_warm_up(monkeypatch):
    """The GUI preloads the watchlist from the network after startup (#63); tests stay offline."""
    try:
        import tradebot.gui.app
    except ImportError:  # no PyQt6
        return
    monkeypatch.setattr(tradebot.gui.app, "warm_up", lambda engine, symbols: None)


@pytest.fixture(autouse=True)
def _no_news_downloads(monkeypatch):
    """The chart's sidebar fetches news for the charted symbol (#41); tests stay offline."""
    import tradebot.news

    monkeypatch.setattr(tradebot.news, "fetch_news", lambda symbols, limit=50, sources=None: [])
    monkeypatch.setattr(tradebot.news, "fetch_news_report", lambda symbols, limit=50, sources=None: ([], {}))


@pytest.fixture(autouse=True)
def _no_calendar_downloads(monkeypatch):
    """The economic calendar feed (#167) is never fetched in tests."""
    import tradebot.economic

    monkeypatch.setattr(tradebot.economic, "fetch_feed", lambda: [])
