# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The last loaded portfolio, kept in the cache folder: the desktop Portfolio page shows it the
moment it opens and loads the brokers again behind it (loading reads the exports and asks for
prices, which takes seconds).

What the Holdings tab shows is kept: the holdings, the cash, the currency, the total return
since purchase, and which brokers and whether the wallets were in it. JSON, not pickle: a field
added to :class:`~tradebot.portfolio.Holding` later makes an old file unreadable, never wrong,
and the file is skipped until the next load writes it again."""

from __future__ import annotations

import json
import logging
import os
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

from tradebot.config import os_cache_dir
from tradebot.core.models import AssetClass
from tradebot.ledger import TotalReturn
from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary

log = logging.getLogger(__name__)

VERSION = 2  #: 2: pence dividends and stablecoins valued right (#418)


@dataclass
class Snapshot:
    pf: PortfolioSummary
    brokers: list[str]
    wallets: bool
    total: TotalReturn | None
    saved: datetime


def path() -> Path:
    return os_cache_dir() / "portfolio.json"


def save(pf: PortfolioSummary, brokers: list[str], wallets: bool,
         total: TotalReturn | None) -> None:
    """Write the snapshot; a folder that can't be written is logged and the page carries on."""
    data = {
        "version": VERSION,
        "saved": datetime.now().isoformat(timespec="seconds"),
        "brokers": list(brokers),
        "wallets": bool(wallets),
        "cash": pf.cash,
        "currency": pf.currency,
        "holdings": [{**asdict(h), "asset_class": h.asset_class.value} for h in pf.holdings],
        "total": asdict(total) if total is not None else None,
    }
    target = path()
    tmp = target.with_suffix(".json.tmp")
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp.write_text(json.dumps(data), encoding="utf-8")
        os.replace(tmp, target)  # a crash mid-write leaves the old file, not half a new one
    except OSError as exc:
        log.warning("could not keep the portfolio in %s: %s", target, exc)


def load() -> Snapshot | None:
    """The kept portfolio, or None: none kept yet (silent), or a file this version can't read
    (logged, then ignored until the next load replaces it)."""
    target = path()
    try:
        data = json.loads(target.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    except (OSError, ValueError) as exc:
        log.warning("ignoring the kept portfolio %s: %s", target, exc)
        return None
    if not isinstance(data, dict) or data.get("version") != VERSION:
        log.info("ignoring the kept portfolio %s: written by another version", target)
        return None
    try:
        holdings = [Holding(**{**h, "dividends": DividendInfo(**h["dividends"]),
                               "asset_class": AssetClass(h["asset_class"])})
                    for h in data["holdings"]]
        pf = PortfolioSummary(holdings, cash=float(data["cash"]), currency=str(data["currency"]))
        total = TotalReturn(**data["total"]) if data.get("total") else None
        return Snapshot(pf, [str(b) for b in data["brokers"]], bool(data["wallets"]), total,
                        datetime.fromisoformat(data["saved"]))
    except (KeyError, TypeError, ValueError) as exc:
        log.warning("ignoring the kept portfolio %s: %s", target, exc)
        return None
