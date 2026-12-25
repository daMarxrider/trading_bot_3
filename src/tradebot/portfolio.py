# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Portfolio valuation, allocation and dividend metrics.

* **Current dividend yield** = forward annual dividend / price
* **Annual (trailing) dividend yield** = dividends paid in the last 12 months / price
* **Yield on cost (YoC)** = forward annual dividend / average purchase price
"""

from __future__ import annotations

import logging
import re
from dataclasses import dataclass, field
from datetime import date, timedelta
from typing import Callable

import pandas as pd

from tradebot.core.models import AssetClass, Position

log = logging.getLogger(__name__)
#: assets worth one US dollar each (no euro stablecoin among them: those are priced as coins)
STABLECOINS = {"USDT", "USDC", "BUSD", "TUSD", "FDUSD", "DAI", "USD"}

#: what a holding is, for the allocation and the tables (#285): key -> label
#: the name of the cash line in the holdings and the allocation
CASH = "Cash"
KINDS = {"stock": "Stocks", "etf": "ETFs and funds", "crypto": "Crypto"}
_FUND_WORDS = re.compile(
    # fund-only issuers; Amundi, Invesco, WisdomTree, Franklin are listed companies too (their funds
    # say ETF or UCITS anyway)
    r"\b(ETF|ETC|ETN|ETP|UCITS)\b|\((Acc|Dist)\)|\b(iShares|Vanguard|Xtrackers|SPDR|Lyxor|"
    r"CoinShares|HANetf|Scalable MSCI)\b", re.IGNORECASE)


def security_kind(asset_class: AssetClass, quote_type: str = "", name: str = "") -> str:
    """``stock``, ``etf`` (ETFs, ETCs and funds) or ``crypto``: Yahoo's quote type when there is one,
    else the name (Acc/Dist, UCITS, ETF/ETC/ETN, a fund issuer)."""
    q = quote_type.upper()
    if asset_class is AssetClass.CRYPTO or q == "CRYPTOCURRENCY":
        return "crypto"
    if q in ("ETF", "MUTUALFUND"):
        return "etf"
    if q == "EQUITY":
        return "stock"
    return "etf" if _FUND_WORDS.search(name or "") else "stock"


@dataclass
class DividendInfo:
    forward_annual: float = 0.0  #: expected dividend per share over the next year
    trailing_annual: float = 0.0  #: paid per share during the last 12 months


@dataclass
class Holding:
    symbol: str
    quantity: float
    price: float
    avg_cost: float | None
    dividends: DividendInfo
    asset_class: AssetClass
    kind: str = "stock"  #: :data:`KINDS`: stock, etf or crypto

    @property
    def value(self) -> float:
        return self.quantity * self.price

    @property
    def cost(self) -> float | None:
        return self.quantity * self.avg_cost if self.avg_cost else None

    @property
    def current_yield(self) -> float:
        return self.dividends.forward_annual / self.price if self.price else 0.0

    @property
    def annual_yield(self) -> float:
        return self.dividends.trailing_annual / self.price if self.price else 0.0

    @property
    def yield_on_cost(self) -> float | None:
        return self.dividends.forward_annual / self.avg_cost if self.avg_cost else None

    @property
    def annual_income(self) -> float:
        return self.quantity * self.dividends.forward_annual


@dataclass
class PortfolioSummary:
    holdings: list[Holding]
    #: money from sold securities and deposits waiting on the account (#309), from the broker's
    #: transaction export; part of the value and of the allocation
    cash: float = 0.0
    currency: str = "EUR"  #: what every amount is in (#347)
    #: what is left out of the total for want of a price or an exchange rate (#418): name -> why
    missing: dict[str, str] = field(default_factory=dict)

    @property
    def missing_note(self) -> str:
        """The sentence naming :attr:`missing`, "" when everything has a price."""
        return f"No price for {', '.join(self.missing)}: left out of the total." if self.missing else ""

    @property
    def total_value(self) -> float:
        return sum(h.value for h in self.holdings) + self.cash

    @property
    def annual_income(self) -> float:
        return sum(h.annual_income for h in self.holdings)

    @property
    def current_yield(self) -> float:
        return self.annual_income / self.total_value if self.total_value else 0.0

    @property
    def annual_yield(self) -> float:
        paid = sum(h.quantity * h.dividends.trailing_annual for h in self.holdings)
        return paid / self.total_value if self.total_value else 0.0

    @property
    def yield_on_cost(self) -> float | None:
        with_cost = [h for h in self.holdings if h.cost]
        cost = sum(h.cost for h in with_cost)
        return sum(h.annual_income for h in with_cost) / cost if cost else None

    def allocation(self, by: str = "symbol") -> pd.Series:
        """Weights by ``symbol`` or ``asset_class``."""
        # summed: one symbol may be held at several brokers (#418); by class: stocks, ETFs and funds, crypto (#285)
        names = [h.kind if by == "asset_class" else h.symbol for h in self.holdings]
        s = pd.Series([h.value for h in self.holdings], index=names, dtype=float).groupby(level=0, sort=False).sum()
        if self.cash > 0:
            s = pd.concat([s, pd.Series({"cash" if by == "asset_class" else CASH: self.cash})])
        total = s.sum()
        return (s / total).sort_values(ascending=False) if total else s

    def to_frame(self) -> pd.DataFrame:
        total = self.total_value
        cash = [{"symbol": CASH, "type": CASH, "quantity": self.cash, "price": 1.0,
                 "value": self.cash, "weight": self.cash / total if total else 0.0, "avg_cost": None,
                 "current_yield": 0.0, "annual_yield": 0.0, "yield_on_cost": None,
                 "annual_income": 0.0}] if self.cash > 0 else []
        return pd.DataFrame(
            cash + [
                {
                    "symbol": h.symbol, "type": KINDS.get(h.kind, h.kind), "quantity": h.quantity, "price": h.price, "value": h.value,
                    "weight": h.value / total if total else 0.0, "avg_cost": h.avg_cost,
                    "current_yield": h.current_yield, "annual_yield": h.annual_yield,
                    "yield_on_cost": h.yield_on_cost, "annual_income": h.annual_income,
                }
                for h in self.holdings
            ]
        )


def cached_dividends(symbol: str) -> DividendInfo:
    """Dividend data from the fundamentals cache (a day old at most; zeros for non-payers and crypto): the
    events hold the payments of the last year, ``dividend_rate`` the expected ones. Raises when Yahoo
    had nothing and nothing is cached, so :func:`build_portfolio` logs it as before (#324)."""
    if "/" in symbol:
        return DividendInfo()
    from tradebot import fundamentals

    snap = fundamentals.load(symbol)
    if snap.error and not snap.events:
        raise RuntimeError(snap.error)
    cutoff = date.today() - timedelta(days=365)
    trailing = sum(e.value or 0.0 for e in snap.events if e.kind == "dividend" and e.day > cutoff)
    forward = snap.fundamentals.dividend_rate or 0.0
    return DividendInfo(forward or trailing, trailing)


def yf_describe(symbol: str) -> tuple[str, str]:
    """(quote type, name) from the fundamentals cache (a day old at most)."""
    from tradebot import fundamentals

    f = fundamentals.load(symbol).fundamentals
    return f.quote_type, f.name


def price_symbol(position: Position) -> str:
    """Exchange balances report bare assets (``BTC``); price them against USDT."""
    if position.asset_class is AssetClass.CRYPTO and "/" not in position.symbol:
        return f"{position.symbol}/USDT"
    return position.symbol


def build_portfolio(
    positions: list[Position],
    price: Callable[[str], float],
    dividends: Callable[[str], DividendInfo] = cached_dividends,
    describe: Callable[[str], tuple[str, str]] | None = None,
    dollar: Callable[[], float] = lambda: 1.0,
) -> PortfolioSummary:
    """``describe(symbol)`` -> (Yahoo's quote type, name) tells ETFs from stocks; without it a stock
    holding counts as a stock (see :func:`security_kind`, :func:`yf_describe`). ``dollar()`` is what a stablecoin is
    worth in the currency of the prices. A position without a price is left out and named in ``missing``."""
    holdings, missing = [], {}
    for pos in positions:
        sym = price_symbol(pos)
        try:
            px = dollar() if pos.symbol in STABLECOINS else price(sym)
        except Exception as exc:
            log.warning("no price for %s: %s", sym, exc)
            missing[pos.symbol] = str(exc) or type(exc).__name__
            continue
        try:
            div = dividends(pos.symbol) if pos.asset_class is AssetClass.STOCK else DividendInfo()
        except Exception as exc:
            log.warning("no dividend data for %s: %s", pos.symbol, exc)
            div = DividendInfo()
        quote_type, name = "", ""
        if describe is not None and pos.asset_class is AssetClass.STOCK:
            try:
                quote_type, name = describe(pos.symbol)
            except Exception as exc:
                log.warning("no description of %s: %s", pos.symbol, exc)
        kind = security_kind(pos.asset_class, quote_type, name)
        holdings.append(Holding(pos.symbol, pos.quantity, px, pos.avg_cost, div, pos.asset_class, kind))
    return PortfolioSummary(holdings, missing=missing)
