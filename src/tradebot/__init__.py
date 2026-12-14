# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""tradebot - extensible algorithmic trading platform.

Importing the package registers all built-in indicators, algorithms and brokers.
"""

import re
import subprocess
import sys
from pathlib import Path

# release.yml writes the tag into the next line for the release builds (keep it a bare assignment); merges don't bump it
__version__ = "1.1.0"


def source_version(root: Path, fallback: str) -> str:
    """The version of a git checkout, from the nearest ``v*`` tag: ``2.48.2`` on the tag, ``2.48.2+3`` three commits
    past it, ``+dirty`` / ``.dirty`` with uncommitted changes. ``fallback`` when ``root`` isn't a checkout or git
    can't tell (no git, no tags, shallow clone). The suffix sits after ``+`` so the updater compares the tag part."""
    if not (root / ".git").exists():
        return fallback
    try:
        out = subprocess.run(["git", "describe", "--tags", "--match", "v[0-9]*", "--long", "--dirty"], cwd=root,
                             capture_output=True, text=True, timeout=2, check=True).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return fallback
    match = re.fullmatch(r"v(\d+(?:\.\d+)*)-(\d+)-g[0-9a-f]+(-dirty)?", out)
    if not match:
        return fallback
    tag, ahead, dirty = match.groups()
    local = [part for part in (ahead if ahead != "0" else "", "dirty" if dirty else "") if part]
    return tag + ("+" + ".".join(local) if local else "")


if not getattr(sys, "frozen", False):  # running from source: the stamped number above is stale, ask git
    __version__ = source_version(Path(__file__).resolve().parents[2], __version__)

from tradebot import algorithms, brokers, indicators  # noqa: E402,F401  (populate registries)
