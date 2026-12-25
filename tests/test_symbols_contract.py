# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Contract tests (#428): the real Yahoo still finds a listing by its full ticker, whatever its search leaves out.

Opt-in like the wallets' ones (``pytest --contract``); the weekly workflow runs them."""

import pytest
import requests

from tradebot.symbols import SymbolSearch, yahoo_listing, yahoo_search_http

pytestmark = pytest.mark.contract


@pytest.mark.parametrize(("ticker", "kind"), [("XNAS.F", "ETF"), ("VWCE.F", "ETF"), ("XNAS.DE", "ETF"), ("SAP.F", "stock")])
def test_a_full_ticker_is_the_first_match(ticker, kind):
    first = SymbolSearch(remote=[yahoo_search_http, yahoo_listing]).search(ticker)[0]
    assert (first.symbol, first.kind) == (ticker, kind)
    assert first.name


def test_an_unknown_ticker_is_refused_by_the_chart():
    with pytest.raises(requests.HTTPError):
        yahoo_listing("NOSUCHETF.F", timeout=10)
