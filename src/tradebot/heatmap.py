# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What the Heat map page shows (#439): a tile for each company, ETF or coin, with its size and its change."""

from __future__ import annotations

import logging
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from tradebot import universes

log = logging.getLogger(__name__)

KINDS = {"stock": "Stocks", "etf": "ETFs", "coin": "Coins"}


@dataclass(frozen=True)
class Show:
    key: str  #: ``world``, ``index:sp500`` or ``country:us``
    label: str
    group: str = ""  #: "", "Indices" or "Countries"


COUNTRIES = {"us": "USA", "de": "Germany", "gb": "UK", "fr": "France", "jp": "Japan", "cn": "China", "in": "India", "hk": "Hong Kong",
             "ca": "Canada", "ch": "Switzerland", "kr": "South Korea", "tw": "Taiwan", "au": "Australia", "nl": "Netherlands",
             "br": "Brazil", "sa": "Saudi Arabia", "se": "Sweden", "dk": "Denmark", "es": "Spain", "it": "Italy", "sg": "Singapore",
             "no": "Norway", "be": "Belgium", "fi": "Finland", "mx": "Mexico"}
SHOWS: tuple[Show, ...] = (
    Show("world", "Whole world"),
    *(Show(f"index:{k}", i.title, "Indices") for k, i in universes.INDICES.items() if not k.startswith("crypto")),
    *(Show(f"country:{k}", label, "Countries") for k, label in COUNTRIES.items()),
)
SECTORS = {"technology": "Technology", "financial_services": "Finance", "industrials": "Industry", "communication_services": "Media",
           "consumer_cyclical": "Consumer", "healthcare": "Health", "energy": "Energy", "consumer_defensive": "Staples",
           "basic_materials": "Materials", "utilities": "Utilities", "realestate": "Real estate"}
ETF_KINDS = {"stocks": "Stocks", "bonds": "Bonds", "commodities": "Commodities", "property": "Property", "mixed": "Mixed", "crypto": "Crypto"}
COIN_CATEGORIES: dict[str, str] = {}
SIZES = {"cap": "Market value", "volume": "Volume, 1 day", "money": "Money traded, 1 day", "same": "All the same"}
COLOURS = {"1d": "Change, 1 day", "1w": "1 week", "1m": "1 month", "3m": "3 months", "6m": "6 months", "ytd": "This year", "1y": "1 year",
           "pre": "Before the open", "post": "After the close", "rvol": "Volume against usual", "gap": "Gap at the open"}


def colours(kind: str) -> dict[str, str]:
    """Those of :data:`COLOURS` that have a source for ``kind``."""
    return dict(COLOURS)


@dataclass(frozen=True)
class Tile:
    symbol: str  #: what the chart, the Company page and the Scanner open
    name: str
    label: str  #: short text for the tile
    group: str  #: sector key, kind of ETF or coin category; "" when unknown
    country: str  #: "" for coins
    cap: float | None  #: dollars; for an ETF the fund's size
    volume: float | None
    money: float | None  #: dollars traded on the day
    figures: dict[str, float | None]  #: key of :data:`COLOURS` -> share (0.012 = +1.2 %); ``rvol`` is a multiple


@dataclass(frozen=True)
class HeatMap:
    tiles: tuple[Tile, ...]
    stamp: float
    note: str = ""  #: what is missing, "" if nothing


Progress = Callable[[HeatMap], None]


def kept(kind: str, show: str = "world", sector: str = "", cache_dir: Path | None = None) -> HeatMap | None:
    """The last answer from disk."""
    raise NotImplementedError


def load(kind: str, show: str = "world", sector: str = "", cache_dir: Path | None = None, progress: Progress | None = None) -> HeatMap:
    raise NotImplementedError


def add_period(heat: HeatMap, period: str, cache_dir: Path | None = None, progress: Progress | None = None) -> HeatMap:
    raise NotImplementedError


def sectors(cache_dir: Path | None = None) -> list:
    raise NotImplementedError


def screener_filters(kind: str, show: str = "world", sector: str = "") -> str:
    raise NotImplementedError
