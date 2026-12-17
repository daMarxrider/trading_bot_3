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

from tradebot.portfolio_prices import BASE as BASE_BOOKED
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


def price_rules(engine, names: dict[str, str], by_coin: bool = False, base: str | None = None
                ) -> PriceRules:
    """The rules of one analysis: everything in ``base`` (default: the portfolio currency, #347),
    quote currencies from Yahoo, rates as ``<base><code>=X`` daily closes. For the journal's fills
    as much as an export's: a share bought in euros but listed in yen is worth its yen close in
    euros."""
    from tradebot.config import portfolio_currency

    base = (base or portfolio_currency()).upper()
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

    def fx(unit: str) -> pd.Series | None:
        if unit not in rates:
            try:
                rates[unit] = engine.get_ohlc(f"{base}{unit}=X", "1d")["close"]
            except Exception as exc:
                log.warning("no %s%s rate: %s", base, unit, exc)
                rates[unit] = None
        return rates[unit]

    return PriceRules(currency_of=currency_of, fx=fx, names=names, by_coin=by_coin, base=base)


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


def value_holdings(positions: dict[str, list], engine, rules: PriceRules, describe=None,
                   dividends=None):
    """The :class:`~tradebot.portfolio.PortfolioSummary` of ``positions`` (broker -> its positions)
    with every amount in the portfolio currency (#347): the price by its quote currency, the cost
    by the currency the broker booked it in, the dividends per share by the listing's. A holding
    whose currency has no rate is left out and logged, not valued at a guess. ``describe``
    defaults to Yahoo's quote type and name (:func:`~tradebot.portfolio.yf_describe`)."""
    from dataclasses import replace

    from tradebot.portfolio import (
        DividendInfo,
        build_portfolio,
        cached_dividends,
        price_symbol,
        yf_describe,
    )

    dividends, describe = dividends or cached_dividends, describe or yf_describe

    notes: dict[str, tuple[str, pd.Timestamp]] = {}

    def price(sym: str) -> float:
        px = rules.amount(latest_price(engine, sym, notes), rules.quote_of(sym))
        if px is None:
            raise LookupError(f"no {rules.base} rate for {rules.quote_of(sym)}")
        return px

    def dividends_of(sym: str) -> DividendInfo:
        d = dividends(sym)
        cur = rules.quote_of(sym)
        fwd, trail = rules.amount(d.forward_annual, cur), rules.amount(d.trailing_annual, cur)
        return DividendInfo(fwd or 0.0, trail or 0.0)

    converted = []
    for broker, held in positions.items():
        for p in held:
            cost = rules.amount(p.avg_cost, rules.booked_in(price_symbol(p), broker))
            converted.append(replace(p, avg_cost=cost))
    pf = build_portfolio(converted, price, dividends_of, describe)
    pf.currency = rules.base
    pf.price_notes = {sym: note for sym, (note, _) in notes.items()}
    pf.price_days = {sym: day for sym, (_, day) in notes.items()}
    return pf


#: how far back a security known only by ISIN may have traded on gettex and still be valued at
#: that trade (it trades on few days; #382)
GETTEX_LOOKBACK = pd.Timedelta(days=400)


def latest_price(engine, sym: str, notes: dict[str, tuple[str, pd.Timestamp]]) -> float:
    """``engine.latest_price``: the last close of the last ten days. When there is none, a security
    known only by ISIN may take its last gettex trade (they trade on few days) up to
    :data:`GETTEX_LOOKBACK` old, if gettex is switched on; read from the gettex store only, no other
    provider is asked again. A gettex price goes into ``notes`` as (note, day of the trade)."""
    from tradebot.data import gettex
    from tradebot.data.providers import DataUnavailable

    isin = sym.strip().upper()
    gettex_on = gettex.is_isin(isin) and gettex.enabled()
    try:
        if not hasattr(engine, "latest_close"):
            return engine.latest_price(sym)
        price, source, day = engine.latest_close(sym)
    except DataUnavailable:
        if not gettex_on:
            raise
        days = gettex.GettexStore().candles(isin, "1d")
        now = pd.Timestamp.now(tz="UTC")
        if days is None or days.empty or now - days.index[-1] > GETTEX_LOOKBACK:
            raise
        notes[sym] = _gettex_note(days.index[-1])
        return float(days["close"].iloc[-1])
    if gettex_on and source == gettex.SOURCE:  # the fallback chain answered with gettex: say so
        notes[sym] = _gettex_note(day)
    return price


def _gettex_note(day: pd.Timestamp) -> tuple[str, pd.Timestamp]:
    from tradebot.data import gettex

    local = day.tz_convert(gettex.TIME_ZONE)
    return f"{gettex.LABEL}, last trade {local:%Y-%m-%d}", local


def realisations_in(rules: PriceRules, sales: list | None, currency: str = BASE_BOOKED
                    ) -> list | None:
    """Realised sales (:class:`~tradebot.ledger.Realisation`, booked in ``currency``) in the
    portfolio currency at each sale's day; one without a rate stays as booked."""
    from dataclasses import replace

    if sales is None:
        return None
    out = []
    for s in sales:
        proceeds = rules.amount(s.proceeds, currency, s.day)
        cost = rules.amount(s.cost, currency, s.day)
        missing = proceeds is None or cost is None
        out.append(s if missing else replace(s, proceeds=proceeds, cost=cost))
    return out
