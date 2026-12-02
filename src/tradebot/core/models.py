# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Plain data types shared by brokers, data providers and the bot."""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from datetime import datetime
from enum import Enum

import pandas as pd

OHLC_COLUMNS = ["open", "high", "low", "close"]


class AssetClass(str, Enum):
    CRYPTO = "crypto"
    STOCK = "stock"


class Side(str, Enum):
    BUY = "buy"
    SELL = "sell"


class OrderType(str, Enum):
    MARKET = "market"
    LIMIT = "limit"


class OrderStatus(str, Enum):
    OPEN = "open"
    CLOSED = "closed"
    CANCELED = "canceled"
    #: Semi-automated brokers: the order was handed to the user for manual execution.
    PENDING_MANUAL = "pending_manual"


class ExecutionMode(str, Enum):
    LIVE = "live"  #: orders are executed through an API
    SEMI_AUTO = "semi_auto"  #: orders become intents the user confirms/executes manually
    READ_ONLY = "read_only"  #: tracking only, no order placement


@dataclass
class Ticker:
    symbol: str
    last: float
    bid: float | None = None
    ask: float | None = None
    timestamp: datetime | None = None


@dataclass
class Order:
    id: str
    symbol: str
    side: Side
    type: OrderType
    amount: float
    price: float | None = None
    status: OrderStatus = OrderStatus.OPEN
    filled: float = 0.0
    timestamp: datetime | None = None
    raw: dict = field(default_factory=dict, repr=False)


@dataclass
class Balance:
    asset: str
    free: float
    used: float = 0.0

    @property
    def total(self) -> float:
        return self.free + self.used


@dataclass
class Position:
    """A holding as tracked by a portfolio (broker or manual import)."""

    symbol: str
    quantity: float
    avg_cost: float | None = None  #: per-unit cost basis, enables Yield on Cost
    asset_class: AssetClass = AssetClass.STOCK


def guess_asset_class(symbol: str) -> AssetClass:
    """``BTC/USDT``-style pairs are crypto, everything else is treated as a stock/ETF ticker."""
    return AssetClass.CRYPTO if "/" in symbol else AssetClass.STOCK


#: what a pair is quoted in (or an exchange settles a perpetual in): fiat, stablecoins, the big coins
QUOTES = frozenset({"USD", "EUR", "GBP", "JPY", "CHF", "AUD", "NZD", "CAD", "CNY", "HKD", "SGD", "SEK", "NOK", "DKK",
                    "PLN", "CZK", "HUF", "TRY", "BRL", "MXN", "ZAR", "INR", "KRW", "RUB", "UAH", "AED",
                    "USDT", "USDC", "BUSD", "TUSD", "FDUSD", "DAI", "BTC", "ETH", "BNB"})
_FIAT = frozenset(q for q in QUOTES if len(q) == 3 and q not in {"BTC", "ETH", "BNB", "DAI"})
_GLUED_QUOTES = ("USDT", "USDC", "USD", "EUR", "BTC")  #: ``BTCUSD`` (Scalable's style) ends in one of these
_SPACED_SLASH = re.compile(r"\s+/\s+")


def _leg(text: str) -> str:
    """One leg as the engine knows it: a glued crypto pair (``BTCUSD``) gets its slash (``BTC/USD``)."""
    leg = text.strip()
    if "/" in leg or ":" in leg or not leg.isalpha():
        return leg
    for quote in _GLUED_QUOTES:
        base = leg[: -len(quote)]
        if leg.upper().endswith(quote) and len(base) >= 2 and base.upper() not in _FIAT:
            return f"{base}/{leg[-len(quote):]}"
    return leg


def _glued(text: str) -> bool:
    return "/" not in text and _leg(text) != text.strip()


def split_pair(symbol: str) -> tuple[str, str] | None:
    """A ratio symbol -> its two legs (#117, #219); anything else is no ratio. All of these are the same ratio:
    ``BTC/USDT:ETH/USDT`` (the canonical form), ``BTC/USDT / ETH/USDT`` (spaces around the slash), ``BTC/USDT ÷
    ETH/USDT`` and, as Scalable writes it, ``BTCUSDT/ETHUSDT``. The legs may be of different classes (``KO:BTC/USD``).

    ``BTC/USDT`` is one currency pair and ``BTC/USDT:USDT`` (an exchange's perpetual contract) is one symbol:
    what follows the colon is a settlement currency."""
    text = symbol.strip()
    if "÷" in text:
        parts = text.split("÷")
    elif _SPACED_SLASH.search(text):
        parts = _SPACED_SLASH.split(text)
    elif ":" in text:
        parts = text.partition(":")[::2]
        a, b = parts[0].strip(), parts[1].strip()
        if "/" in a and b.upper() in QUOTES:  # a perpetual
            return None
    elif text.count("/") == 1:  # BTCUSD/ETHUSD: both sides glued, so BTC/USDT and ETH/BTC stay pairs
        parts = text.split("/")
        if not all(_glued(p) for p in parts):
            return None
    else:
        return None
    if len(parts) != 2:
        return None
    a, b = _leg(parts[0]), _leg(parts[1])
    perpetual = "/" in b and b.partition(":")[2].upper() in QUOTES  # may be the second leg
    if not a or not b or ":" in a or (":" in b and not perpetual) or b.endswith(":"):
        return None
    return a, b


def canonical_symbol(symbol: str) -> str:
    """What to store and load for a typed symbol: a ratio as ``A:B`` whichever way it was written, else as typed."""
    legs = split_pair(symbol)
    return f"{legs[0]}:{legs[1]}" if legs else symbol.strip()


def display_symbol(symbol: str) -> str:
    """``BTC/USD ÷ ETH/USD`` for a ratio, so it can't be mistaken for a currency pair; other symbols as they are."""
    legs = split_pair(symbol)
    return f"{legs[0]} ÷ {legs[1]}" if legs else symbol


def to_ohlc_frame(rows) -> pd.DataFrame:
    """Build a normalized OHLC frame (UTC DatetimeIndex, float columns) from raw rows.

    ``rows`` is a sequence of ``[timestamp_ms, open, high, low, close, (volume)]``.
    Volume is kept when present for screening only; charting, indicators and
    backtests read just the OHLC columns.
    """
    rows = list(rows)
    columns = ["timestamp", *OHLC_COLUMNS, "volume"]
    df = pd.DataFrame(rows, columns=columns[: len(rows[0])] if rows else columns)
    df["timestamp"] = pd.to_datetime(df["timestamp"], unit="ms", utc=True)
    return normalize_ohlc(df.set_index("timestamp"))


def normalize_ohlc(df: pd.DataFrame) -> pd.DataFrame:
    """Lower-case columns, keep OHLC (+volume), UTC index, sorted, deduplicated, no NaN rows."""
    df = df.rename(columns=str.lower)
    keep = OHLC_COLUMNS + (["volume"] if "volume" in df.columns else [])
    missing = set(OHLC_COLUMNS) - set(df.columns)
    if missing:
        raise ValueError(f"OHLC frame lacks columns: {sorted(missing)}")
    df = df[keep].astype(float)
    idx = pd.DatetimeIndex(df.index)
    df.index = idx.tz_localize("UTC") if idx.tz is None else idx.tz_convert("UTC")
    df.index.name = "timestamp"
    df = df[~df.index.duplicated(keep="last")].sort_index()
    return df.dropna(subset=OHLC_COLUMNS)
