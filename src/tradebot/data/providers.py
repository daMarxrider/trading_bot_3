# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Historical OHLC data providers.

Each provider returns a normalized frame (see :func:`tradebot.core.models.normalize_ohlc`)
or raises; the :class:`~tradebot.data.engine.MarketDataEngine` chains them.
Symbols are canonical: ``AAPL`` / ``SAP.DE`` for stocks, ``BTC/USDT`` for crypto.
"""

from __future__ import annotations

import logging
import os
from abc import ABC, abstractmethod
from typing import ClassVar

import pandas as pd
import requests

from tradebot.core.models import AssetClass, normalize_ohlc, to_ohlc_frame
from tradebot.core.timeframes import month_start, resample, to_timedelta

log = logging.getLogger(__name__)


def quiet_yfinance() -> None:
    """Hide yfinance's internal deprecation warnings (e.g. pandas ``inplace=`` notices) from users.

    Importing yfinance installs its own ``default`` filter for its DeprecationWarnings
    at the front of the filter list, so ours must be added *after* that import to win.
    """
    import warnings

    import yfinance  # noqa: F401

    warnings.filterwarnings("ignore", category=DeprecationWarning, module="yfinance")


def sectors(symbols: list[str], map_symbol=lambda s: s) -> dict[str, str]:
    """Sector of each symbol from Yahoo (``"Consumer Defensive"``); symbols Yahoo knows no sector for
    (crypto, unknown tickers, network errors) are left out."""
    import yfinance as yf

    out = {}
    for sym in symbols:
        try:
            sector = (yf.Ticker(map_symbol(sym)).info or {}).get("sector")
        except Exception:
            sector = None
        if sector:
            out[sym] = sector
    return out


class DataUnavailable(RuntimeError):
    pass


class BaseDataProvider(ABC):
    name: ClassVar[str]
    asset_classes: ClassVar[frozenset[AssetClass]]
    timeframes: ClassVar[frozenset[str]]

    def supports(self, asset_class: AssetClass, timeframe: str) -> bool:
        return asset_class in self.asset_classes

    def history_limit(self, timeframe: str) -> pd.Timedelta | None:
        """How far back from now this provider serves ``timeframe`` candles (None = no limit)."""
        return None

    @abstractmethod
    def fetch(self, symbol: str, timeframe: str, start: pd.Timestamp, end: pd.Timestamp) -> pd.DataFrame:
        """Candles with ``start <= index < end``."""

    def __repr__(self) -> str:
        return f"<{type(self).__name__} {self.name}>"


class CCXTDataProvider(BaseDataProvider):
    """Public (unauthenticated) candles from any ccxt exchange, with pagination."""

    asset_classes = frozenset({AssetClass.CRYPTO})
    timeframes = frozenset({"1m", "5m", "15m", "30m", "1h", "2h", "4h", "1d", "1w", "1mo"})

    def __init__(self, exchange_id: str = "binance", page_limit: int = 1000, exchange=None):
        import ccxt

        self.name = f"ccxt:{exchange_id}"
        self.exchange = exchange or getattr(ccxt, exchange_id)({"enableRateLimit": True})
        self.page_limit = page_limit

    def fetch(self, symbol, timeframe, start, end):
        if timeframe == "1mo":  # not on every exchange: built from days, from the first of the month
            return resample(self.fetch(symbol, "1d", month_start(start), end), "1mo")
        since, end_ms = int(start.timestamp() * 1000), int(end.timestamp() * 1000)
        step = int(to_timedelta(timeframe).total_seconds() * 1000)
        rows: list = []
        while since < end_ms:
            page = self.exchange.fetch_ohlcv(symbol, timeframe, since=since, limit=self.page_limit)
            if not page:
                break
            rows.extend(r for r in page if r[0] < end_ms)
            nxt = page[-1][0] + step
            if nxt <= since:
                break
            since = nxt
        if not rows:
            raise DataUnavailable(f"{self.name}: no candles for {symbol} {timeframe}")
        return to_ohlc_frame(rows)


class YFinanceProvider(BaseDataProvider):
    """Yahoo Finance via ``yfinance`` - stocks, ETFs and major crypto (``BTC/USDT`` -> ``BTC-USD``)."""

    name = "yfinance"
    asset_classes = frozenset({AssetClass.STOCK, AssetClass.CRYPTO})
    timeframes = frozenset({"1m", "5m", "15m", "30m", "1h", "2h", "4h", "1d", "1w", "1mo"})
    _INTERVALS = {"1m": "1m", "5m": "5m", "15m": "15m", "30m": "30m", "1h": "1h", "2h": "1h", "4h": "1h", "1d": "1d",
                  "1w": "1wk", "1mo": "1d"}
    # Yahoo rejects intraday requests reaching further back than 7 / 60 / 730 days; stay a day inside
    _LIMIT_DAYS = {"1m": 6, "5m": 59, "15m": 59, "30m": 59, "1h": 729, "2h": 729, "4h": 729}

    def history_limit(self, timeframe):
        days = self._LIMIT_DAYS.get(timeframe)
        return pd.Timedelta(days=days) if days else None

    @staticmethod
    def map_symbol(symbol: str) -> str:
        if "/" not in symbol:
            return symbol
        base, quote = symbol.split("/")
        # prices are assumed identical across venues, so a stablecoin quote maps to USD
        quote = "USD" if quote in {"USDT", "USDC", "BUSD", "TUSD", "FDUSD"} else quote
        return f"{base}-{quote}"

    def fetch(self, symbol, timeframe, start, end):
        import yfinance as yf

        if timeframe == "1mo":
            start = month_start(start)  # whole months only, so the first candle isn't a partial one
        raw = yf.Ticker(self.map_symbol(symbol)).history(
            start=start, end=end, interval=self._INTERVALS[timeframe], auto_adjust=False, actions=False
        )
        if raw is None or raw.empty:
            raise DataUnavailable(f"yfinance: no candles for {symbol}")
        df = normalize_ohlc(raw)
        return resample(df, timeframe) if timeframe in ("2h", "4h", "1mo") else df


class AlphaVantageProvider(BaseDataProvider):
    """Alpha Vantage daily candles (needs ``ALPHAVANTAGE_API_KEY``; free tier is rate limited)."""

    name = "alphavantage"
    asset_classes = frozenset({AssetClass.STOCK, AssetClass.CRYPTO})
    timeframes = frozenset({"1d"})
    URL = "https://www.alphavantage.co/query"

    def __init__(self, api_key: str | None = None):
        self.api_key = api_key or os.environ.get("ALPHAVANTAGE_API_KEY")

    def supports(self, asset_class, timeframe):
        return bool(self.api_key) and timeframe in self.timeframes and super().supports(asset_class, timeframe)

    def fetch(self, symbol, timeframe, start, end):
        if "/" in symbol:
            base, quote = symbol.split("/")
            params = {"function": "DIGITAL_CURRENCY_DAILY", "symbol": base, "market": quote.replace("USDT", "USD")}
        else:
            params = {"function": "TIME_SERIES_DAILY", "symbol": symbol, "outputsize": "full"}
        data = requests.get(self.URL, params={**params, "apikey": self.api_key}, timeout=30).json()
        series = next((v for k, v in data.items() if k.startswith("Time Series")), None)
        if not series:
            raise DataUnavailable(f"alphavantage: {data.get('Note') or data.get('Information') or data}")
        df = pd.DataFrame.from_dict(series, orient="index")
        # keys look like "1. open"; crypto adds the market e.g. "1a. open (USD)" in older responses
        df.columns = [c.split(". ", 1)[1].split(" ")[0] for c in df.columns]
        df = df.loc[:, ~df.columns.duplicated()]
        df.index = pd.to_datetime(df.index)
        df = normalize_ohlc(df)
        return df[(df.index >= start) & (df.index < end)]


class FMPProvider(BaseDataProvider):
    """Financial Modeling Prep end-of-day candles (needs ``FMP_API_KEY``)."""

    name = "fmp"
    asset_classes = frozenset({AssetClass.STOCK, AssetClass.CRYPTO})
    timeframes = frozenset({"1d"})
    URL = "https://financialmodelingprep.com/stable/historical-price-eod/full"

    def __init__(self, api_key: str | None = None):
        self.api_key = api_key or os.environ.get("FMP_API_KEY")

    def supports(self, asset_class, timeframe):
        return bool(self.api_key) and timeframe in self.timeframes and super().supports(asset_class, timeframe)

    def fetch(self, symbol, timeframe, start, end):
        sym = symbol.replace("/", "").replace("USDT", "USD")
        params = {"symbol": sym, "from": start.date().isoformat(), "to": end.date().isoformat(), "apikey": self.api_key}
        data = requests.get(self.URL, params=params, timeout=30).json()
        rows = data.get("historical", []) if isinstance(data, dict) else data
        if not rows:
            raise DataUnavailable(f"fmp: no candles for {symbol}: {data if isinstance(data, dict) else ''}")
        df = pd.DataFrame(rows).set_index("date")
        df.index = pd.to_datetime(df.index)
        df = normalize_ohlc(df)
        return df[(df.index >= start) & (df.index < end)]


class EODHDProvider(BaseDataProvider):
    """EODHD end-of-day candles (needs ``EODHD_API_KEY``; the free key allows 20 requests a day and a year of
    history). A second source for stocks and ETFs behind Yahoo (#273), with the European exchanges Yahoo names
    by suffix, and the one source for securities known only by their ISIN: those take a euro listing, as the
    broker books them in euros, or none.

    Licence: the user's own key, for personal use (see #279)."""

    name = "eodhd"
    asset_classes = frozenset({AssetClass.STOCK})
    timeframes = frozenset({"1d", "1w", "1mo"})
    URL = "https://eodhd.com/api"
    #: Yahoo suffix -> EODHD exchange code; a plain ticker is a US one
    EXCHANGES = {".DE": "XETRA", ".F": "F", ".SG": "STU", ".MU": "MU", ".DU": "DU", ".BE": "BE", ".HM": "HM",
                 ".HA": "HA", ".PA": "PA", ".AS": "AS", ".MI": "MI", ".BR": "BR", ".MC": "MC", ".LS": "LS",
                 ".VI": "VI", ".HE": "HE", ".IR": "IR", ".L": "LSE", ".SW": "SW", ".TO": "TO"}
    #: euro venues for an ISIN, best first (as :data:`tradebot.isin.EURO_VENUES`: Xetra, Germany, then the EU)
    EURO_EXCHANGES = ("XETRA", "F", "STU", "MU", "DU", "BE", "HM", "HA", "PA", "AS", "MI", "BR", "MC", "LS", "VI",
                      "HE", "IR")
    #: an exchange's time zone: a day's candle starts at its local midnight, as Yahoo's do, so the two stitch
    TIME_ZONES = {"US": "America/New_York", "LSE": "Europe/London", "SW": "Europe/Zurich", "TO": "America/Toronto",
                  "PA": "Europe/Paris", "AS": "Europe/Amsterdam", "MI": "Europe/Rome", "BR": "Europe/Brussels",
                  "MC": "Europe/Madrid", "LS": "Europe/Lisbon", "VI": "Europe/Vienna", "HE": "Europe/Helsinki",
                  "IR": "Europe/Dublin"}  # the German venues: Europe/Berlin

    def __init__(self, api_key: str | None = None, get=None):
        self.api_key = api_key or os.environ.get("EODHD_API_KEY")
        self._get = get or (lambda url, params: requests.get(url, params=params, timeout=30))
        self._listings: dict[str, str | None] = {}  # ISIN -> code, per session (a search costs a request)

    def supports(self, asset_class, timeframe):
        return bool(self.api_key) and timeframe in self.timeframes and super().supports(asset_class, timeframe)

    def map_symbol(self, symbol: str) -> str | None:
        """``SAP.DE`` -> ``SAP.XETRA``, ``AAPL`` -> ``AAPL.US``, an ISIN -> its euro listing; None: not on EODHD
        (indices, currencies, exchanges it doesn't cover, an ISIN without a euro listing)."""
        from tradebot.symbols import is_isin

        if is_isin(symbol):
            if symbol not in self._listings:
                self._listings[symbol] = self.euro_listing(self._json("search/" + symbol))
            return self._listings[symbol]
        if symbol.startswith("^") or "=" in symbol or "/" in symbol:
            return None
        ticker, dot, suffix = symbol.rpartition(".")
        if not dot:
            return f"{symbol}.US"
        code = self.EXCHANGES.get("." + suffix.upper())
        return f"{ticker}.{code}" if code else None

    @classmethod
    def euro_listing(cls, results) -> str | None:
        """The best euro listing among search results (``[{"Code", "Exchange", "Currency"}, ...]``)."""
        euro = {r.get("Exchange"): r.get("Code") for r in results or [] if isinstance(r, dict)
                and str(r.get("Currency", "")).upper() == "EUR" and r.get("Code")}
        return next((f"{euro[ex]}.{ex}" for ex in cls.EURO_EXCHANGES if ex in euro), None)

    def _json(self, path: str, **params):
        r = self._get(f"{self.URL}/{path}", {**params, "api_token": self.api_key, "fmt": "json"})
        if r.status_code != 200:  # 402: the day's requests are used up; 404: unknown symbol
            raise DataUnavailable(f"eodhd: HTTP {r.status_code} {r.text[:120]}")
        return r.json()

    def fetch(self, symbol, timeframe, start, end):
        code = self.map_symbol(symbol)
        if code is None:
            raise DataUnavailable(f"eodhd: no listing for {symbol}")
        tz = self.TIME_ZONES.get(code.rpartition(".")[2], "Europe/Berlin")
        if timeframe == "1mo":  # months and weeks from days, as the free key serves days only
            return resample(self.fetch(symbol, "1d", month_start(start), end), "1mo")
        if timeframe == "1w":  # weeks from the local Monday, as Yahoo's and the exchanges' are
            local = start.tz_convert(tz)
            days = self.fetch(symbol, "1d", (local - pd.Timedelta(days=local.day_of_week)).normalize(), end)
            day = days.index.tz_convert(tz)
            monday = (day - pd.to_timedelta(day.day_of_week, unit="D")).tz_convert("UTC")
            weeks = days.groupby(monday).agg({"open": "first", "high": "max", "low": "min", "close": "last",
                                              "volume": "sum"})
            weeks.index.name = "timestamp"
            return weeks[weeks.index >= start]
        first, last = start.tz_convert(tz).date(), (end.tz_convert(tz) - pd.Timedelta(days=1)).date()
        rows = self._json(f"eod/{code}", **{"from": first.isoformat(), "to": last.isoformat()})
        if not rows or not isinstance(rows, list):
            raise DataUnavailable(f"eodhd: no candles for {symbol}")
        df = pd.DataFrame(rows).set_index("date")[["open", "high", "low", "close", "volume"]]
        df.index = pd.to_datetime(df.index).tz_localize(tz)
        df = normalize_ohlc(df)
        return df[(df.index >= start) & (df.index < end)]
