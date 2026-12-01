# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The price of a holding on every day (#309): the quote converted to the account's currency, and
for physically backed crypto products (ETPs) the option to price them by the coin itself.

* :func:`to_base` turns a close series quoted in another currency (pence included) into euros
  with the day's rate, never mixing units.
* A physical crypto ETP holds a fixed amount of the coin per share, the *entitlement*, which the fee
  shrinks a little every day. The coin trades around the clock and has far more history than the
  product, so the product's value on a day the product did not trade (nights, weekends, before its
  listing) is the coin's price times the entitlement. The issuers' published entitlements are not a
  stable machine-readable source, so :func:`entitlement_series` derives it: the median of
  product close / coin close over the trailing days both have data (the median shrugs off a bad
  quote, the trailing window follows the fee's decay: about 1.5% a year is 0.06% over a 15-day lag).
  A product is only priced by a coin when its name names exactly one (:func:`underlying_coin`).
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass, field

import pandas as pd

from tradebot.portfolio_analytics import _daily, _day

BASE = "EUR"

#: days of overlap the entitlement is the median over
ENTITLEMENT_WINDOW = 30
#: fewest days both series must have before an entitlement is trusted
MIN_OVERLAP = 5

#: coin names as an issuer writes them in a product's name -> the coin's euro pair
COINS = {"bitcoin": "BTC/EUR", "ethereum": "ETH/EUR", "ether": "ETH/EUR", "solana": "SOL/EUR",
         "xrp": "XRP/EUR", "cardano": "ADA/EUR", "polkadot": "DOT/EUR", "litecoin": "LTC/EUR",
         "chainlink": "LINK/EUR", "avalanche": "AVAX/EUR", "polygon": "POL/EUR",
         "dogecoin": "DOGE/EUR", "stellar": "XLM/EUR", "cosmos": "ATOM/EUR"}
#: what makes a product physically backed by its coin (a basket, a future or a miners' ETF is not)
_BACKED = re.compile(r"\b(physical|physically|backed|staked|etp|etc|spot)\b", re.IGNORECASE)
_NOT_ONE_COIN = re.compile(r"\b(basket|index|top|miners|mining|futures?|blockchain|short|leveraged|"
                           r"2x|3x|inverse|multi|crypto market)\b", re.IGNORECASE)
#: Yahoo's names for quote currencies that are a fraction of the unit
_SUBUNITS = {"GBp": ("GBP", 100.0), "GBX": ("GBP", 100.0), "ZAc": ("ZAR", 100.0),
             "ILA": ("ILS", 100.0)}


def underlying_coin(name: str) -> str | None:
    """The coin's euro pair (``BTC/EUR``) a physically backed product holds, from its name; None
    when the name is no such product or names several coins: it is then priced by its own quote."""
    if not name or not _BACKED.search(name) or _NOT_ONE_COIN.search(name):
        return None
    pairs = {pair for word, pair in COINS.items() if re.search(rf"\b{word}\b", name, re.IGNORECASE)}
    return pairs.pop() if len(pairs) == 1 else None


def entitlement_series(product: pd.Series, coin: pd.Series, window: int = ENTITLEMENT_WINDOW
                       ) -> pd.Series:
    """The coin per share on every day the coin has a close (UTC days): the median of product / coin
    over the last ``window`` days with both, carried forward after the product's last close and back
    before its first. Empty when the two share fewer than :data:`MIN_OVERLAP` days."""
    p, c = _daily(product), _daily(coin)
    ratio = (p / c).dropna()
    ratio = ratio[ratio > 0]
    if len(ratio) < MIN_OVERLAP:
        return pd.Series(dtype=float)
    rolling = ratio.rolling(window, min_periods=MIN_OVERLAP).median().bfill()
    return rolling.reindex(rolling.index.union(c.index)).ffill().bfill().reindex(c.index)


def price_by_coin(product: pd.Series, coin: pd.Series) -> pd.Series | None:
    """The product's price on every day of the coin's history: coin close x entitlement; the
    product's own close where it traded (the market's price, with its premium). None when no
    entitlement can be derived."""
    ent = entitlement_series(product, coin)
    if ent.empty:
        return None
    derived = _daily(coin) * ent
    own = _daily(product)
    both = derived.index.intersection(own.index)
    derived.loc[both] = own.loc[both]
    return derived


def to_base(close: pd.Series, currency: str, rate: pd.Series | None = None) -> pd.Series | None:
    """``close`` in euros. ``currency`` is Yahoo's code (``GBp`` is pence); ``rate`` the units of
    that currency per euro on each day (Yahoo's ``EURUSD=X``), carried over weekends. A subunit is
    divided into its unit first. None when the currency is not euro and no rate is given: the price
    is then not used rather than guessed."""
    if not currency or currency.upper() == BASE:
        return close
    unit, divisor = _SUBUNITS.get(currency, (currency.upper(), 1.0))
    c = _daily(close) / divisor
    if unit == BASE:
        return c
    if rate is None or not len(rate):
        return None
    r = _daily(rate)
    r = r.reindex(r.index.union(c.index)).ffill().bfill().reindex(c.index)
    return c / r


def mentions_coin(name: str) -> bool:
    """Whether a name looks like a crypto product at all (it names a coin and is backed or an ETP)."""
    return bool(name and _BACKED.search(name)
                and any(re.search(rf"\b{w}\b", name, re.IGNORECASE) for w in COINS))


@dataclass
class PriceRules:
    """How the closes of an analysis become euro prices, with a note per symbol where it mattered.

    ``currency_of(symbol)`` is the quote currency, ``fx(currency)`` its units per euro (None: no rate),
    ``names`` the product names by symbol and ``by_coin`` the setting "Price crypto ETPs by the coin
    itself" (off: every product by its own quote). ``notes`` fills as :meth:`apply` runs."""

    currency_of: Callable[[str], str] | None = None
    fx: Callable[[str], pd.Series | None] | None = None
    names: dict[str, str] = field(default_factory=dict)
    by_coin: bool = False
    notes: dict[str, str] = field(default_factory=dict)

    def apply(self, sym: str, close: pd.Series | None,
              load: Callable[[str], pd.Series | None]) -> pd.Series | None:
        """The euro price series of ``sym`` from its raw ``close`` (``load`` gets other symbols)."""
        if close is None or not len(close):
            return close
        cur = self.currency_of(sym) if self.currency_of else ""
        if cur and cur != BASE:
            converted = to_base(close, cur, self.fx(cur) if self.fx else None)
            if converted is None:
                self.notes[sym] = f"quoted in {cur} and no exchange rate: valued at its trade price"
                return None
            close = converted
        name = self.names.get(sym, "")
        if self.by_coin and mentions_coin(name):
            pair = underlying_coin(name)
            coin = load(pair) if pair else None
            derived = price_by_coin(close, coin) if coin is not None and len(coin) else None
            if derived is not None:
                self.notes[sym] = f"priced by {pair} x entitlement"
                return derived
            why = "its underlying is not unambiguous" if pair is None else f"no {pair} history"
            self.notes[sym] = f"own price: {why}"
        return close


#: a step in the closes this large (fraction) that the fills confirm is a break in the history
BREAK = 0.15
#: closes more than this many days before a fill are no comparison for it
NEAR_DAYS = 4


def _fill_ratios(close: pd.Series, fills: list[dict]) -> list[tuple[pd.Timestamp, float]]:
    """``(day, fill price / the close on or just before that day)`` for the fills, oldest first."""
    out = []
    for f in sorted(fills, key=lambda f: _day(f["time"])):
        d = _day(f["time"])
        near = close[(close.index <= d) & (close.index >= d - pd.Timedelta(days=NEAR_DAYS))]
        if near.empty or not near.iloc[-1] > 0 or not float(f["price"]) > 0:
            continue
        out.append((d, float(f["price"]) / float(near.iloc[-1])))
    return out


def rebase_to_fills(close: pd.Series, fills: list[dict]) -> tuple[pd.Series, str | None]:
    """``close`` with its history made continuous with the prices the account really traded at, and a
    note saying so (None when nothing changed).

    Yahoo rewrites the history of a security behind a capital measure (a rights issue, a reduction,
    a restructuring) without a split on record: the old closes are scaled, the broker's fills at the
    time are not, so the fills sit a constant factor off the closes before the measure and on them
    after. The fills are grouped in runs of a similar fill/close ratio; between two runs whose ratio
    differs by more than :data:`BREAK`, the day with the largest step in the closes is the break
    (it must step the same way), and the closes before it are multiplied by the ratio of the runs, so
    the earlier fills sit on them as the later ones do. The latest run is the reference. Fills without
    a break in the closes between them (a bad quote, a spread) change nothing."""
    c = _daily(close)
    pts = _fill_ratios(c, fills)
    runs: list[list[tuple[pd.Timestamp, float]]] = []
    for pt in pts:
        if runs and abs(pt[1] / pd.Series([r for _, r in runs[-1]]).median() - 1) <= BREAK:
            runs[-1].append(pt)
        else:
            runs.append([pt])
    scaled, notes = c.astype(float), []
    for k in range(len(runs) - 1, 0, -1):
        before, after = runs[k - 1], runs[k]
        a = pd.Series([r for _, r in before]).median()
        b = pd.Series([r for _, r in after]).median()
        span = c[(c.index > before[-1][0]) & (c.index <= after[0][0])]
        steps = (c / c.shift(1)).reindex(span.index).dropna()
        if steps.empty:
            continue
        day = (steps.map(lambda s: abs(s - 1) if s > 0 else 0)).idxmax()
        step = float(steps[day])
        if abs(step - 1) < BREAK or (step > 1) != (a > b):
            continue
        factor = a / b
        scaled[scaled.index < day] *= factor
        notes.append(f"history before {day:%Y-%m-%d} scaled x{factor:.2f} to match your trades (the "
                     "data provider adjusted it for a capital measure)")
    if not notes:
        return close, None
    return scaled, "; ".join(notes)
