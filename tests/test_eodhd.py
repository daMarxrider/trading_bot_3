# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""EODHD as a second source for stocks and the source for ISIN-only securities (#273)."""

import pandas as pd
import pytest

from tradebot.core.models import AssetClass
from tradebot.data import DataUnavailable
from tradebot.data.providers import EODHDProvider

ISIN = "IE00B5BMR087"  # a valid check digit; the listings below are made up


class Response:
    def __init__(self, payload, status=200):
        self.payload, self.status_code, self.text = payload, status, str(payload)

    def json(self):
        return self.payload


def days(start="2026-03-02", n=10):  # 2026-03-02 is a Monday
    idx = pd.date_range(start, periods=n, freq="D")
    return [{"date": d.date().isoformat(), "open": 10.0 + i, "high": 11.0 + i, "low": 9.0 + i, "close": 10.5 + i,
             "adjusted_close": 10.5 + i, "volume": 100} for i, d in enumerate(idx)]


def provider(answers: dict):
    """A provider whose requests are answered by path; every request is recorded."""
    calls = []

    def get(url, params):
        path = url.removeprefix(EODHDProvider.URL + "/")
        calls.append((path, params))
        return answers[path] if isinstance(answers[path], Response) else Response(answers[path])

    p = EODHDProvider(api_key="k", get=get)
    p.calls = calls
    return p


def test_needs_a_key(monkeypatch):
    monkeypatch.delenv("EODHD_API_KEY", raising=False)
    assert not EODHDProvider().supports(AssetClass.STOCK, "1d")
    assert EODHDProvider(api_key="k").supports(AssetClass.STOCK, "1d")
    assert not EODHDProvider(api_key="k").supports(AssetClass.CRYPTO, "1d")
    assert not EODHDProvider(api_key="k").supports(AssetClass.STOCK, "1h")  # the free key has no intraday


@pytest.mark.parametrize("symbol, code", [("AAPL", "AAPL.US"), ("SAP.DE", "SAP.XETRA"), ("VWCE.F", "VWCE.F"),
                                          ("SHEL.L", "SHEL.LSE"), ("^GSPC", None), ("EURUSD=X", None),
                                          ("7203.T", None)])
def test_yahoo_symbols_map_to_eodhd_listings(symbol, code):
    assert EODHDProvider(api_key="k").map_symbol(symbol) == code


def test_an_isin_takes_its_best_euro_listing_once():
    p = provider({f"search/{ISIN}": [
        {"Code": "XYZ", "Exchange": "LSE", "Currency": "GBX"},
        {"Code": "XYZ1", "Exchange": "F", "Currency": "EUR"},
        {"Code": "XYZ2", "Exchange": "XETRA", "Currency": "EUR"},
    ]})
    assert p.map_symbol(ISIN) == "XYZ2.XETRA"  # Xetra before Frankfurt, never the pence line
    assert p.map_symbol(ISIN) == "XYZ2.XETRA"
    assert len(p.calls) == 1  # the search is remembered


def test_an_isin_without_a_euro_listing_has_none():
    p = provider({f"search/{ISIN}": [{"Code": "XYZ", "Exchange": "US", "Currency": "USD"}],
                  "eod/XYZ.US": days()})
    with pytest.raises(DataUnavailable, match="no listing"):
        p.fetch(ISIN, "1d", pd.Timestamp("2026-03-01", tz="UTC"), pd.Timestamp("2026-04-01", tz="UTC"))


def berlin(day: str) -> pd.Timestamp:
    return pd.Timestamp(day, tz="Europe/Berlin").tz_convert("UTC")


def test_a_day_starts_at_the_exchanges_midnight_like_yahoos():
    p = provider({"eod/SAP.XETRA": days(), "eod/AAPL.US": days()})
    df = p.fetch("SAP.DE", "1d", berlin("2026-03-03"), berlin("2026-03-08"))
    # 23:00 UTC the evening before, as Yahoo stamps SAP.DE, so the two sources stitch without doubled days
    assert list(df.index) == [berlin(f"2026-03-0{d}") for d in range(3, 8)]
    assert df["close"].iloc[0] == 11.5 and str(df.index.tz) == "UTC"
    assert p.calls[0][1]["from"] == "2026-03-03" and p.calls[0][1]["to"] == "2026-03-07"  # inclusive days
    us = p.fetch("AAPL", "1d", pd.Timestamp("2026-03-03", tz="UTC"), pd.Timestamp("2026-03-08", tz="UTC"))
    assert us.index[0] == pd.Timestamp("2026-03-03 05:00", tz="UTC")  # New York's midnight


def test_weeks_start_on_the_local_monday_like_yahoos():
    p = provider({"eod/SAP.XETRA": days(n=14)})
    df = p.fetch("SAP.DE", "1w", berlin("2026-03-02"), berlin("2026-03-16"))
    assert list(df.index) == [berlin("2026-03-02"), berlin("2026-03-09")]
    assert df["open"].iloc[0] == 10.0 and df["close"].iloc[0] == 16.5 and df["volume"].iloc[0] == 700


def test_a_used_up_key_is_an_error_not_an_empty_chart():
    p = provider({"eod/AAPL.US": Response("You exceeded your daily API requests limit", status=402)})
    with pytest.raises(DataUnavailable, match="HTTP 402"):
        p.fetch("AAPL", "1d", pd.Timestamp("2026-03-01", tz="UTC"), pd.Timestamp("2026-04-01", tz="UTC"))
