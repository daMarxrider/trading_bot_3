# TEMPORARY diagnostics for #361 (xdist workers); removed before merge
import os
import sys
import traceback

import pytest


def _console_state(label):
    from tradebot.cli.main import console
    return (f"{label}: _width={console._width} _height={console._height} size={tuple(console.size)} "
            f"is_terminal={console.is_terminal} dumb={console.is_dumb_terminal} legacy={console.legacy_windows} "
            f"environ_is_os={console._environ is os.environ} file={type(console.file).__name__}")


def test_diag_console():
    from typer.testing import CliRunner
    lines = [f"worker={os.environ.get('PYTEST_XDIST_WORKER')}",
             "env: " + " ".join(f"{k}={os.environ.get(k)!r}" for k in
                                ("COLUMNS", "LINES", "TERM", "FORCE_COLOR", "TTY_COMPATIBLE", "NO_COLOR",
                                 "GITHUB_ACTIONS")),
             f"stdout={sys.stdout!r} isatty={sys.stdout.isatty()} stdin={sys.stdin!r}",
             f"fd sizes: {[_size(fd) for fd in (0, 1, 2)]}",
             _console_state("outside")]
    runner = CliRunner()
    with runner.isolation(env={"COLUMNS": "200"}):
        lines.append(_console_state("in CliRunner COLUMNS=200"))
    pytest.fail("\n".join(lines))


def _size(fd):
    try:
        return tuple(os.get_terminal_size(fd))
    except OSError as exc:
        return repr(exc)


def test_diag_live_inputs(monkeypatch):
    from typer.testing import CliRunner

    from tradebot.cli import main
    monkeypatch.setattr(main, "create_broker", lambda *a, **k: None)
    monkeypatch.setattr(main, "confirm_live_risk", lambda *a, **k: None)
    res = CliRunner().invoke(main.app, ["bot", "run", "BTC/USDT", "sma_cross", "--live", "--stake", "0"])
    tb = "".join(traceback.format_exception(*res.exc_info)) if res.exc_info else ""
    pytest.fail(f"exit={res.exit_code}\noutput={res.output[-1500:]}\ntraceback:\n{tb}")


def test_diag_fonts():
    from PyQt6.QtGui import QFontDatabase
    from PyQt6.QtWidgets import QApplication

    from tradebot.gui import theme
    app = QApplication.instance() or QApplication([])
    before = theme._fonts_loaded
    ids = [(p.name, QFontDatabase.addApplicationFont(str(p))) for p in sorted(theme.FONT_DIR.glob("*.ttf"))]
    fams = QFontDatabase.families()
    pytest.fail(f"app={type(app).__name__} loaded_before={before} ids={ids} plex={'IBM Plex Sans' in fams} "
                f"n_families={len(fams)} appfont={app.font().family()} platform={app.platformName()}")
