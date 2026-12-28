# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Screener's conditions taken apart and put together again (#448), without any GUI.

A filter is an expression for :func:`tradebot.screener.run_screen`, e.g. ``dividend_yield > 0.03``. The simple ones, a
column compared with a number or another column, become a :class:`Condition`; :attr:`Condition.text` writes the same
filter again. Everything else that pandas understands (arithmetic, ``and`` / ``or``) stays text: :func:`parse_filter`
says None. :data:`COLUMNS` is the one place for what the columns are called and mean.

A share is shown and typed as percent: ``dividend_yield > 0.03`` reads "Dividend yield above 3 %". Numbers are kept as
decimals, so nothing is rounded on the way there and back.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from decimal import Decimal

from tradebot.fundamentals import FIELDS


@dataclass(frozen=True)
class Column:
    key: str
    label: str
    group: str
    text: str  #: what it is, in a few words
    unit: str  #: "price", "pct" (a share, shown as percent), "index", "count", "times", "ratio", "money" or "days"
    short: str = ""  #: the label where room is short
    typical: tuple[str, ...] = ()  #: values to pick from, as filters write them
    words: str = ""  #: more words that find it
    stocks: bool = False  #: only companies have it

    @property
    def brief(self) -> str:
        return self.short or self.label


PRICE, VOLUME, FUNDAMENTALS = GROUPS = ("Price and trend", "Volume", "Fundamentals")


def _company(key: str, text: str, typical: tuple[str, ...], short: str = "", words: str = "", stocks: bool = True) -> Column:
    label, kind = FIELDS[key]
    return Column(key, label, FUNDAMENTALS, text, kind, short, typical, words, stocks)


COLUMNS: dict[str, Column] = {c.key: c for c in (
    Column("close", "Price", PRICE, "the latest daily close", "price", typical=("5", "10", "100"), words="last quote"),
    Column("change_1d", "Change, 1 day", PRICE, "since the close before", "pct", "Day", ("-0.03", "0", "0.03"), "gain loss"),
    Column("change_1m", "Change, 1 month", PRICE, "over 21 trading days", "pct", "Month", ("-0.1", "0", "0.1"), "gain loss momentum"),
    Column("change_1y", "Change, 1 year", PRICE, "over 252 trading days", "pct", "Year", ("-0.2", "0", "0.2"), "gain loss momentum"),
    Column("rsi", "RSI", PRICE, "strength of 14 days, 0 to 100: low is oversold", "index", typical=("30", "35", "50", "70"),
           words="relative strength index overbought"),
    Column("sma50", "50-day average", PRICE, "mean close of 50 days", "price", "50-day", words="sma moving average trend"),
    Column("sma200", "200-day average", PRICE, "mean close of 200 days", "price", "200-day", words="sma moving average trend"),
    Column("atr_pct", "Daily range (ATR)", PRICE, "usual range of a day, share of the price", "pct", "Range", ("0.02", "0.04", "0.06"),
           "volatility average true range"),
    Column("avg_volume", "Average volume", VOLUME, "units traded a day, mean of 20 days", "count", "Volume",
           ("100000", "1000000", "10000000"), "liquidity"),
    Column("volume_ratio", "Volume against average", VOLUME, "the last day's volume over the average", "times", "Volume ×",
           ("1.5", "2", "3"), "unusual relative"),
    _company("market_cap", "price times shares, in the currency traded in", ("1000000000", "10000000000", "100000000000"),
             words="market value capitalisation size", stocks=False),
    _company("pe", "price over the last year's earnings", ("10", "15", "25"), words="price earnings ratio valuation"),
    _company("forward_pe", "price over the expected earnings", ("10", "15", "25"), words="price earnings ratio valuation"),
    _company("ps", "price over a year's sales", ("1", "3", "10"), words="price sales ratio valuation"),
    _company("profit_margin", "profit per unit of sales", ("0", "0.1", "0.2"), "Margin", "net income"),
    _company("operating_margin", "profit of the business before interest and tax", ("0", "0.1", "0.2"), "Op. margin", "ebit"),
    _company("revenue_growth", "sales against a year ago", ("0", "0.1", "0.2"), "Sales growth", "sales"),
    _company("earnings_growth", "profit against a year ago", ("0", "0.1", "0.2"), "Profit growth", "profit"),
    _company("dividend_yield", "yearly payout, share of the price", ("0.02", "0.03", "0.05"), "Dividend", "income payout"),
    Column("days_to_earnings", "Days to earnings", FUNDAMENTALS, "until the next report", "days", "Days to report", ("7", "14", "30"),
           "quarterly results calendar", True),
)}

#: comparison -> how it reads
OPS = {">": "above", ">=": "at least", "<": "below", "<=": "at most", "==": "is", "!=": "is not"}

_NUMBER = r"[-+]?(?:(?:0|[1-9]\d*)(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?"
_FILTER = re.compile(rf"\s*([A-Za-z_]\w*)\s*(>=|<=|==|!=|>|<)\s*([A-Za-z_]\w*|{_NUMBER})\s*")
_MANY = {"k": 3, "m": 6, "b": 9, "t": 12}
_DIGITS = 25  #: longer numbers would be rounded, so they stay text


@dataclass(frozen=True)
class Condition:
    """``column`` compared with a number (as the filter writes it, so a share) or with another column's key."""

    column: str
    op: str
    value: Decimal | str

    @property
    def text(self) -> str:
        """The filter for the Screener."""
        return f"{self.column} {self.op} {self.value if isinstance(self.value, str) else plain(self.value)}"

    @property
    def words(self) -> str:
        return f"{COLUMNS[self.column].label} {OPS[self.op]} {show_value(self.column, self.value, brief=False)}"


def plain(number: Decimal) -> str:
    """Without an exponent and trailing zeros."""
    text = format(number, "f")
    text = text.rstrip("0").rstrip(".") if "." in text else text
    return "0" if text in ("-0", "") else text


def split_filters(text: str) -> list[str]:
    return [f.strip() for f in text.split(";") if f.strip()]


def parse_filter(text: str) -> Condition | None:
    """The condition ``text`` writes; None when it is anything but a column, a comparison and a number or column."""
    m = _FILTER.fullmatch(text)
    if m is None or m[1] not in COLUMNS:
        return None
    if m[3][0].isalpha() or m[3][0] == "_":
        return Condition(m[1], m[2], m[3]) if m[3] in COLUMNS else None
    number = Decimal(m[3])
    if len(number.as_tuple().digits) > _DIGITS or abs(number.as_tuple().exponent) > _DIGITS:
        return None
    return Condition(m[1], m[2], number)


def columns_in(text: str) -> list[str]:
    """The columns a filter uses, in the order they are named."""
    return [w for w in dict.fromkeys(re.findall(r"[A-Za-z_]\w*", text)) if w in COLUMNS]


def show_value(column: str, value: Decimal | str, brief: bool = True) -> str:
    """The value as the page shows it for ``column``: ``3 %``, ``10B``, ``200-day``."""
    if isinstance(value, str):
        return COLUMNS[value].brief if brief else COLUMNS[value].label
    unit = COLUMNS[column].unit
    if unit == "pct":
        return f"{plain(value.scaleb(2))} %"
    if unit in ("money", "count"):
        for letter, power in (("T", 12), ("B", 9), ("M", 6)):
            if abs(value) >= 10 ** power:
                return plain(value.scaleb(-power)) + letter
    return plain(value) + ("×" if unit == "times" else "")


def find_column(text: str) -> str | None:
    """The column called ``text``: its key, label or short label."""
    text = text.strip().lower()
    return next((k for k, c in COLUMNS.items() if text in (k, c.label.lower(), c.brief.lower())), None)


def read_value(column: str, text: str) -> Decimal | str:
    """What :func:`show_value` shows, or somebody typed, as the filter's value. Raises ValueError with what to do."""
    text = text.strip()
    if not text:
        raise ValueError("Type a number or pick a column")
    if other := find_column(text):
        if other == column:
            raise ValueError("Compare it with a number or another column")
        return other
    unit = COLUMNS[column].unit
    m = re.fullmatch(rf"({_NUMBER})\s*([%×x]|[kKmMbBtT])?", text.replace("−", "-"))
    if m is None:
        if re.fullmatch(r"[-+]?[\d.,]*\d[\d.,]*\s*\D?", text) and "," in text:
            raise ValueError("Write the number with a point and without a comma: 1000 or 3.5")
        raise ValueError(f"‘{text}’ is neither a number nor a column")
    number, mark = Decimal(m[1]), (m[2] or "").lower()
    if mark == "%" and unit != "pct":
        raise ValueError(f"{COLUMNS[column].label} is not a percentage")
    if mark in _MANY:
        number = number.scaleb(_MANY[mark])
    if unit == "pct":
        number = number.scaleb(-2)
    if len(number.as_tuple().digits) > _DIGITS or abs(number.as_tuple().exponent) > _DIGITS:
        raise ValueError("The number is too long")
    return number


# -- while typing -------------------------------------------------------------------------------------
@dataclass(frozen=True)
class Draft:
    """A condition being typed, as far as it goes."""

    column: str | None = None
    op: str | None = None
    rest: str = ""  #: what follows the parts that are clear


def _starts(text: str, names: dict[str, str]) -> tuple[str, str] | None:
    """The longest of ``names`` (written -> means) that ``text`` starts with as a whole word, and what follows it."""
    low = text.lower()
    for name in sorted(names, key=len, reverse=True):
        after = text[len(name):]
        if low.startswith(name) and after and (after[0].isspace() or after[0] in "<>=!"):
            return names[name], after.lstrip()
    return None


def read_draft(text: str) -> Draft:
    """How far ``text`` is: ``close`` -> still the column, ``close `` -> the comparison comes, ``close > `` -> the value."""
    text = text.lstrip()
    found = _starts(text, {n: k for k, c in COLUMNS.items() for n in (k, c.label.lower())})
    if found is None:
        return Draft(rest=text)
    column, rest = found
    if m := re.match(r"(>=|<=|==|!=|>|<)\s*", rest):
        return Draft(column, m[1], rest[m.end():])
    if op := _starts(rest, {name: op for op, name in OPS.items()}):
        if not (op[0] == "==" and op[1] and "not".startswith(op[1].lower())):  # "is n": on the way to "is not"
            return Draft(column, op[0], op[1])
    return Draft(column, None, rest)


def parse_draft(text: str) -> Condition | None:
    """``text`` as a condition when it is a whole one. What is a filter keeps its meaning (``change_1m > 0.1`` is 10 %);
    in words, or with a sign, the value is what the page shows (``Change, 1 month above 10``)."""
    if found := parse_filter(text):
        return found
    draft = read_draft(text)
    if not draft.op or not draft.rest.strip():
        return None
    try:
        return Condition(draft.column, draft.op, read_value(draft.column, draft.rest))
    except ValueError:
        return None


def find_columns(query: str) -> tuple[list[Column], list[Column]]:
    """The columns whose name matches ``query``, best first, and others that have to do with it."""
    q = query.strip().lower()
    if not q:
        return list(COLUMNS.values()), []

    def rank(c: Column) -> int | None:
        names = (c.label.lower(), c.key, c.brief.lower())
        if q in names:
            return 0
        if any(n.startswith(q) for n in names):
            return 1
        if any(w.startswith(q) for n in names for w in re.split(r"[\s_(-]+", n)):
            return 2
        return None

    ranked = sorted(((r, i, c) for i, c in enumerate(COLUMNS.values()) if (r := rank(c)) is not None), key=lambda x: x[:2])
    named = [c for *_, c in ranked]
    about = [c for c in COLUMNS.values() if c not in named
             and any(w.startswith(q) for w in re.split(r"\W+", f"{c.words} {c.text} {c.group}".lower()))]
    return named, about


def comparable(column: str) -> list[Column]:
    """The other columns with the same unit: a price with an average, a change with a change."""
    unit = COLUMNS[column].unit
    return [c for c in COLUMNS.values() if c.key != column and c.unit == unit]


_sample = None


def check(text: str) -> str:
    """Why the Screener could not use the filter ``text``, "" when it can. Asks pandas with a made-up row, so nothing
    is loaded and what is valid is exactly what a run accepts."""
    if parse_filter(text):
        return ""
    global _sample
    import pandas as pd

    if _sample is None:
        _sample = pd.DataFrame([{"symbol": "A", **dict.fromkeys(COLUMNS, 1.0)}])
    try:
        _sample.query(text, engine="python")
    except pd.errors.UndefinedVariableError as exc:
        name = re.search(r"'([^']+)'", str(exc))
        return f"There is no column ‘{name[1]}’" if name else str(exc)
    except Exception:  # a syntax error, a type that can't be compared, a result that is not yes or no
        return "Not a condition. Write a column, a comparison and a value, like rsi < 35"
    return ""
