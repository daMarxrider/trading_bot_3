# SPDX-License-Identifier: GPL-3.0-or-later
"""A gallery of the real app for design reviews: every desktop page in each theme and size, and
optionally every Android screen from an emulator, on one HTML page that also links the mockups.
Open it in Impeccable Live (``/impeccable live``) to point at any screen and ask for changes.

    PYTHONPATH=$PWD/src .venv/bin/python scripts/design_gallery.py
    PYTHONPATH=$PWD/src .venv/bin/python scripts/design_gallery.py --android emulator-5554

Writes ``mockups/gallery/`` (``mockups/`` is local, not published: #198). The screenshots show
your own watchlists and settings, so keep them local too. The desktop app runs offscreen on a
copy of your settings, so the gallery never changes them; pages that load data from the network
get ``--wait`` seconds. Android: only an emulator (a phone shows your notifications); the app's
own theme is used, the device's settings are never touched.
"""

from __future__ import annotations

import argparse
import html
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "mockups" / "gallery"
SIZES = ((1440, 900), (1024, 640))
THEMES = ("graphite", "paper", "liquid", "rune")
#: the Android app's pages: the bottom-bar group, then the tab
ANDROID_PAGES = (
    [("Markets", t) for t in ("Chart", "Company", "Screener", "Scanner", "Pairs", "News", "Calendar")]
    + [("Strategies", t) for t in ("Backtest", "Evolve", "Basket", "Scripts")]
    + [("Account", t) for t in ("Bots", "Portfolio", "Journal")]
)


def slug(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


# -- desktop -------------------------------------------------------------------------------------


def _shot(out: Path, theme: str, name: str, size: str, widget) -> dict:
    w = size.split("x")[0]
    file = out / "desktop" / f"{theme}-{w}-{slug(name)}.png"
    file.parent.mkdir(parents=True, exist_ok=True)
    widget.grab().save(str(file))
    return {"platform": "desktop", "page": name, "theme": theme, "size": size,
            "file": file.relative_to(out).as_posix()}


def capture_desktop(out: Path, themes: tuple[str, ...], wait: float) -> list[dict]:
    """Every page of the main window per theme and size, and the Alerts and About dialogs;
    returns the shots for the index."""
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    from PyQt6.QtWidgets import QApplication, QPushButton

    from tradebot.algorithms.combo import load_combos
    from tradebot.config import Settings, os_config_dir
    from tradebot.core.registry import load_plugins
    from tradebot.gui import app as gui
    from tradebot.gui.theme import ThemeManager, load_fonts

    app = QApplication.instance() or QApplication([])
    load_plugins()
    load_combos()
    load_fonts()
    real = os_config_dir() / "settings.json"
    tmp = Path(tempfile.mkdtemp()) / "settings.json"
    if real.is_file():
        shutil.copy(real, tmp)  # the app's own state, on a copy it may change freely

    def settle(seconds: float):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            app.processEvents()
            time.sleep(0.05)

    shots = []
    for theme in themes:
        window = gui.MainWindow(ThemeManager(), theme, Settings(tmp))
        window.show()
        # the pages: the checkable rail buttons (Alerts and About open modal dialogs instead)
        pages = [b for b in window.findChildren(QPushButton, "Nav") if b.isCheckable()]
        settle(wait)  # the first page loads its candles
        for button in pages:
            button.click()  # as a user does: the rail shows the page as current
            settle(1.0)
            for w, h in SIZES:
                window.resize(w, h)
                settle(0.5)
                shots.append(_shot(out, theme, button.text(), f"{w}x{h}", window))
            print(f"desktop {theme}: {button.text()}", flush=True)
        dialogs = (("Alerts", gui.AlertsDialog(window)), ("About", gui.AboutDialog(window)))
        for name, dialog in dialogs:
            dialog.show()  # not exec(): that would wait for a click offscreen
            settle(1.0)
            shots.append(_shot(out, theme, name, "dialog", dialog))
            dialog.close()
            print(f"desktop {theme}: {name} (dialog)", flush=True)
        window.close()
        window.deleteLater()
        settle(0.2)
    return shots


# -- android -------------------------------------------------------------------------------------


def _adb(serial: str, *args: str, binary: bool = False):
    run = subprocess.run(["adb", "-s", serial, *args], capture_output=True, check=True)
    return run.stdout if binary else run.stdout.decode("utf-8", "replace")


def _tap_text(serial: str, text: str) -> bool:
    """Taps the first node whose text or content description is ``text``; False when none shows."""
    _adb(serial, "shell", "uiautomator", "dump", "/sdcard/gallery-ui.xml")
    dump = _adb(serial, "exec-out", "cat", "/sdcard/gallery-ui.xml")
    for node in re.finditer(r"<node [^>]*>", dump):
        n = node.group(0)
        t = re.search(r' text="([^"]*)"', n)
        d = re.search(r'content-desc="([^"]*)"', n)
        if text in ((t.group(1) if t else ""), (d.group(1) if d else "")):
            a, b, c, e = map(int, re.findall(r"\d+", re.search(r'bounds="([^"]*)"', n).group(1)))
            _adb(serial, "shell", "input", "tap", str((a + c) // 2), str((b + e) // 2))
            return True
    return False


def capture_android(out: Path, serial: str, package: str) -> list[dict]:
    """Every page of the Android app on ``serial`` (an emulator), in the app's current theme."""
    if not serial.startswith("emulator-"):
        sys.exit(
            "--android takes an emulator (emulator-5554): a phone's screen shows your notifications"
        )
    _adb(serial, "shell", "am", "start", "-n", f"{package}/.MainActivity")
    time.sleep(5)
    width = int(re.search(r"(\d+)x\d+", _adb(serial, "shell", "wm", "size")).group(1))
    shots = []
    for group, tab in ANDROID_PAGES:
        _tap_text(serial, group)
        time.sleep(1.5)
        found = _tap_text(serial, tab)
        for _ in range(3):  # a tab off the end of the scrolling row: swipe it into view
            if found:
                break
            _adb(
                serial,
                "shell",
                "input",
                "swipe",
                str(width * 9 // 10),
                "530",
                str(width // 10),
                "530",
                "300",
            )
            time.sleep(0.5)
            found = _tap_text(serial, tab)
        if not found:
            print(f"android: no tab {tab} under {group}", flush=True)
            continue
        time.sleep(6)  # its data
        file = out / "android" / f"{slug(group)}-{slug(tab)}.png"
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(_adb(serial, "exec-out", "screencap", "-p", binary=True))
        shots.append(
            {
                "platform": "android",
                "page": f"{group} · {tab}",
                "theme": "app theme",
                "size": "phone",
                "file": file.relative_to(out).as_posix(),
            }
        )
        print(f"android: {group} / {tab}", flush=True)
    return shots


# -- the page ------------------------------------------------------------------------------------

CSS = """
:root {
    --bg:#121211;
    --panel:#1a1a18;
    --border:#2d2c28;
    --text:#ece9e1;
    --muted:#a09c91;
    --accent:#c4b2ff;
}
* { box-sizing: border-box; }
body {
    margin: 0;
    font: 14px/1.45 "IBM Plex Sans", Inter, sans-serif;
    background: var(--bg);
    color: var(--text);
}
header { padding: 20px 28px 8px; }
h1 { font-size: 20px; margin: 0 0 4px; }
h2 { font-size: 16px; margin: 28px 28px 8px; }
h3 { font-size: 13px; font-weight: 500; color: var(--muted); margin: 18px 28px 6px; }
p { color: var(--muted); margin: 0 28px 8px; max-width: 75ch; }
a { color: var(--accent); text-underline-offset: 3px; }
nav { display: flex; flex-wrap: wrap; gap: 6px 14px; padding: 0 28px; }
.grid { display: flex; flex-wrap: wrap; gap: 16px; padding: 0 28px; }
figure {
    margin: 0;
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 8px;
}
figure img { display: block; max-width: 720px; height: auto; border-radius: 4px; }
figure.phone img { max-width: 300px; }
figcaption { color: var(--muted); font-size: 12px; padding: 6px 2px 0; }
"""


def mockup_links(out: Path) -> list[tuple[str, str]]:
    """The HTML mockups around the gallery folder (``mockups/``): (title, link from the gallery)."""
    links = []
    for f in sorted(out.parent.rglob("*.html")):
        if out in f.parents:
            continue
        text = f.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"<title>(.*?)</title>", text, re.S)
        links.append(((m.group(1).strip() if m else f.stem), Path(os.path.relpath(f, out)).as_posix()))  # a URL: forward slashes on Windows too
    return links


def write_index(out: Path, shots: list[dict], links: list[tuple[str, str]]) -> Path:
    """The gallery page: the mockups as links, then every screenshot by platform, theme and size."""
    parts = [
        "<!doctype html><html lang='en'><head><meta charset='utf-8'>"
        "<title>tradebot · design gallery</title>"
        f"<style>{CSS}</style></head><body><header><h1>tradebot design gallery</h1></header>",
        "<p>The real app, captured by <code>scripts/design_gallery.py</code>, and the mockups. "
        "In Impeccable Live, click any screen and say what to change.</p>",
        "<h2>Mockups</h2><nav>",
    ]
    parts += [f"<a href='{html.escape(href)}'>{html.escape(title)}</a>" for title, href in links]
    parts.append("</nav>")
    groups: dict[tuple[str, str, str], list[dict]] = {}
    for s in shots:
        groups.setdefault((s["platform"], s["theme"], s["size"]), []).append(s)
    order = {"desktop": 0, "android": 1}
    for (platform, theme, size), items in sorted(groups.items(),
                                                 key=lambda kv: order.get(kv[0][0], 2)):
        parts.append(
            f"<h2>{platform.capitalize()} · {html.escape(theme)} · {size}</h2><div class='grid'>"
        )
        for s in items:
            fid = slug(f"{platform}-{theme}-{size}-{s['page']}")
            cls = " class='phone'" if platform == "android" else ""
            parts.append(
                f"<figure id='{fid}'{cls}><img src='{html.escape(s['file'])}' "
                f"alt='{html.escape(s['page'])}' loading='lazy'>"
                f"<figcaption>{html.escape(s['page'])}</figcaption></figure>"
            )
        parts.append("</div>")
    parts.append("</body></html>\n")
    index = out / "index.html"
    index.write_text("\n".join(parts), encoding="utf-8")
    (out / "shots.json").write_text(json.dumps(shots, indent=1), encoding="utf-8")
    return index


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("--out", type=Path, default=OUT)
    p.add_argument("--themes", default=",".join(THEMES), help="desktop themes, comma separated")
    p.add_argument("--wait", type=float, default=8.0, help="seconds for the first page's data")
    p.add_argument("--no-desktop", action="store_true")
    p.add_argument(
        "--android", metavar="SERIAL", help="an emulator to capture the Android app from"
    )
    p.add_argument("--package", default="io.github.damarxrider.tradebot")
    a = p.parse_args(argv)
    shots = []
    if not a.no_desktop:
        shots += capture_desktop(a.out, tuple(t for t in a.themes.split(",") if t), a.wait)
    if a.android:
        shots += capture_android(a.out, a.android, a.package)
    earlier = a.out / "shots.json"
    if earlier.is_file():  # keep the earlier shots of what wasn't captured this time
        done = {s["platform"] for s in shots}
        old = json.loads(earlier.read_text(encoding="utf-8"))
        shots = [s for s in old if s["platform"] not in done] + shots
    index = write_index(a.out, shots, mockup_links(a.out))
    print(f"wrote {index} ({len(shots)} screens)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
