# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The inputs of the performance page from a broker's transaction export (#309): the dated events
(:mod:`tradebot.ledger`) with the tickers their ISINs resolve to (:mod:`tradebot.isin`, by price
history), and the rules that make every close a euro price (:mod:`tradebot.portfolio_prices`).

Used by the CLI and the desktop page; the Android app does the same from its stored import."""

from __future__ import annotations

import logging
from dataclasses import dataclass, field

import pandas as pd

from tradebot.portfolio_prices import PriceRules

log = logging.getLogger(__name__)


@dataclass
class Account:
    """What the analysis needs from an export: ``fills``, ``moves`` and ``cash`` (see
    :func:`tradebot.ledger.account_inputs`), the product ``names`` by symbol and what failed."""

    fills: list[dict] = field(default_factory=list)
    moves: list[dict] = field(default_factory=list)
    cash: list[dict] = field(default_factory=list)
    names: dict[str, str] = field(default_factory=dict)
    failed: list[str] = field(default_factory=list)

    def __bool__(self) -> bool:
        return bool(self.fills or self.moves or self.cash)


def load_account(brokers: list[str], data=None, resolve=None) -> Account:
    """The account of every broker in ``brokers`` that has a transaction export configured. A broker
    whose file can't be read is named in ``failed``; ``resolve`` (default :func:`tradebot.isin.resolve`)
    maps ISINs to tickers, given the first trade of each."""
    from tradebot import isin
    from tradebot.brokers import create_broker
    from tradebot.ledger import account_inputs, isin_relations, ledger_events

    out, events, known, related = Account(), [], {}, {}
    for name in brokers:
        b = create_broker(name, data=data)
        if not hasattr(b, "transactions"):
            continue
        try:
            rows = b.transactions()
            known |= b.isin_tickers()
        except (OSError, ValueError) as exc:
            out.failed.append(f"{name}: {exc}")
            continue
        events += ledger_events(rows)
        for k, v in isin_relations(rows).items():
            related[k] = list(dict.fromkeys(related.get(k, []) + v))
    first: dict[str, object] = {}
    for ev in sorted(events, key=lambda e: e.time):
        if ev.isin:
            first.setdefault(ev.isin, ev.time.date())
    tickers = (resolve or isin.resolve)(list(first), known, first_trade=first,
                                        related=related) if first else {}
    out.fills, out.moves, out.cash = account_inputs(events, tickers)
    out.names = {tickers.get(ev.isin) or ev.isin: ev.name for ev in events if ev.isin and ev.name}
    return out


def price_rules(engine, names: dict[str, str], by_coin: bool = False) -> PriceRules:
    """The rules of one analysis: quote currencies from Yahoo, rates as ``EUR<code>=X`` daily closes."""
    currencies: dict[str, str] = {}
    rates: dict[str, pd.Series | None] = {}

    def ask(sym: str) -> str:
        import yfinance as yf

        return str(yf.Ticker(sym).fast_info.get("currency") or "")

    def currency_of(sym: str) -> str:
        if sym not in currencies:
            try:
                from tradebot.symbols import kept_currency

                currencies[sym] = kept_currency(sym, ask)
            except Exception as exc:  # an unknown symbol raises inside yfinance in several ways
                log.debug("no currency for %s: %s", sym, exc)
                currencies[sym] = ""
        return currencies[sym]

    def fx(currency: str) -> pd.Series | None:
        unit = {"GBp": "GBP", "GBX": "GBP", "ZAc": "ZAR", "ILA": "ILS"}.get(currency, currency.upper())
        if unit == "EUR":
            return None
        if unit not in rates:
            try:
                rates[unit] = engine.get_ohlc(f"EUR{unit}=X", "1d")["close"]
            except Exception as exc:
                log.warning("no EUR%s rate: %s", unit, exc)
                rates[unit] = None
        return rates[unit]

    return PriceRules(currency_of=currency_of, fx=fx, names=names, by_coin=by_coin)


def cash_of(brokers: list[str], data=None) -> float:
    """The cash balance of the brokers' transaction exports (0 without one): the money on the account
    after the last booked row. Only reads the files, no network."""
    from tradebot.brokers import create_broker
    from tradebot.ledger import ledger_events

    total = 0.0
    for name in brokers:
        b = create_broker(name, data=data)
        if not hasattr(b, "transactions"):
            continue
        try:
            total += sum(ev.cash for ev in ledger_events(b.transactions()))
        except (OSError, ValueError) as exc:
            log.warning("no cash balance for %s: %s", name, exc)
    return max(total, 0.0)
