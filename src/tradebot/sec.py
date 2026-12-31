# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A company's older business years from the US regulator (#445): Yahoo has the last four or five, the
SEC's company facts go back to about 2009, free and without a key.

The figures there carry the names each report gave them, and those change over the years and can mean
only a part (BlackRock's ``Revenues`` leave out a third of its sales). So nothing is taken on its name
alone: a name counts when its figures are Yahoo's in the years both have, and a name that ended before
those years when it agrees with one that counts (:func:`series_of`). That also shows whether it is the
right company, so one listed elsewhere can be looked for by its name (:func:`numbers`): SAP, ASML and
Toyota report to the SEC too.
"""

from __future__ import annotations

import calendar
import json
import logging
import re
import time
from datetime import date

from tradebot.config import os_cache_dir

log = logging.getLogger(__name__)

USER_AGENT = "tradebot (open-source trading app)"  # the SEC turns away clients that pose as a browser
TICKERS_URL = "https://www.sec.gov/files/company_tickers.json"
FACTS_URL = "https://data.sec.gov/api/xbrl/companyfacts/CIK{:010d}.json"
KEEP_SECONDS = 7 * 86400  #: the lists and the reports change a few times a year
MISSING_SECONDS = 86400  #: how long a company it doesn't have isn't asked for again
YEARS = 10  #: how far back from the newest year: older ones say little about the company of today
SAME = 0.02  #: two sources' figures of one year differ by less
RESTATED = 0.10  #: and one year as two names have it, after a change of the accounting rules
#: a year's figure (:data:`tradebot.company.ACCOUNTS`) -> the names it goes by, US rules first, then the international ones
NAMES = {
    "sales": ("RevenueFromContractWithCustomerExcludingAssessedTax", "Revenues", "RevenuesNetOfInterestExpense",
              "RevenueFromContractWithCustomerIncludingAssessedTax", "SalesRevenueNet", "SalesRevenueGoodsNet",
              "SalesRevenueServicesNet", "Revenue", "RevenueFromContractsWithCustomers", "RevenueFromSaleOfGoods"),
    "cost": ("CostOfRevenue", "CostOfGoodsAndServicesSold", "CostOfGoodsSold", "CostOfSales"),
    "gross": ("GrossProfit",),
    "research": ("ResearchAndDevelopmentExpense", "ResearchAndDevelopmentExpenseExcludingAcquiredInProcessCost"),
    "selling": ("SellingGeneralAndAdministrativeExpense",),
    "operating": ("OperatingIncomeLoss", "ProfitLossFromOperatingActivities"),
    "tax": ("IncomeTaxExpenseBenefit", "IncomeTaxExpenseContinuingOperations"),
    "minority": ("NetIncomeLossAttributableToNoncontrollingInterest", "ProfitLossAttributableToNoncontrollingInterests"),
    "profit": ("NetIncomeLoss", "ProfitLoss", "ProfitLossAttributableToOwnersOfParent"),
    "dividends": ("PaymentsOfDividends", "PaymentsOfDividendsCommonStock", "DividendsPaidClassifiedAsFinancingActivities"),
    "buybacks": ("PaymentsForRepurchaseOfCommonStock", "PaymentsToAcquireOrRedeemEntitysShares"),
    "shares": ("CommonStockSharesOutstanding", "WeightedAverageNumberOfDilutedSharesOutstanding", "AdjustedWeightedAverageShares"),
}
SPENT = {"minority", "dividends", "buybacks"}  #: positive there, negative at Yahoo
REPORTS = ("10-K", "20-F", "40-F")  #: a year's report, also as amended (``10-K/A``)
#: a company that got a new number when it was reorganised -> the numbers its older reports are under
EARLIER = {2012383: (1364742,), 1652044: (1288776,), 1744489: (1001039,), 1739940: (701221,), 1613103: (64670,),
           1730168: (1649338,), 1841666: (6769,), 1551182: (31277,)}
#: what a name can do without when two are compared
FORMS = {"inc", "incorporated", "corp", "corporation", "co", "company", "ltd", "limited", "plc", "ag", "se", "sa", "nv", "ab", "asa",
         "a", "s", "n", "v", "the", "holding", "holdings", "group", "adr", "de", "new", "and"}

Facts = dict[str, list[tuple[date, float, date]]]  #: a name's yearly figures: the year's end, the figure, when it was reported


def _get(url: str) -> dict:
    """The SEC's answer; {} for a company it doesn't have. The seam tests replace."""
    import requests

    r = requests.get(url, headers={"User-Agent": USER_AGENT}, timeout=30)
    if r.status_code == 404:
        return {}
    r.raise_for_status()
    return r.json()


def _kept(name: str, fetch, read=lambda d: d):
    """``fetch()``'s answer from the cache while it is fresh, or an older one when it fails."""
    path = os_cache_dir() / "sec" / f"{name}.json"
    known = None
    try:
        known = json.loads(path.read_text(encoding="utf-8"))
        if time.time() - path.stat().st_mtime < (KEEP_SECONDS if known else MISSING_SECONDS):
            return read(known)
    except (OSError, ValueError):
        pass
    try:
        got = fetch()
    except Exception:
        if known:
            return read(known)
        raise
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(got), encoding="utf-8")
        tmp.replace(path)
    except OSError as exc:
        log.debug("could not cache %s: %s", path, exc)
    return read(got)


def plain_name(name: str) -> str:
    """``Novo Nordisk A/S`` and ``NOVO NORDISK A S`` are the same company."""
    return " ".join(w for w in re.sub(r"[^a-z0-9]+", " ", name.lower().replace("'", "")).split() if w not in FORMS)


def numbers(symbol: str, name: str, tickers: list) -> list[int]:
    """The companies ``symbol`` can be at the SEC, the likeliest first: by its ticker, then by ``name`` for
    one listed elsewhere. ``tickers``: number, ticker and name of every company there."""
    plain = plain_name(name)
    same = [int(n) for n, _, title in tickers if plain and plain_name(title) == plain]
    listed = [int(n) for n, ticker, _ in tickers if ticker == symbol.partition(".")[0].upper()]
    # SAN.PA is Sanofi and SAN Santander: with an exchange's ending the name says more than the ticker
    return list(dict.fromkeys(same + listed if "." in symbol else listed + same))[:3]


def yearly(raw: dict, currency: str) -> Facts:
    """Every name's yearly figures in ``currency`` as last reported, from the SEC's company facts."""
    wanted = {n: key for key, names in NAMES.items() for n in names}
    out: Facts = {}
    for rules in ("us-gaap", "ifrs-full"):
        for name, fact in ((raw.get("facts") or {}).get(rules) or {}).items():
            if name not in wanted:
                continue
            latest: dict[date, tuple[float, date]] = {}
            for row in (fact.get("units") or {}).get("shares" if wanted[name] == "shares" else currency) or []:
                if not str(row.get("form", "")).startswith(REPORTS):
                    continue
                end, filed = date.fromisoformat(row["end"]), date.fromisoformat(row["filed"])
                if "start" in row and not 340 <= (end - date.fromisoformat(row["start"])).days <= 380:
                    continue  # a quarter, or several years added up
                if end not in latest or filed >= latest[end][1]:
                    latest[end] = (float(row["val"]), filed)
            if latest:
                out[name] = [(end, v, filed) for end, (v, filed) in sorted(latest.items())]
    return out


def month_end(day: date, month: int) -> date | None:
    """The end of ``month`` within ten days of ``day``: a business year of whole weeks ends around it,
    and Yahoo names the month's end. None when the year ended at another time."""
    for year in (day.year - 1, day.year, day.year + 1):
        end = date(year, month, calendar.monthrange(year, month)[1])
        if abs((end - day).days) <= 10:
            return end
    return None


def _close(a: float, b: float, by: float) -> bool:
    return abs(a - b) <= by * max(abs(a), abs(b))


def series_of(facts: list[dict[date, float]], known: dict[date, float]) -> dict[date, float]:
    """One figure over the years from the names it goes by (``facts``, the preferred one first). Those
    that have ``known``'s figures count, then those that agree with what counts already."""
    out: dict[date, float] = {}
    rest = []
    for fact in facts:
        shared = [end for end in known if end in fact]
        right = sum(_close(fact[end], known[end], SAME) for end in shared)
        wrong = len(shared) - right
        if right >= min(2, len(known)) and right and wrong <= (1 if right >= 3 else 0):
            out = {**fact, **out}
        elif not shared:
            rest.append(fact)
    for fact in rest:
        shared = [end for end in out if end in fact]
        if any(_close(fact[end], out[end], SAME) for end in shared) and all(_close(fact[end], out[end], RESTATED) for end in shared):
            out = {**fact, **out}
    return out


def older(years: dict[str, dict[str, float]], reports: list[Facts], splits: list[tuple[date, float]] = ()) -> dict[str, dict[str, float]]:
    """The business years before ``years`` (:func:`tradebot.company.fetch_raw`'s), in the same form, without
    a gap; {} when the reports aren't this company's. ``splits``: day and ratio, as the shares of an old
    report are counted as they were then."""
    ends = sorted(date.fromisoformat(end) for end, row in years.items() if row.get("sales") is not None)
    if not ends:
        return {}
    month, found = ends[-1].month, {}
    for key, names in NAMES.items():
        facts = []
        for report in reports:
            for name in names:
                fact = {}
                for end, value, filed in report.get(name, ()):
                    if key == "shares":
                        for day, ratio in splits:
                            value *= ratio if day > filed else 1.0
                    if at := month_end(end, month):
                        fact[at] = -value if key in SPENT and value else value
                if fact:
                    facts.append(fact)
        known = {date.fromisoformat(end): row[key] for end, row in years.items() if row.get(key) is not None}
        found[key] = series_of(facts, known)
    # the sales must be this company's, and so must the profit: two that are alike in one are not in both
    if not found["sales"] or not found["profit"]:
        return {}
    out: dict[str, dict[str, float]] = {}
    for back in range(1, YEARS + 1):
        year = ends[0].year - back
        end = date(year, month, calendar.monthrange(year, month)[1])
        if year < ends[-1].year - YEARS or end not in found["sales"]:
            break
        out[str(end)] = {key: series[end] for key, series in found.items() if end in series}
    return out


def fetch(symbol: str, name: str, currency: str, years: dict, splits: list[tuple[date, float]] = ()) -> dict[str, dict[str, float]]:
    """The business years before ``years``; {} for a company that doesn't report to the SEC. Raises when it can't be asked."""
    tickers = _kept("tickers", lambda: [[r["cik_str"], str(r["ticker"]), str(r["title"])] for r in _get(TICKERS_URL).values()])

    def report(number: int) -> Facts:
        def ask() -> dict:
            return {n: [[str(e), v, str(f)] for e, v, f in rows] for n, rows in yearly(_get(FACTS_URL.format(number)), currency).items()}

        return _kept(f"{number}-{currency}", ask, lambda d: {
            n: [(date.fromisoformat(e), float(v), date.fromisoformat(f)) for e, v, f in rows] for n, rows in d.items()})

    for number in numbers(symbol, name, tickers):
        if got := older(years, [report(n) for n in (number, *EARLIER.get(number, ()))], splits):
            return got
    return {}
