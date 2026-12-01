# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Stocks, ETFs and crypto told apart for the portfolio (#285)."""

import pytest

from tradebot.core.models import AssetClass, Position
from tradebot.portfolio import DividendInfo, build_portfolio, security_kind

#: (asset class, Yahoo's quote type, name) -> kind; android/tools/kind_goldens.py writes these for
#: the Android port
CASES = [
    (AssetClass.STOCK, "ETF", "Vanguard FTSE All-World UCITS ETF", "etf"),
    (AssetClass.STOCK, "MUTUALFUND", "Some Fund", "etf"),
    (AssetClass.STOCK, "EQUITY", "SAP SE", "stock"),
    (AssetClass.STOCK, "EQUITY", "iShares Inc", "stock"),  # the quote type wins over the name
    (AssetClass.STOCK, "CRYPTOCURRENCY", "Bitcoin USD", "crypto"),
    (AssetClass.CRYPTO, "", "", "crypto"),
    (AssetClass.STOCK, "", "iShares S&P 500 Information Technology Sector (Acc)", "etf"),
    (AssetClass.STOCK, "", "Vanguard S&P 500 (Dist)", "etf"),
    (AssetClass.STOCK, "", "CoinShares Physical Bitcoin", "etf"),
    (AssetClass.STOCK, "", "Xtrackers Nasdaq 100 (Acc)", "etf"),
    (AssetClass.STOCK, "", "Amundi MSCI World UCITS ETF", "etf"),
    (AssetClass.STOCK, "", "Amundi SA", "stock"),  # the asset manager's own shares
    (AssetClass.STOCK, "", "Invesco Ltd.", "stock"),
    (AssetClass.STOCK, "", "Bank of China", "stock"),
    (AssetClass.STOCK, "", "", "stock"),
]


@pytest.mark.parametrize(("asset_class", "quote_type", "name", "kind"), CASES)
def test_the_kind_comes_from_the_quote_type_else_the_name(asset_class, quote_type, name, kind):
    assert security_kind(asset_class, quote_type, name) == kind


def test_the_allocation_by_class_tells_etfs_from_stocks():
    described = {
        "VWRL.AS": ("ETF", "Vanguard FTSE All-World UCITS ETF"),
        "SAP.DE": ("EQUITY", "SAP SE"),
    }
    pf = build_portfolio(
        [
            Position("VWRL.AS", 10, 90),
            Position("SAP.DE", 5, 150),
            Position("BTC", 0.01, None, AssetClass.CRYPTO),
        ],
        lambda s: {"VWRL.AS": 100.0, "SAP.DE": 200.0, "BTC/USDT": 50000.0}[s],
        dividends=lambda s: DividendInfo(),
        describe=lambda s: described[s],
    )
    assert {h.symbol: h.kind for h in pf.holdings} == {
        "VWRL.AS": "etf",
        "SAP.DE": "stock",
        "BTC": "crypto",
    }
    alloc = pf.allocation("asset_class")
    assert alloc.to_dict() == pytest.approx(
        {"etf": 1000 / 2500, "stock": 1000 / 2500, "crypto": 500 / 2500}
    )
    assert list(pf.to_frame()["type"]) == ["ETFs and funds", "Stocks", "Crypto"]


def test_without_a_description_a_stock_holding_stays_a_stock():
    pf = build_portfolio(
        [Position("VWRL.AS", 1, None)], lambda s: 100.0, dividends=lambda s: DividendInfo()
    )
    assert pf.holdings[0].kind == "stock"


def test_a_failed_description_is_logged_and_the_holding_kept(caplog):
    def broken(symbol):
        raise OSError("offline")

    pf = build_portfolio(
        [Position("SAP.DE", 1, None)],
        lambda s: 100.0,
        dividends=lambda s: DividendInfo(),
        describe=broken,
    )
    assert pf.holdings[0].kind == "stock" and "offline" in caplog.text
