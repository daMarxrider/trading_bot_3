# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
import gc
import importlib.util
import os
from pathlib import Path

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

from tests import chart_tips  # noqa: E402

_HAS_PYQTGRAPH = all(importlib.util.find_spec(m) for m in ("PyQt6", "pyqtgraph"))


def pytest_addoption(parser):
    parser.addoption("--slow", action="store_true", help="also run the tests marked slow (minutes long)")
    parser.addoption("--contract", action="store_true",
                     help="also run the contract tests that call the real block explorers (#312)")
    parser.addoption("--network", action="store_true",
                     help="also run the contract tests of the real lookup sources (online)")


def _chart_tips_state() -> dict:
    """What this process saw of the chart tooltips (:mod:`tests.chart_tips`)."""
    return {"checked": sorted(chart_tips.CHECKED), "sites": sorted(chart_tips.SITES)}


_worker_states: list[dict] = []  #: the same from each pytest-xdist worker, on the controller
_workers: list[str] = []  #: the pytest-xdist workers that started
_collected: set[str] = set()  #: the test ids collected (by the workers, with pytest-xdist)
_ran: set[str] = set()  #: the test ids that reported a result
_skipped_files: set[str] = set()  #: test files whose collection was skipped as a whole


def _file_of(nodeid: str) -> str:
    return Path(nodeid.split("::")[0]).name


@pytest.hookimpl(optionalhook=True)
def pytest_testnodeready(node):
    _workers.append(node.gateway.id)


@pytest.hookimpl(optionalhook=True)
def pytest_testnodedown(node, error):
    state = getattr(node, "workeroutput", {}).get("chart_tips")
    if state:
        _worker_states.append(state)


@pytest.hookimpl(optionalhook=True)
def pytest_xdist_node_collection_finished(node, ids):
    _collected.update(ids)


def pytest_runtest_logreport(report):
    _ran.add(report.nodeid)


def pytest_collectreport(report):
    if report.skipped and report.nodeid:
        _skipped_files.add(_file_of(report.nodeid))


def _require_every_chart_checked(session, exitstatus):
    """On a full run, every chart and every line-drawing call in the GUI source must have been
    drawn with data by some test and passed the tooltip check (:mod:`tests.chart_tips`); a run
    that leaves tests out (selected, stopped early, collect only) can't know, and says nothing;
    nor can one without the GUI installed."""
    if not _HAS_PYQTGRAPH:
        return
    collected = _collected if _workers else {item.nodeid for item in session.items}
    run = chart_tips.Run(
        option=session.config.option, exitstatus=exitstatus,
        every_file={p.name for p in Path(__file__).parent.glob("test_*.py")},
        collected=collected, ran=_ran, files={_file_of(i) for i in collected} | _skipped_files,
        workers=len(_workers), states=len(_worker_states))
    if chart_tips.partial_reason(run):
        return
    states = _worker_states if _workers else [_chart_tips_state()]
    known, unnamed = chart_tips.source_charts()
    sites = chart_tips.line_sites()
    missing = chart_tips.verdict(states, known, sites, unnamed)
    writer = session.config.get_terminal_writer()
    if missing:
        writer.line("\nChart tooltips unchecked: no test drew these with data (add a test that "
                    "does):\n  " + "\n  ".join(missing), red=True)
        session.exitstatus = pytest.ExitCode.TESTS_FAILED
    else:
        writer.line(f"\nChart tooltips: all {len(known)} charts and {len(sites)} line-drawing "
                    "calls verified", green=True)


def pytest_sessionfinish(session, exitstatus):
    if hasattr(session.config, "workeroutput"):  # an xdist worker: the controller decides
        session.config.workeroutput["chart_tips"] = _chart_tips_state()
    else:
        _require_every_chart_checked(session, exitstatus)
    _wait_for_background_work()


def _wait_for_background_work():
    """Let background work that GUI tests started (``run_async`` on Qt's global thread pool) finish before Python
    shuts down; a task still running then emits on a signal object that is already gone, which once printed
    "wrapped C/C++ object of type _Signals has been deleted" at the end of a pytest-xdist worker (#361)."""
    import sys
    if "PyQt6.QtCore" in sys.modules:
        from PyQt6.QtCore import QThreadPool
        pool = QThreadPool.globalInstance()  # None when no test made a Qt application
        if pool is not None and not pool.waitForDone(10_000):
            # too late for a test failure; say it on stderr, which also reaches the log from an xdist worker
            sys.__stderr__.write(f"\nWARNING: {pool.activeThreadCount()} background task(s) of the GUI tests still "
                                 "running 10 s after the session ended; a test left work behind (#361)\n")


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


_session_app = []  #: the session's QApplication, see _one_application_per_session


@pytest.fixture(autouse=True, scope="module")
def _one_application_per_session(request, tmp_path_factory):
    """One QApplication for the whole session, restyled with the default theme at the start of every GUI module.

    A GUI module's ``app`` fixture would otherwise hold the only reference to the application it creates, so Qt
    destroys it at the end of that module and the next module builds a new one, without the fonts the first had
    registered (and a collected QApplication can crash Qt). With pytest-xdist, which module comes first in a worker
    depends on the split (#361). Sharing it means one module's theme or touch styling would reach the next one's
    size checks, so each GUI module starts from the default theme (Graphite, no touch) and no active manager.
    Restyled, not cleared: switching the application stylesheet to empty deletes Qt's style-sheet style while
    widgets left over from earlier tests still point at it, and the next theme change crashed in setStyleSheet.
    Runs before the module's own fixtures, which then find this application."""
    if not hasattr(request.module, "QApplication"):  # only GUI test modules use Qt
        yield
        return
    from PyQt6.QtWidgets import QApplication

    from tradebot.gui.theme import ThemeManager
    if not _session_app:
        _session_app.append(QApplication.instance() or QApplication([]))
    ThemeManager(user_dir=tmp_path_factory.mktemp("themes")).apply("graphite")
    ThemeManager.active = None
    yield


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
    gc.disable()
    try:
        yield
    finally:
        _flush_deferred_deletes(request.module)
        gc.enable()
        gc.collect()
        _flush_deferred_deletes(request.module)


@pytest.fixture(autouse=True, scope="session")
def _record_chart_sites():
    """Tag every chart and line from the start of the session with the GUI call that made it, and
    let :class:`tests.chart_tips.Watch` see what is drawn (:func:`tests.chart_tips.record_sites`)."""
    if _HAS_PYQTGRAPH:
        chart_tips.record_sites()


@pytest.fixture(autouse=True)
def _chart_tooltips(_record_chart_sites, _collect_garbage_between_gui_tests):
    """Every app chart a test created or changed must give each of its lines a descriptive tooltip
    entry, on the data the test drew (:mod:`tests.chart_tips`). It asks for the garbage fixture, so
    it ends before that one destroys the test's widgets; a chart the test (or one of its fixtures)
    closes or deletes is checked as that happens (:class:`tests.chart_tips.Watch`)."""
    if not _HAS_PYQTGRAPH:
        yield
        return
    watch = chart_tips.Watch().start()
    yield
    problems = watch.finish()
    if problems:
        pytest.fail("chart tooltips:\n" + "\n".join(problems), pytrace=False)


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


@pytest.fixture(autouse=True)
def _no_company_downloads(monkeypatch):
    """The Company page (#435) loads the charted symbol when it's shown; tests stay offline."""
    import tradebot.company

    def offline(*_):
        raise OSError("offline in tests")

    monkeypatch.setattr(tradebot.company, "fetch_raw", offline)
    monkeypatch.setattr(tradebot.company, "fetch_more", offline)


@pytest.fixture(autouse=True)
def _no_market_downloads(monkeypatch):
    """The Start page (#440) asks for prices when it's shown; tests stay offline."""
    import tradebot.markets

    def offline(*_, **__):
        raise OSError("offline in tests")

    monkeypatch.setattr(tradebot.markets, "fetch", offline)
    monkeypatch.setattr(tradebot.markets, "fetch_quotes", offline)


def touch_press(widget, pos, kind=None):
    """A press (or ``kind``, e.g. a release) by a finger on a touchscreen at ``pos`` in ``widget``, sent to its
    window: that's where real touch input arrives. Send the release too, or Qt keeps the button down."""
    from PyQt6.QtCore import QEvent, QPointF, Qt
    from PyQt6.QtGui import QInputDevice, QMouseEvent, QPointingDevice
    from PyQt6.QtWidgets import QApplication

    kind = kind or QEvent.Type.MouseButtonPress
    device = QPointingDevice("finger", 1, QInputDevice.DeviceType.TouchScreen, QPointingDevice.PointerType.Finger,
                             QInputDevice.Capability.Position, 1, 0)
    local = QPointF(widget.mapTo(widget.window(), pos))
    event = QMouseEvent(kind, local, QPointF(widget.mapToGlobal(pos)), Qt.MouseButton.LeftButton,
                        Qt.MouseButton.LeftButton if kind == QEvent.Type.MouseButtonPress else Qt.MouseButton.NoButton,
                        Qt.KeyboardModifier.NoModifier, device)
    QApplication.sendEvent(widget.window().windowHandle(), event)


def wait_for(condition, timeout_ms=10000):
    """Poll until ``condition()`` holds (PyQt6's QTest has no qWaitFor); returns whether it did."""
    from PyQt6.QtTest import QTest

    waited = 0
    while not condition() and waited < timeout_ms:
        QTest.qWait(20)
        waited += 20
    return condition()
