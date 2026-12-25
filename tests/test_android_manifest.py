# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Android app's main screen survives the changes Android would otherwise restart it for (#287, #430)."""

import xml.etree.ElementTree as ET
from pathlib import Path

MANIFEST = Path(__file__).resolve().parent.parent / "android/androidApp/src/main/AndroidManifest.xml"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def test_an_open_import_or_form_survives_rotation_dark_mode_text_size_and_language():
    (main,) = [a for a in ET.parse(MANIFEST).iter("activity") if a.get(ANDROID + "name") == ".MainActivity"]
    handled = set(main.get(ANDROID + "configChanges").split("|"))
    assert {"orientation", "screenSize", "uiMode", "fontScale", "density", "locale", "layoutDirection"} <= handled
