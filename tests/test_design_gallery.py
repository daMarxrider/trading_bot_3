# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""scripts/design_gallery.py: the gallery page and its links; no app, emulator or network."""

import importlib.util
import json
from pathlib import Path

import pytest

SPEC = importlib.util.spec_from_file_location(
    "design_gallery", Path(__file__).resolve().parents[1] / "scripts" / "design_gallery.py")
gallery = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gallery)


def test_the_page_links_every_mockup_but_itself_and_lists_the_shots(tmp_path):
    mockups = tmp_path / "mockups"
    (mockups / "android").mkdir(parents=True)
    (mockups / "chart.html").write_text("<title>Chart · redesign</title>", encoding="utf-8")
    (mockups / "android" / "index.html").write_text("<p>no title</p>", encoding="utf-8")
    out = mockups / "gallery"
    out.mkdir()
    (out / "index.html").write_text("<title>old gallery</title>", encoding="utf-8")
    links = gallery.mockup_links(out)
    assert links == [("index", "../android/index.html"), ("Chart · redesign", "../chart.html")]
    shots = [{"platform": "android", "page": "Markets · Chart", "theme": "app theme",
              "size": "phone",
              "file": "android/markets-chart.png"},
             {"platform": "desktop", "page": "Portfolio", "theme": "paper", "size": "1440x900",
              "file": "desktop/paper-1440-portfolio.png"}]
    page = gallery.write_index(out, shots, links).read_text(encoding="utf-8")
    assert page.index("Desktop · paper · 1440x900") < page.index("Android · app theme · phone")
    assert "id='desktop-paper-1440x900-portfolio'" in page and "class='phone'" in page
    assert json.loads((out / "shots.json").read_text(encoding="utf-8")) == shots


def test_a_partial_run_keeps_the_other_platforms_shots(tmp_path, monkeypatch):
    out = tmp_path / "mockups" / "gallery"
    out.mkdir(parents=True)
    old = [{"platform": "desktop", "page": "Chart", "theme": "graphite", "size": "1440x900",
            "file": "desktop/graphite-1440-chart.png"},
           {"platform": "android", "page": "old", "theme": "app theme", "size": "phone",
            "file": "android/old.png"}]
    (out / "shots.json").write_text(json.dumps(old), encoding="utf-8")
    new = {"platform": "android", "page": "new", "theme": "app theme", "size": "phone",
           "file": "android/new.png"}
    monkeypatch.setattr(gallery, "capture_android", lambda *a: [new])
    assert gallery.main(["--out", str(out), "--no-desktop", "--android", "emulator-5554"]) == 0
    kept = json.loads((out / "shots.json").read_text(encoding="utf-8"))
    assert [s["page"] for s in kept] == ["Chart", "new"], "desktop kept, android replaced"


def test_android_capture_refuses_a_phone(tmp_path):
    with pytest.raises(SystemExit, match="emulator"):
        gallery.capture_android(tmp_path, "R5CT1234", "io.github.damarxrider.tradebot")
