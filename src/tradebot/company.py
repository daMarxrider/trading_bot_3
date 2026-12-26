# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""One company, fund or coin on one page (#435): a flow (:func:`flow_of`: where a company's sales
went, what is inside a fund, how many coins there are) and six plain questions with their answers
(:func:`questions`).

The accounts come from Yahoo Finance, four or five years of them, cached for an
hour. They are incomplete and don't always add up (a gross profit that isn't
sales minus cost, a bank without an operating profit), so every step of the flow is worked out from
sales, cost, operating profit and profit, and whatever is left is shown as its own part (unless it is
too small to see). A figure the
source doesn't have is None and is left out, never 0.

Yahoo knows some coins by another name: its ``TON-USD`` is a worthless namesake of the Toncoin. A
coin is therefore only taken when its price fits the one the exchanges give (:func:`fetch_raw`).
"""

from __future__ import annotations

import json
import logging
import math
import re
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import date, datetime, timezone

from tradebot.config import os_cache_dir
from tradebot.data.currency import split_subunit
from tradebot.data.market import base_asset, is_crypto
from tradebot import fundamentals
from tradebot.xray import short_name

log = logging.getLogger(__name__)

CACHE_SECONDS = 3600  # it carries the price too
CACHE_VERSION = 1
#: a year's figure -> the source's rows, the first one it has
ACCOUNTS = {
    "sales": ("Operating Revenue", "Total Revenue"),
    "cost": ("Cost Of Revenue",),
    "gross": ("Gross Profit",),
    "research": ("Research And Development",),
    "selling": ("Selling General And Administration",),
    "operating": ("Operating Income",),
    "tax": ("Tax Provision",),
    "minority": ("Minority Interests",),  # negative: the profit that belongs to other owners
    "profit": ("Net Income",),
    "dividends": ("Cash Dividends Paid",),
    "buybacks": ("Repurchase Of Capital Stock",),
    "cash_flow": ("Free Cash Flow",),
    "shares": ("Ordinary Shares Number",),  # adjusted for later splits, like the prices
}
INFO = ("name", "longName", "shortName", "sector", "industry", "country", "fullTimeEmployees", "quoteType", "currency",
        "financialCurrency", "regularMarketPrice", "previousClose", "marketCap", "trailingPE", "forwardPE",
        "priceToBook", "priceToSalesTrailing12Months", "enterpriseToEbitda", "returnOnEquity", "grossMargins",
        "operatingMargins", "profitMargins", "revenueGrowth", "earningsGrowth", "totalCash", "totalDebt",
        "freeCashflow", "dividendRate", "payoutRatio", "targetLowPrice", "targetMeanPrice", "targetHighPrice",
        "numberOfAnalystOpinions", "regularMarketChangePercent", "totalAssets", "netExpenseRatio", "category",
        "fundFamily", "fundInceptionDate", "firstTradeDateMilliseconds", "startDate", "circulatingSupply",
        "totalSupply", "maxSupply", "volume24Hr", "website")  # fmt: skip
SECTORS = {"realestate": "Real estate", "consumer_cyclical": "Consumer goods, cyclical", "basic_materials": "Materials",
           "consumer_defensive": "Everyday goods", "technology": "Technology", "communication_services": "Communication",
           "financial_services": "Finance", "utilities": "Utilities", "industrials": "Industry", "energy": "Energy",
           "healthcare": "Health"}
RATINGS = {"aaa": "Rated AAA", "aa": "Rated AA", "a": "Rated A", "bbb": "Rated BBB", "bb": "Rated BB", "b": "Rated B",
           "below_b": "Rated below B", "other": "Not rated"}
CLASSES = {"stockPosition": "Stocks", "bondPosition": "Bonds", "cashPosition": "Cash", "preferredPosition": "Preferred shares",
           "convertiblePosition": "Convertible bonds", "otherPosition": "Other"}
SAME_PRICE = 0.15  #: two quotes of one coin differ less than this
SLIVER = 0.003  #: a remainder below this share of sales isn't worth a bar
KINDS = {"EQUITY": "company", "ETF": "fund", "MUTUALFUND": "fund", "CRYPTOCURRENCY": "coin"}
NOT_HERE = "This page shows companies, funds and coins. Ratios, indices, futures and currencies have no such figures."
SIGNS = {"EUR": "€", "USD": "$", "GBP": "£", "JPY": "¥"}


@dataclass
class Year:
    """A business year's accounts, in the currency of the accounts."""

    end: date
    sales: float | None = None
    cost: float | None = None
    gross: float | None = None
    research: float | None = None
    selling: float | None = None
    operating: float | None = None
    tax: float | None = None
    minority: float | None = None
    profit: float | None = None
    dividends: float | None = None  #: paid out, positive
    buybacks: float | None = None  #: spent, positive
    cash_flow: float | None = None
    shares: float | None = None

    @property
    def label(self) -> str:
        return str(self.end.year)


@dataclass
class Quarter:
    """A quarter's profit per share beside what analysts had expected."""

    day: date
    expected: float | None
    reported: float | None


@dataclass
class Company:
    symbol: str
    info: dict = field(default_factory=dict)
    years: list[Year] = field(default_factory=list)  #: oldest first
    prices: list[tuple[date, float]] = field(default_factory=list)  #: daily closes, split-adjusted
    total: list[tuple[date, float]] = field(default_factory=list)  #: the same with dividends reinvested
    dividends: list[tuple[date, float]] = field(default_factory=list)  #: per share, in the price's unit
    quarters: list[Quarter] = field(default_factory=list)  #: newest first
    holdings: list[tuple[str, str, float]] = field(default_factory=list)  #: a fund's largest: symbol, name, share
    classes: dict[str, float] = field(default_factory=dict)  #: a fund's stocks, bonds, ...: shares of it
    sectors: dict[str, float] = field(default_factory=dict)  #: shares of its stocks
    ratings: dict[str, float] = field(default_factory=dict)  #: shares of its bonds
    fetched: float = 0.0
    error: str = ""

    def num(self, key: str) -> float | None:
        return _num(self.info.get(key))

    @property
    def name(self) -> str:
        first = self.info.get("name") if self.kind == "coin" else None
        return str(first or self.info.get("longName") or self.info.get("shortName") or self.symbol)

    @property
    def kind(self) -> str:
        """``company``, ``fund`` or ``coin``; empty for anything else."""
        kind = KINDS.get(str(self.info.get("quoteType") or "").upper(), "")
        # Yahoo calls a gold or commodity note (4GLD.DE) a stock, but it has neither accounts nor a sector
        return "fund" if kind == "company" and not self.years and not self.info.get("sector") else kind

    @property
    def financial(self) -> bool:
        """A bank or insurer: its accounts have no cost of sales, and borrowing is its business."""
        return self.info.get("sector") == "Financial Services"

    @property
    def currency(self) -> str:
        """The price's currency as quoted, ``GBp`` for pence."""
        return str(self.info.get("currency") or "")

    @property
    def books(self) -> str:
        """The currency of the accounts."""
        return str(self.info.get("financialCurrency") or split_subunit(self.currency)[0])

    @property
    def next_results(self) -> date | None:
        today = date.today()
        return min((q.day for q in self.quarters if q.reported is None and q.day >= today), default=None)


def _num(v) -> float | None:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if math.isfinite(f) else None


# -- how figures read ----------------------------------------------------------------------------


def sign(currency: str) -> str:
    return SIGNS.get(currency, "")


def big(v: float, currency: str) -> str:
    """``€36.8 bn``, ``€850 m``, ``3,809 bn TWD``: an amount from the accounts."""
    a = abs(v)
    n, unit = (a / 1e9, " bn") if a >= 9.5e8 else (a / 1e6, " m") if a >= 1e5 else (a, "")
    text = f"{n:,.0f}" if not unit or n >= (1000 if unit == " bn" else 100) else f"{n:,.1f}"
    minus = "-" if v < 0 else ""
    s = sign(currency)
    return f"{minus}{s}{text}{unit}" if s else f"{minus}{text}{unit} {currency}".rstrip()


def count(v: float) -> str:
    """A number of coins: ``20.1 m``."""
    return big(v, "") if v >= 1e6 else f"{v:,.0f}"


def per_share(v: float, currency: str, digits: int = 2) -> str:
    """A price or dividend per share; pence keep their p."""
    if currency == "GBp":
        return f"{v:,.{0 if abs(v) >= 100 else 1}f}p"
    s = sign(currency)
    return f"{s}{v:,.{digits}f}" if s else f"{v:,.{digits}f} {currency}".rstrip()


# -- the money flow ------------------------------------------------------------------------------


@dataclass
class Node:
    """A bar of the flow. ``kind``: ``money`` (still the company's), ``cost``, ``paid`` (to the
    shareholders) or ``extra`` (comes in from outside this year's sales)."""

    id: str
    label: str
    value: float
    kind: str
    column: int


@dataclass
class Flow:
    """``links``: from, to, how much. What enters and leaves a bar is its value, except what comes
    out of nowhere (``sales``, ``extra``) or ends."""

    nodes: list[Node] = field(default_factory=list)
    links: list[tuple[str, str, float]] = field(default_factory=list)

    def node(self, node_id: str) -> Node:
        return next(n for n in self.nodes if n.id == node_id)


def _split(flow: Flow, source: str, column: int, parts: list[tuple[str, str, float, str]], gap: tuple[str, str]):
    """Divides ``source`` into ``parts`` (id, label, value, kind) in the next column. When they are
    more than it has, the rest comes in through an extra bar named by ``gap`` (id, label)."""
    small = flow.nodes[0].value * SLIVER
    parts = [p for p in parts if p[2] > (small if p[0] in ("other", "interest") else 0)]
    have, need = flow.node(source).value, sum(p[2] for p in parts)
    flow.nodes += [Node(i, label, v, kind, column + 1) for i, label, v, kind in parts]
    left = have
    missing = need - have if need - have > small else 0.0
    if missing:
        at = flow.nodes.index(flow.node(source)) + 1  # drawn right below it
        flow.nodes.insert(at, Node(gap[0], gap[1], missing, "extra", column))
    for i, _, v, _ in parts:
        own = min(v, left)
        left -= own
        if own > need * 1e-9:
            flow.links.append((source, i, own))
        if missing and v - own > need * 1e-9:
            flow.links.append((gap[0], i, v - own))


def money_flow(y: Year, financial: bool = False) -> Flow | None:
    """Where the year's sales went, or None without sales or profit.

    A profitable company goes step by step: sales, after cost of delivery, operating profit, profit,
    and what became of that. One that made a loss, or whose accounts have no such steps (a bank),
    goes from sales to all its costs at once."""
    if not y.sales or y.sales <= 0 or y.profit is None:
        return None
    flow = Flow([Node("sales", "Income" if financial else "Sales", y.sales, "money", 0)])
    selling, research, tax = max(y.selling or 0, 0), max(y.research or 0, 0), y.tax or 0.0
    others = max(-(y.minority or 0.0), 0.0) if y.profit > 0 else 0.0  # their share of a loss stays in the rest
    steps = y.cost is not None and y.operating is not None and y.operating > 0 and y.profit > 0
    after = y.sales - y.cost if steps else 0.0
    if steps and after > 0:
        _split(flow, "sales", 0, [("after", "After delivery", after, "money"), ("cost", "Cost of delivery", y.cost, "cost")],
               ("", ""))
        rest = after - selling - research - y.operating  # below 0: other operating income
        _split(flow, "after", 1, [("operating", "Operating profit", y.operating, "money"),
                                  ("selling", "Selling and administration", selling, "cost"),
                                  ("research", "Research", research, "cost"), ("other", "Other costs", rest, "cost")],
               ("income", "Other income"))
        rest = y.operating - y.profit - max(tax, 0) - others
        _split(flow, "operating", 2, [("profit", "Profit", y.profit, "money"), ("tax", "Tax", tax, "cost"),
                                      ("others", "Other owners' share", others, "cost"),
                                      ("interest", "Interest and other", rest, "cost")],
               ("financial", "Tax refund and other income" if tax < 0 else "Other income"))
        column = 3
    else:
        cost = max(y.cost or 0, 0)
        rest = y.sales - y.profit - cost - selling - research - max(tax, 0) - others
        _split(flow, "sales", 0, [("profit", "Profit", y.profit, "money"), ("cost", "Cost of delivery", cost, "cost"),
                                  ("selling", "Selling and administration" if cost else "Administration", selling, "cost"),
                                  ("research", "Research", research, "cost"), ("other", "Other costs", rest, "cost"),
                                  ("tax", "Tax", tax, "cost"), ("others", "Other owners' share", others, "cost")],
               ("loss", "Loss") if y.profit < 0 else ("income", "Other income"))
        column = 1
    if y.profit > 0 and (y.dividends is not None or y.buybacks is not None):
        paid, back = max(y.dividends or 0, 0), max(y.buybacks or 0, 0)
        _split(flow, "profit", column, [("dividends", "Dividends", paid, "paid"), ("buybacks", "Own shares bought back", back, "paid"),
                                        ("kept", "Kept in the company", y.profit - paid - back, "money")],
               ("reserves", "From reserves"))
    return flow


def fund_flow(c: Company) -> Flow | None:
    """What a fund holds: its stocks, bonds and cash, then the stocks' sectors and the bonds' ratings.
    The values are shares of the fund."""
    classes = {k: v for k, v in c.classes.items() if v >= 0.0005}
    if not classes and c.sectors:
        classes = {"stockPosition": 1.0}
    if not classes:
        return None
    flow = Flow([Node("fund", "The fund", sum(classes.values()), "money", 0)])
    _split(flow, "fund", 0, [(k, CLASSES.get(k, "Other"), v, "paid" if k == "bondPosition" else
                              "cost" if k in ("cashPosition", "otherPosition") else "money")
                             for k, v in sorted(classes.items(), key=lambda kv: -kv[1])], ("", ""))
    for source, parts, names, kind in (("stockPosition", c.sectors, SECTORS, "money"), ("bondPosition", c.ratings, RATINGS, "paid")):
        known = {k: v for k, v in parts.items() if v > 0 and k in names}
        if source not in classes or not known:
            continue
        have, whole = classes[source], max(sum(known.values()), 1.0)
        rows = [(k, names[k], v / whole * have, kind) for k, v in sorted(known.items(), key=lambda kv: -kv[1])]
        shown = [r for r in rows if r[2] >= 0.02]
        rest = have - sum(r[2] for r in shown)
        if rest > SLIVER:
            shown.append((source + "-rest", "Others", rest, "cost"))
        _split(flow, source, 1, shown, ("", ""))
    return flow


def coin_flow(c: Company) -> Flow | None:
    """How many coins there are, against how many there can ever be."""
    made, out, most = (c.num(k) or 0.0 for k in ("totalSupply", "circulatingSupply", "maxSupply"))
    made = max(made, out)
    if not made or not out:
        return None
    whole = max(most, made)
    flow = Flow([Node("all", "Most there can be" if most else "Coins made so far", whole, "money", 0)])
    if most and whole - made > whole * SLIVER:
        _split(flow, "all", 0, [("made", "Made so far", made, "money"), ("future", "Still to come", whole - made, "cost")], ("", ""))
        source, column = "made", 1
    else:
        source, column = "all", 0
    _split(flow, source, column, [("out", "In circulation", out, "paid"),
                                  *([("held", "Held back", made - out, "cost")] if made - out > made * SLIVER else [])], ("", ""))
    return flow


def flow_of(c: Company, year: Year | None = None) -> Flow | None:
    if c.kind == "fund":
        return fund_flow(c)
    if c.kind == "coin":
        return coin_flow(c)
    return money_flow(year, c.financial) if year else None


# -- the questions -------------------------------------------------------------------------------


@dataclass
class Chart:
    """``bars`` (values with their labels, the last one stands out), ``pair`` (bars to compare,
    lying), ``line`` (a price; its first and last day in ``labels``) or ``targets`` (the price so far
    in ``values``, then low, mean and high in ``ends``)."""

    kind: str
    values: list[float]
    labels: list[str]
    texts: list[str] = field(default_factory=list)
    ends: list[float] = field(default_factory=list)


@dataclass
class Question:
    id: str
    question: str
    answer: str
    text: str
    chart: Chart | None = None
    details: list[tuple[str, str]] = field(default_factory=list)
    trend: int = 0  #: 1 or -1: the answer is a rise or a fall


def price_earnings(c: Company) -> list[tuple[str, float]]:
    """The price/earnings ratio at the end of each profitable business year, for accounts in the
    price's currency only: Yahoo has no past exchange rates."""
    unit, factor = split_subunit(c.currency)
    if unit != c.books:
        return []
    out = []
    for y in c.years:
        price = next((p for d, p in reversed(c.prices) if d <= y.end and (y.end - d).days <= 10), None)
        if price and y.profit and y.profit > 0 and y.shares:
            out.append((y.label, price * factor * y.shares / y.profit))
    return out


def growth(c: Company) -> tuple[float, str] | None:
    """The average change of sales a year, and since when."""
    known = [y for y in c.years if y.sales and y.sales > 0]
    if len(known) < 2:
        return None
    span = known[-1].end.year - known[0].end.year
    return ((known[-1].sales / known[0].sales) ** (1 / span) - 1, known[0].label) if span else None


def _details(*rows: tuple[str, str | None]) -> list[tuple[str, str]]:
    return [(a, b) for a, b in rows if b is not None]


def _of(v: float | None, f: Callable[[float], str]) -> str | None:
    return None if v is None else f(v)


def _pct(v: float, digits: int = 0) -> str:
    return f"{v * 100:.{digits}f}%"


def _unknown(i: str, question: str, what: str, c: Company | None = None) -> Question:
    return Question(i, question, "Not known", f"The source has no {what} for this {c.kind if c else 'company'}.")


def _expensive(c: Company) -> Question:
    q = "Is it expensive?"
    pe, ahead, ps = c.num("trailingPE"), c.num("forwardPE"), c.num("priceToSalesTrailing12Months")
    details = _details(("Price / earnings", _of(pe, "{:.1f}".format)), ("Price / expected earnings", _of(ahead, "{:.1f}".format)),
                       ("Price / sales", _of(ps, "{:.1f}".format)), ("Price / book value", _of(c.num("priceToBook"), "{:.1f}".format)),
                       ("Company value / EBITDA", _of(c.num("enterpriseToEbitda"), "{:.1f}".format)))
    if pe and pe > 0:
        past = price_earnings(c)
        rows = [*past, ("today", pe)]
        text = "That is what the price buys at today's profit."
        if ahead and ahead > 0:
            text += f" On next year's expected profit it is {ahead:.0f}."
        chart = Chart("bars", [v for _, v in rows], [n for n, _ in rows], [f"{v:.0f}" for _, v in rows]) if past else None
        return Question("expensive", q, f"{pe:.0f} years of profit", text, chart, details)
    if c.years and c.years[-1].profit is not None and c.years[-1].profit <= 0 and ps:
        return Question("expensive", q, "No profit to measure by",
                        f"It makes a loss, so the price can only be set against sales: it is {ps:.1f} times those of a year.",
                        None, details)
    return _unknown("expensive", q, "price/earnings ratio")


def _growing(c: Company) -> Question:
    q, g, latest = "Is it growing?", growth(c), c.num("revenueGrowth")
    details = _details(("Sales, latest quarter against a year ago", _of(latest, lambda v: f"{v * 100:+.0f}%")),
                       ("Profit, latest quarter against a year ago", _of(c.num("earningsGrowth"), lambda v: f"{v * 100:+.0f}%")))
    for r in [r for r in c.quarters if r.expected is not None and r.reported is not None][:4]:
        details.append((f"Profit per share reported {r.day:%d %b %Y}", f"{r.reported:.2f}, expected {r.expected:.2f}"))
    if g is None:
        return _unknown("growing", q, "sales of past years")
    rate, since = g
    known = [y for y in c.years if y.sales]
    flat = abs(rate) < 0.005
    text = f"Average change of {'income' if c.financial else 'sales'} since {since}."
    if latest is not None:
        word = "grew" if latest >= 0 else "shrank"
        text += f" The latest quarter {word} {abs(latest) * 100:.0f}% on a year earlier."
    chart = Chart("bars", [y.sales for y in known], [y.label for y in known], [big(y.sales, c.books) for y in known])
    return Question("growing", q, "Hardly at all" if flat else f"{abs(rate) * 100:.0f}% a year", text, chart, details,
                    0 if flat else 1 if rate > 0 else -1)


def _earning(c: Company) -> Question:
    q = "Does it earn well?"
    known = [y for y in c.years if y.sales and y.sales > 0 and y.profit is not None]
    if not known:
        return _unknown("earning", q, "accounts")
    last, s = known[-1], sign(c.books)
    margins = [y.profit / y.sales for y in known]

    def left(v: float) -> str:
        return f"{s}{v * 100:.0f}" if s else f"{v * 100:.0f} {c.books}"

    details = _details(("Gross margin", _of(c.num("grossMargins") or None, _pct)), ("Operating margin", _of(c.num("operatingMargins") or None, _pct)),
                       ("Profit margin, last four quarters", _of(c.num("profitMargins") or None, _pct)),
                       ("Return on equity", _of(c.num("returnOnEquity"), _pct)),
                       ("Free cash flow", _of(c.num("freeCashflow"), lambda v: big(v, c.books))))
    chart = Chart("bars", margins, [y.label for y in known], [_pct(m) for m in margins])
    if last.profit <= 0:
        return Question("earning", q, "It makes a loss", f"In {last.label} it lost {big(-last.profit, c.books)} on sales of {big(last.sales, c.books)}.",
                        chart, details)
    text = f"What was left of its income as profit in {last.label}" if c.financial else f"What was left of sales as profit in {last.label}"
    if len(known) > 1:
        before = margins[-2]
        text += f", after {left(before)} in {known[-2].label}" if before > 0 else f", after a loss in {known[-2].label}"
    return Question("earning", q, f"{left(margins[-1])} of every {s + '100' if s else '100 ' + c.books}", text + ".", chart, details)


def _debt(c: Company) -> Question:
    q, cash, debt, free = "Could debt become a problem?", c.num("totalCash"), c.num("totalDebt"), c.num("freeCashflow")
    if c.financial:
        return Question("debt", q, "Not comparable", "Banks and insurers work with borrowed money, so cash against debt says little about them.")
    if cash is None or debt is None:
        return _unknown("debt", q, "cash and debt")
    chart = Chart("pair", [cash, debt], ["Cash", "Debt"], [big(cash, c.books), big(debt, c.books)])
    details = _details(("Cash", big(cash, c.books)), ("Debt", big(debt, c.books)), ("Debt less cash", big(debt - cash, c.books)),
                       ("Free cash flow", _of(free, lambda v: big(v, c.books))))
    text = f"{big(cash, c.books)} in cash against {big(debt, c.books)} of debt."
    if cash >= debt:
        burning = free is not None and free < 0
        if burning:
            text += f" But it spends more than it takes in: {big(-free, c.books)} in the last four quarters."
        return Question("debt", q, "More cash than debt", text, chart, details)
    if free is not None and free > 0:
        years = (debt - cash) / free
        answer = "Repaid within a year" if years < 1 else f"{years:.0f} year{'' if round(years) == 1 else 's'} to repay"
        return Question("debt", q, answer, f"{text} That is how long it would take with all the money it has left over each year.",
                        chart, details)
    return Question("debt", q, "More debt than cash", text + (" It has no money left over to repay it from." if free is not None else ""), chart, details)


def _paying(c: Company, today: date) -> Question:
    q, rate, price, payout = "What does it pay you?", c.num("dividendRate"), c.num("regularMarketPrice"), c.num("payoutRatio")
    factor = split_subunit(c.currency)[1]
    per_year: dict[int, float] = {}
    for d, v in c.dividends:
        per_year[d.year] = per_year.get(d.year, 0.0) + v
    # the first year of the history may be cut off, and this one isn't over
    whole = [(str(y), v) for y, v in sorted(per_year.items()) if y < today.year][-4:]
    if not rate:
        if per_year.get(today.year) or per_year.get(today.year - 1):
            last = c.dividends[-1]
            return Question("paying", q, f"{per_share(last[1], c.currency)} a share last time", f"Paid on {last[0]:%d %b %Y}. What comes next isn't known.")
        return Question("paying", q, "Nothing at present", "It pays no dividend.")
    ahead = rate / factor  # Yahoo gives the yearly rate in pounds where the price is in pence (#418)
    text = "Expected over the next year"
    if price:
        text += f", a yield of {_pct(ahead / price, 1)}"
    text += "."
    if payout and payout > 0:
        text += f" It pays out {_pct(payout)} of its profit."
    rows = [*whole, ("expected", ahead)]
    chart = Chart("bars", [v for _, v in rows], [n for n, _ in rows], [per_share(v, c.currency) for _, v in rows]) if whole else None
    details = _details(("Yield", _pct(ahead / price, 2) if price else None), ("Share of profit paid out", _of(payout, _pct)))
    details += [(f"Last payments, {d:%d %b %Y}", per_share(v, c.currency)) for d, v in c.dividends[-4:][::-1]]
    return Question("paying", q, f"{per_share(ahead, c.currency)} a share", text, chart, details)


def _analysts(c: Company) -> Question:
    q = "What do analysts expect?"
    low, mean, high, price = (c.num(k) for k in ("targetLowPrice", "targetMeanPrice", "targetHighPrice", "regularMarketPrice"))
    if not mean:
        return _unknown("analysts", q, "price targets")
    n = int(c.num("numberOfAnalystOpinions") or 0)
    digits = 2 if mean < 20 else 0
    count = f"{n} price target{'' if n == 1 else 's'}" if n else "Price targets"
    text = f"{count} for the next 12 months. Such targets are often wrong."
    ends = [low or mean, mean, high or mean]
    chart = Chart("targets", [p for _, p in c.prices[-520::5]], ["lowest", "average", "highest"],
                  [per_share(v, c.currency, digits) for v in ends], ends) if len(c.prices) > 1 else None
    details = _details(("Lowest target", _of(low, lambda v: per_share(v, c.currency))), ("Average target", per_share(mean, c.currency)),
                       ("Highest target", _of(high, lambda v: per_share(v, c.currency))),
                       ("Average against today's price", f"{(mean / price - 1) * 100:+.0f}%" if price else None))
    return Question("analysts", q, f"{per_share(mean, c.currency, digits)} on average", text, chart, details)


def yearly_changes(c: Company) -> list[tuple[str, float]]:
    """The change over each calendar year known from its start to its end, and over this one so far."""
    closes: dict[int, float] = {}
    for d, v in c.total:
        closes[d.year] = v
    return [(str(y), closes[y] / closes[y - 1] - 1) for y in sorted(closes) if closes.get(y - 1)]


def per_year(c: Company, years: int = 5) -> tuple[float, date] | None:
    """The average change a year over the last ``years`` (or as long as is known, a year at least)
    and since when."""
    if len(c.total) < 2:
        return None
    last, value = c.total[-1]
    start = next(((d, v) for d, v in c.total if (last - d).days <= years * 365.25), None)
    if not start or start[1] <= 0 or (last - start[0]).days < 360:
        return None
    return (value / start[1]) ** (365.25 / (last - start[0]).days) - 1, start[0]


def largest_fall(c: Company) -> tuple[float, date, date, date | None] | None:
    """The deepest fall from a high: how much, the day of the high, of the low, and the first day
    back at the high (None: not yet)."""
    best, high = None, None
    for d, v in c.total:
        if high is None or v >= high[1]:
            high = (d, v)
        elif best is None or v / high[1] - 1 < best[0]:
            best = (v / high[1] - 1, high[0], d, high[1])
    if best is None:
        return None
    fall, top, low, level = best
    return fall, top, low, next((d for d, v in c.total if d > low and v >= level), None)


def _done(c: Company) -> Question:
    q, avg, years = "How has it done?", per_year(c), yearly_changes(c)[-6:]
    if avg is None:
        return _unknown("done", q, "year of prices", c)
    rate, since = avg
    flat = abs(rate) < 0.005
    chart = Chart("bars", [v for _, v in years], [n for n, _ in years], [f"{v * 100:+.0f}%" for _, v in years]) if years else None
    paid = ", dividends included" if c.kind == "fund" else ""
    return Question("done", q, "Hardly moved" if flat else f"{abs(rate) * 100:.0f}% a year",
                    f"Average change a year since {since:%B %Y}{paid}. The past says little about the years to come.", chart,
                    [(n, f"{v * 100:+.1f}%") for n, v in reversed(years)], 0 if flat else 1 if rate > 0 else -1)


def _falling(c: Company) -> Question:
    q, fall = "How far can it fall?", largest_fall(c)
    if fall is None or len(c.total) < 250:
        return _unknown("falling", q, "year of prices", c)
    share, top, low, back = fall
    text = f"The largest fall since {c.total[0][0].year}, from {top:%B %Y} to {low:%B %Y}."
    text += f" It was back at the old high in {back:%B %Y}." if back else " It has not been back at the old high since."
    chart = Chart("line", [v for _, v in c.total[::5]], [f"{c.total[0][0]:%Y}", f"{c.total[-1][0]:%Y}"])
    high = max(v for _, v in c.prices)
    details = [("Highest close since " + str(c.prices[0][0].year), per_share(high, c.currency)),
               ("Now, against that", f"{(c.prices[-1][1] / high - 1) * 100:+.0f}%")]
    return Question("falling", q, f"By {abs(share) * 100:.0f}%", text, chart, details)


def _holding(c: Company) -> Question:
    q = "What is in it?"
    if not c.holdings:
        return _unknown("holding", q, "list of holdings", c)
    share, first = sum(w for _, _, w in c.holdings), c.holdings[:4]
    chart = Chart("pair", [w for _, _, w in first], [n for _, n, _ in first], [_pct(w, 1) for _, _, w in first])
    n = len(c.holdings)
    return Question("holding", q, f"{_pct(share)} in {'one holding' if n == 1 else f'the {n} largest'}",
                    "The source lists only a fund's largest holdings. The higher their share, the more hangs on a few names.",
                    chart, [(name, _pct(w, 1)) for _, name, w in c.holdings])


def _cost(c: Company) -> Question:
    q, fee = "What does it cost?", c.num("netExpenseRatio")
    if fee is None:
        return _unknown("cost", q, "yearly fee", c)
    unit = split_subunit(c.currency)[0]
    kept = 1 - (1 - fee / 100) ** 20
    return Question("cost", q, f"{per_share(fee * 10, unit)} a year", f"For every {per_share(1000, unit, 0)} in it ({fee:.2f}% a year), taken out of the fund's value bit by bit.",
                    None, [("Yearly fee", f"{fee:.2f}%"), ("Given up to it over 20 years", _pct(kept, 1))])


def _size(c: Company) -> Question:
    q, size = "How big is it?", c.num("totalAssets")
    family, category = str(c.info.get("fundFamily") or ""), str(c.info.get("category") or "")
    began = [v for v in (c.num("fundInceptionDate"), (c.num("firstTradeDateMilliseconds") or 0) / 1000) if v]
    since = datetime.fromtimestamp(min(began), timezone.utc).date() if began else None
    details = _details(("Run by", family or None), ("Kind", category or None), ("Traded since", f"{since:%d %b %Y}" if since else None))
    if not size:
        return Question("size", q, "Not known", "The source has no size for this fund.", None, details)
    # Yahoo doesn't say which currency the size of a fund listed outside the US is in
    text = "Money in the fund." if c.currency == "USD" else "Money in the fund, in a currency the source doesn't name."
    return Question("size", q, big(size, "USD" if c.currency == "USD" else ""),
                    f"{text} Small funds, below about 100 million, are closed more often.", None, details)


def _fund_paying(c: Company, today: date) -> Question:
    q, price = "What does it pay you?", c.num("regularMarketPrice")
    recent = [(d, v) for d, v in c.dividends if (today - d).days <= 365]
    if not c.prices:
        return _unknown("paying", q, "payments", c)
    if not recent:
        return Question("paying", q, "Nothing", "It paid nothing out in the last 12 months. Many funds keep their income and invest it again.")
    paid = sum(v for _, v in recent)
    per: dict[int, float] = {}
    for d, v in c.dividends:
        per[d.year] = per.get(d.year, 0.0) + v
    rows = [*((str(y), v) for y, v in sorted(per.items()) if y < today.year)][-4:] + [("last 12 m.", paid)]
    return Question("paying", q, f"{per_share(paid, c.currency)} a share",
                    "Paid in the last 12 months" + (f", a yield of {_pct(paid / price, 1)}." if price else "."),
                    Chart("bars", [v for _, v in rows], [n for n, _ in rows], [per_share(v, c.currency) for _, v in rows]),
                    [(f"Paid {d:%d %b %Y}", per_share(v, c.currency)) for d, v in c.dividends[-6:][::-1]])


def _coin_size(c: Company) -> Question:
    q, cap = "How big is it?", c.num("marketCap")
    if not cap:
        return _unknown("size", q, "market value", c)
    began = c.num("startDate")
    return Question("size", q, big(cap, c.currency), "All coins in circulation at today's price.", None,
                    _details(("Market value", big(cap, c.currency)),
                             ("Listed since", f"{datetime.fromtimestamp(began, timezone.utc):%B %Y}" if began else None),
                             ("Website", str(c.info.get("website") or "") or None)))


def _coin_supply(c: Company) -> Question:
    q = "Can more coins be made?"
    made, out, most = (c.num(k) or 0.0 for k in ("totalSupply", "circulatingSupply", "maxSupply"))
    made = max(made, out)
    if not made:
        return _unknown("supply", q, "number of coins", c)
    details = _details(("In circulation", count(out) if out else None), ("Made so far", count(made)), ("Most there can be", count(most) if most else None))
    if not most:
        return Question("supply", q, "No fixed limit", "The source names no highest number. New coins make each one a smaller part of the whole.", None, details)
    more = max(most / made - 1, 0)
    answer = "No, all are made" if more < 0.001 else f"At most {_pct(more, 0 if more >= 0.1 else 1)} more"
    return Question("supply", q, answer, "New coins make each one a smaller part of the whole.",
                    Chart("pair", [made, most], ["So far", "Limit"], [count(made), count(most)]), details)


def _coin_trade(c: Company) -> Question:
    q, volume, cap = "Is it easy to sell?", c.num("volume24Hr"), c.num("marketCap")
    if not volume:
        return _unknown("trade", q, "trading volume", c)
    text = "Traded in the last 24 hours on all exchanges"
    text += f", {_pct(volume / cap, 1)} of all coins in circulation." if cap else "."
    return Question("trade", q, f"{big(volume, c.currency)} a day", text + " The more is traded, the less a sale of yours moves the price.")


def _coin_paying(c: Company) -> Question:
    return Question("paying", "What does it pay you?", "Nothing by itself",
                    "A coin earns no profit, so there is no dividend, and no profit to measure its price by. Some coins can be lent or staked for a reward, at a risk.")


def questions(c: Company, today: date | None = None) -> list[Question]:
    today = today or date.today()
    if c.kind == "fund":
        return [_holding(c), _cost(c), _done(c), _falling(c), _fund_paying(c, today), _size(c)]
    if c.kind == "coin":
        return [_coin_size(c), _done(c), _falling(c), _coin_supply(c), _coin_trade(c), _coin_paying(c)]
    return [_expensive(c), _growing(c), _earning(c), _debt(c), _paying(c, today), _analysts(c)]


# -- loading -------------------------------------------------------------------------------------


def supported(symbol: str) -> bool:
    """A stock, a fund or a crypto pair, going by the symbol; not a ratio, an index, a future or a currency."""
    if "/" in symbol:
        return ":" not in symbol and is_crypto(symbol)
    return fundamentals.supported(symbol) and "=" not in symbol


def _coin_ticker(symbol: str, price: float | None):
    """Yahoo's ticker for a coin, checked against ``price`` from the exchanges, else its namesakes
    (``ARB11841-USD``); None when none fits."""
    import yfinance as yf

    from tradebot.data.providers import YFinanceProvider

    first = YFinanceProvider.map_symbol(symbol)
    base, _, quote = first.partition("-")

    def fits(t) -> bool:
        there = _num((t.info or {}).get("regularMarketPrice"))
        return bool(there) and (price is None or abs(there / price - 1) <= SAME_PRICE)

    t = yf.Ticker(first)
    if fits(t):
        return t
    if price is None:
        return None
    names = [str(q.get("symbol") or "") for q in yf.Search(f"{base}-{quote}", max_results=20).quotes]
    names += [str(q.get("symbol") or "") for q in yf.Search(base, max_results=20).quotes]
    for name in dict.fromkeys(names):
        if re.fullmatch(re.escape(base) + r"\d+-" + re.escape(quote), name) and fits(t := yf.Ticker(name)):
            return t
    return None


def fetch_raw(symbol: str, price: float | None = None) -> dict:
    """The company, fund or coin from Yahoo as plain JSON; raises when the first request fails.
    ``price``: a coin's from the exchanges. The seam tests replace."""
    import yfinance as yf

    t = _coin_ticker(symbol, price) if "/" in symbol else yf.Ticker(symbol)
    if t is None:
        return {}
    info = t.info or {}
    raw: dict = {"info": {k: info[k] for k in INFO if info.get(k) is not None}}
    kind = KINDS.get(str(info.get("quoteType") or "").upper(), "")

    def part(name: str, get: Callable[[], object]):
        try:
            raw[name] = get()
        except Exception as exc:  # the other parts are still useful
            log.debug("no %s for %s: %s", name, symbol, exc)

    def years():
        out: dict[str, dict[str, float]] = {}
        for frame in (t.income_stmt, t.cashflow, t.balance_sheet):
            for key, names in ACCOUNTS.items():
                row = next((n for n in names if n in frame.index), None)
                if row is None:
                    continue
                for day, v in frame.loc[row].items():
                    if (f := _num(v)) is not None:
                        out.setdefault(str(day)[:10], {}).setdefault(key, f)
        return out

    def quarters():
        frame = t.get_earnings_dates(limit=16)
        return [[str(day)[:10], _num(row.get("EPS Estimate")), _num(row.get("Reported EPS"))] for day, row in frame.iterrows()]

    def fund():
        f = t.funds_data
        top = f.top_holdings
        return {"classes": dict(f.asset_classes or {}), "sectors": dict(f.sector_weightings or {}),
                "ratings": dict(f.bond_ratings or {}),
                "holdings": [[str(i), str(row["Name"]), float(row["Holding Percent"])] for i, row in top.iterrows()]}

    def history():
        frame = t.history(period="6y", interval="1d", auto_adjust=False).dropna(subset=["Close"])
        paid = frame["Dividends"]
        raw["dividends"] = [[str(d)[:10], float(v)] for d, v in paid[paid > 0].items()]
        total = frame["Adj Close"] if "Adj Close" in frame else frame["Close"]
        return [[str(d)[:10], round(float(v), 8), round(float(a), 8)] for d, v, a in zip(frame.index, frame["Close"], total)]

    if kind == "company":
        part("years", years)
        part("quarters", quarters)
    if kind == "fund":
        part("fund", fund)
    if kind:
        part("prices", history)
    return raw


def parse(symbol: str, raw: dict, fetched: float = 0.0) -> Company:
    """:func:`fetch_raw`'s answer as a :class:`Company`; years without sales and profit are left out."""
    years, fund = [], raw.get("fund") or {}
    for end, row in sorted((raw.get("years") or {}).items()):
        figures = {k: _num(v) for k, v in row.items() if k in ACCOUNTS}
        for k in ("dividends", "buybacks"):  # money spent is negative there
            if figures.get(k) is not None:
                figures[k] = -figures[k] or 0.0
        y = Year(date.fromisoformat(end), **figures)
        if y.sales is None and y.cost is not None and y.gross is not None:
            y.sales = y.cost + y.gross
        if y.sales is not None or y.profit is not None:
            years.append(y)
    return Company(
        symbol, dict(raw.get("info") or {}), years,
        [(date.fromisoformat(d), float(p)) for d, p, _ in raw.get("prices") or []],
        [(date.fromisoformat(d), float(a)) for d, _, a in raw.get("prices") or []],
        [(date.fromisoformat(d), float(v)) for d, v in raw.get("dividends") or []],
        sorted((Quarter(date.fromisoformat(d), _num(e), _num(r)) for d, e, r in raw.get("quarters") or []),
               key=lambda q: q.day, reverse=True),
        [(str(i), short_name(str(n)), float(w)) for i, n, w in fund.get("holdings") or [] if w and w > 0],
        *({k: f for k, v in (fund.get(part) or {}).items() if (f := _num(v)) and f > 0} for part in ("classes", "sectors", "ratings")),
        fetched)


def _path(symbol: str):
    return os_cache_dir() / "company" / (re.sub(r"[^A-Za-z0-9._=-]", "_", symbol) + ".json")


def _read(symbol: str) -> Company | None:
    try:
        d = json.loads(_path(symbol).read_text(encoding="utf-8"))
        return parse(symbol, d["raw"], float(d["fetched"])) if d.get("version") == CACHE_VERSION else None
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return None


def load(symbol: str, fetch: Callable[..., dict] | None = None, refresh: bool = False,
         max_age: float = CACHE_SECONDS, price_of: Callable[[str], float | None] | None = None) -> Company:
    """The company behind ``symbol``: from the cache while fresh, else fetched. Never raises: ``error``
    says why there is nothing, or, on an older cached one, why it could not be renewed.
    ``price_of``: a coin's price on the exchanges, which tells it from its namesakes."""
    if not supported(symbol):
        return Company(symbol, error=NOT_HERE)
    cached = _read(symbol)
    if cached and not refresh and time.time() - cached.fetched < max_age:
        return cached
    try:
        if "/" in symbol:
            raw = (fetch or fetch_raw)(symbol, price_of(symbol) if price_of else None)
        else:
            raw = (fetch or fetch_raw)(symbol)
        now = time.time()
        company = parse(symbol, raw, now)
    except Exception as exc:
        log.warning("company %s unavailable: %s", symbol, exc)
        problem = str(exc) or type(exc).__name__
        if cached:
            cached.error = problem
            return cached
        return Company(symbol, error=problem)
    if not company.kind:
        what = f"Yahoo Finance has no {base_asset(symbol).upper()} at the price the exchanges give." if "/" in symbol else \
            NOT_HERE if company.info.get("quoteType") else "Yahoo Finance doesn't know this symbol."
        return cached or Company(symbol, error=what)
    if cached and any(getattr(cached, part) and not getattr(company, part) for part in ("years", "classes", "prices")):
        cached.error = "a part of the figures could not be loaded"  # it must not replace what was known
        return cached
    try:
        path = _path(symbol)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"version": CACHE_VERSION, "fetched": now, "raw": raw}), encoding="utf-8")
    except OSError as exc:
        log.debug("could not cache company %s: %s", symbol, exc)
    return company
