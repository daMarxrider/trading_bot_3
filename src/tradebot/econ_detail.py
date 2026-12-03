# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What a calendar event's detail shows (#266): what the release is, its actual value and the
surprise against the forecast, the last releases, and how a symbol moved after them. The Android
app's ``EconDetail.kt`` follows the same rules and texts (golden tests).

Actual values come from official, keyless sources: the US Bureau of Labor Statistics and
Eurostat. Both publish a series by month, so an actual is the series' figure for the month a
release reports, later revisions included. Other releases have none. Nothing here raises: a
source that is down leaves the actual unknown.
"""

from __future__ import annotations

import json
import logging
import re
import time
import urllib.request
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

import pandas as pd

from tradebot.config import os_cache_dir
from tradebot.economic import FOMC_2026, USER_AGENT, EconEvent, scheduled

log = logging.getLogger(__name__)

TOPICS = ("inflation", "rates", "jobs", "growth", "other")

BLS_URL = "https://api.bls.gov/publicAPI/v1/timeseries/data/"
EUROSTAT_URL = (
    "https://ec.europa.eu/eurostat/api/dissemination/statistics/1.0/data/prc_hicp_minr"
    "?geo=EA&unit=RCH_A&lastTimePeriod=36&coicop18="
)
TIMEOUT = 20.0
#: how long fetched series are used; a release of the last days that they lack is asked for again
#: sooner
SERIES_SECONDS = 6 * 3600.0
RETRY_SECONDS = 1800.0
FRESH_RELEASE = timedelta(days=3)

SOURCE_NAMES = {"bls": "US Bureau of Labor Statistics", "eurostat": "Eurostat"}


# -- what a release is -----------------------------------------------------------------------------
_MARKETS_US = (
    "Usually moves the dollar, US index futures, gold and large crypto pairs within minutes."
)
_MARKETS_EU = "Usually moves the euro, European index futures and bond yields."
_MARKETS = "Usually moves the currency it is about, and that country's indices and bond yields."

#: (title pattern, what it is); the first that matches
ABOUT = (
    (
        r"adp ",
        "A private payroll firm's estimate of the jobs US companies added last month, out "
        "before the "
        "official jobs report.",
    ),
    (
        r"non-?farm",
        "How many jobs US employers outside farming added or cut last month. A strong number "
        "points to "
        "a firm economy and makes rate cuts less likely.",
    ),
    (
        r"unemployment claims|jobless claims",
        "How many people filed for unemployment benefits for the first time "
        "last week. Rising claims point to a cooling job market.",
    ),
    (
        r"unemployment rate",
        "The share of people who want work and have none. A rise points to a weakening economy.",
    ),
    (
        r"average (hourly )?earnings",
        "How much pay per hour changed. Fast pay growth can keep inflation up.",
    ),
    (
        r"core pce|pce price",
        "The price index the US central bank targets. Core leaves out food and energy.",
    ),
    (
        r"core cpi",
        "How consumer prices changed without food and energy: the steadier measure of inflation.",
    ),
    (
        r"cpi|consumer price|inflation rate",
        "How consumer prices changed. Higher inflation than expected makes "
        "higher interest rates more likely.",
    ),
    (
        r"ppi|producer price",
        "How the prices producers charge changed, an early sign of consumer inflation.",
    ),
    (
        r"fomc|federal funds",
        "The US central bank's interest rate decision and what it says about the next ones.",
    ),
    (
        r"interest rate|rate decision|rate statement|monetary policy|refinancing|cash rate|"
        r"bank rate",
        "A central bank's decision on its interest rate and what it says about the next ones.",
    ),
    (r"gdp", "How much the economy grew or shrank: the broadest measure of activity."),
    (
        r"pmi",
        "A survey of purchasing managers. Above 50 means activity grew, below 50 that it shrank.",
    ),
    (r"retail sales", "How much shops sold: the pulse of consumer spending."),
)

_TOPIC = (
    (
        "rates",
        r"interest rate|rate decision|rate statement|monetary policy|fomc|federal funds|"
        r"refinancing|"
        r"cash rate|bank rate",
    ),
    ("inflation", r"cpi|consumer price|inflation|ppi|producer price|pce"),
    ("jobs", r"non-?farm|unemployment|employment|payroll|adp |earnings|claimant|jobless"),
    (
        "growth",
        r"gdp|pmi|retail sales|industrial production|manufacturing|durable goods|trade balance",
    ),
)


def topic(title: str) -> str:
    """The filter an event belongs to: one of :data:`TOPICS`."""
    t = title.lower()
    return next((name for name, pattern in _TOPIC if re.search(pattern, t)), "other")


def about(title: str, country: str) -> tuple[str, str]:
    """``(what it is, what it usually moves)``; the first is "" for a release without an
    explanation."""
    t = title.lower()
    what = next((text for pattern, text in ABOUT if re.search(pattern, t)), "")
    return what, _MARKETS_US if country == "USD" else _MARKETS_EU if country == "EUR" else _MARKETS


# -- actual values ---------------------------------------------------------------------------------
@dataclass(frozen=True)
class Series:
    source: str  #: "bls" or "eurostat"
    code: str
    #: "level" (the figure), "mom" / "yoy" (percent change of an index), "diff" (change, thousands)
    how: str

    @property
    def unit(self) -> str:
        return "K" if self.how == "diff" else "%"


_SERIES = {
    ("USD", "non-farm employment change"): Series("bls", "CES0000000001", "diff"),
    ("USD", "unemployment rate"): Series("bls", "LNS14000000", "level"),
    ("USD", "average hourly earnings m/m"): Series("bls", "CES0500000003", "mom"),
    ("USD", "cpi m/m"): Series("bls", "CUSR0000SA0", "mom"),
    ("USD", "core cpi m/m"): Series("bls", "CUSR0000SA0L1E", "mom"),
    ("USD", "cpi y/y"): Series("bls", "CUUR0000SA0", "yoy"),
    ("USD", "ppi m/m"): Series("bls", "WPSFD4", "mom"),
    ("USD", "core ppi m/m"): Series("bls", "WPSFD49104", "mom"),
    **{
        ("EUR", f"{pre}cpi{post} y/y"): Series("eurostat", code, "level")
        for pre, code in (
            ("", "TOTAL"),
            ("core ", "TOT_X_NRG_FOOD"),
            ("final ", "TOTAL"),
            ("final core ", "TOT_X_NRG_FOOD"),
        )
        for post in ("", " flash estimate")
    },
}

#: ``series code -> {"2026-10": value}``
Values = dict[str, dict[str, float]]


def series_for(event: EconEvent) -> Series | None:
    return _SERIES.get((event.country, event.title.strip().lower()))


def _shift(month: str, by: int) -> str:
    y, m = int(month[:4]), int(month[5:7]) - 1 + by
    return f"{y + m // 12:04d}-{m % 12 + 1:02d}"


def reference_month(event: EconEvent) -> str:
    """The month a release reports: the one before it; Eurostat's flash comes out at the end of
    its own month."""
    own = f"{event.time:%Y-%m}"
    return own if event.country == "EUR" and event.time.day >= 25 else _shift(own, -1)


def month_value(series: Series, values: Values, month: str) -> float | None:
    """The figure of ``month`` as the release states it, None when the source doesn't have it
    (yet)."""
    got = values.get(series.code, {})
    now = got.get(month)
    if now is None:
        return None
    if series.how == "level":
        return round(now, 1) + 0.0  # never "-0.0"
    before = got.get(_shift(month, -12 if series.how == "yoy" else -1))
    if not before:
        return None
    if series.how == "diff":
        return float(round(now - before)) + 0.0
    return round((now / before - 1) * 100, 1) + 0.0


def actual(event: EconEvent, values: Values, now: datetime) -> float | None:
    series = series_for(event)
    if series is None or event.time > now:
        return None
    return month_value(series, values, reference_month(event))


def text(value: float | None, unit: str) -> str:
    if value is None:
        return "—"
    return f"{value:.0f}K" if unit == "K" else f"{value:.1f}{unit}"


def parse_number(raw: str) -> tuple[float, str] | None:
    """The feed's ``"92K"``, ``"0.3%"``, ``"52.1"`` as ``(number, unit)``; None for anything
    else."""
    m = re.fullmatch(r"\s*(-?\d+(?:\.\d+)?)\s*([%KMBT]?)\s*", raw or "")
    return (float(m[1]), m[2]) if m else None


def surprise(value: float | None, forecast: str, unit: str) -> float | None:
    """``actual - forecast`` when both are in the same unit."""
    parsed = parse_number(forecast)
    if value is None or parsed is None or parsed[1] != unit:
        return None
    return round(value - parsed[0], 1)


def surprise_text(diff: float | None, unit: str) -> str:
    if diff is None:
        return "—"
    sign = "+" if diff > 0 else "\u2212" if diff < 0 else "±"
    return sign + text(abs(diff), unit)


# -- fetching the series ---------------------------------------------------------------------------
def parse_bls(payload: dict) -> Values:
    out: Values = {}
    for s in (payload.get("Results") or {}).get("series") or []:
        rows = {}
        for d in s.get("data") or []:
            period = str(d.get("period", ""))
            try:
                if re.fullmatch(r"M(0\d|1[0-2])", period):
                    rows[f"{d['year']}-{period[1:]}"] = float(d["value"])
            except (KeyError, ValueError):
                continue  # "-": not published
        if rows:
            out[s["seriesID"]] = rows
    return out


def parse_eurostat(payload: dict) -> dict[str, float]:
    index = (
        (((payload.get("dimension") or {}).get("time") or {}).get("category") or {}).get("index")
    ) or {}
    values = payload.get("value") or {}
    return {month: float(values[str(i)]) for month, i in index.items() if str(i) in values}


def _json(url: str, body: dict | None = None) -> dict:
    headers = {
        "User-Agent": USER_AGENT,
        "Accept": "application/json",
        "Content-Type": "application/json",
    }
    req = urllib.request.Request(
        url, headers=headers, data=json.dumps(body).encode() if body else None
    )
    with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8"))


def fetch_values(get: Callable[..., dict] = _json) -> Values:
    """Every series (one request to BLS, one per Eurostat series); a source that fails is left
    out."""
    out: Values = {}
    codes = sorted({s.code for s in _SERIES.values() if s.source == "bls"})
    try:
        out.update(parse_bls(get(BLS_URL, {"seriesid": codes})))
    except Exception as exc:  # offline or over the daily limit: no actuals from here
        log.info("BLS unavailable: %s", exc)
    for code in sorted({s.code for s in _SERIES.values() if s.source == "eurostat"}):
        try:
            if rows := parse_eurostat(get(EUROSTAT_URL + code)):
                out[code] = rows
        except Exception as exc:  # the other series still count
            log.info("Eurostat %s unavailable: %s", code, exc)
    return out


def _path():
    return os_cache_dir() / "econ_actuals.json"


def _overdue(values: Values, events: Iterable[EconEvent], now: datetime) -> bool:
    """A release of the last days whose month the kept series don't have."""
    return any(
        series_for(e) and now - FRESH_RELEASE <= e.time <= now and actual(e, values, now) is None
        for e in events
    )


def load_values(
    events: Iterable[EconEvent] = (),
    fetch: Callable[[], Values] | None = None,
    now: datetime | None = None,
) -> Values:
    """The series, from the cache file while fresh (blocking otherwise). ``events``: what is on
    screen."""
    now = now or datetime.now(UTC)
    try:
        kept = json.loads(_path().read_text(encoding="utf-8"))
        values, fetched = kept["values"], float(kept["fetched"])
    except (OSError, ValueError, KeyError, TypeError):
        values, fetched = {}, 0.0
    age = time.time() - fetched
    if age < RETRY_SECONDS or (age < SERIES_SECONDS and not _overdue(values, events, now)):
        return values
    values = {
        **values,
        **(fetch or fetch_values)(),
    }  # a source that failed keeps what it said before
    try:
        _path().parent.mkdir(parents=True, exist_ok=True)
        _path().write_text(json.dumps({"fetched": time.time(), "values": values}), encoding="utf-8")
    except OSError as exc:
        log.debug("could not cache the actual values: %s", exc)
    return values


# -- the last releases and the moves after them ----------------------------------------------------
@dataclass(frozen=True)
class Release:
    month: str  #: the month reported
    time: datetime | None  #: when it came out, None when no release time is known
    actual: str
    forecast: str
    diff: float | None  #: actual - forecast


def _same(a: EconEvent, b: EconEvent) -> bool:
    return a.country == b.country and a.title.strip().lower() == b.title.strip().lower()


def past_times(
    event: EconEvent, stored: Iterable[EconEvent], now: datetime, limit: int = 6
) -> list[datetime]:
    """When this release came out before, newest first: the weeks the app has seen, and for the
    US jobs report and
    rate decisions the published rule and dates."""
    times = {e.time for e in stored if _same(e, event) and e.time < now}
    title = event.title.lower()
    if (
        event.country == "USD"
        and (series := series_for(event))
        and series.code.startswith(("CES", "LNS"))
    ):
        kind = "jobs"
    else:
        kind = "rates" if event.country == "USD" and re.search(r"fomc|federal funds", title) else ""
    if kind:
        since = (now - timedelta(days=31 * limit)).date()
        if kind == "rates":
            since = max(since, FOMC_2026[0])
        for s in scheduled(since, now.date()):
            day = s.time.date()
            known = any(abs((t.date() - day).days) <= 7 for t in times)
            if s.kind == kind and s.time < now and not known:
                times.add(s.time)
    return sorted(times, reverse=True)[:limit]


def history(
    event: EconEvent, stored: list[EconEvent], values: Values, now: datetime, limit: int = 4
) -> list[Release]:
    """The releases before this one, newest first. With an official series every month has an
    actual; a release time
    and a forecast only where the app has seen that week (or a rule gives the time)."""
    series = series_for(event)
    seen = {
        reference_month(e): e
        for e in stored
        if _same(e, event) and e.time < now and e.time != event.time
    }
    if series is None:
        rows = sorted(seen.values(), key=lambda e: e.time, reverse=True)[:limit]
        return [Release(reference_month(e), e.time, "—", e.forecast or "—", None) for e in rows]
    ruled = {}
    for t in past_times(event, stored, now, limit + 2):
        ruled[reference_month(EconEvent(t, event.title, event.country))] = t
    current = reference_month(event)
    months = sorted(
        (
            m
            for m in values.get(series.code, {})
            if m < current and month_value(series, values, m) is not None
        ),
        reverse=True,
    )[:limit]
    out = []
    for month in months:
        e = seen.get(month)
        value = month_value(series, values, month)
        forecast = e.forecast if e else ""
        out.append(
            Release(
                month,
                e.time if e else ruled.get(month),
                text(value, series.unit),
                forecast or "—",
                surprise(value, forecast, series.unit),
            )
        )
    return out


@dataclass(frozen=True)
class Move:
    time: datetime
    hour: float | None  #: percent change one hour after the release
    day: float | None  #: and one day after


#: a market closed at the release is measured at its next candle, if that comes within this
CLOSED_FOR = pd.Timedelta(days=4)


def _change(window: pd.DataFrame, base: float, hours: int, last: pd.Timestamp) -> float | None:
    """Percent from ``base`` to the close ``hours`` after the window's first candle; None while that
    hasn't passed."""
    end = window.index[0] + pd.Timedelta(hours=hours - 1)
    if base <= 0 or last < end:
        return None
    return (float(window.loc[:end, "close"].iloc[-1]) / base - 1) * 100


def _after(t: datetime, candles: pd.DataFrame) -> Move | None:
    at = pd.Timestamp(t).floor("h")
    window = candles.loc[at : at + CLOSED_FOR]
    if window.empty:
        return None
    if window.index[0] - at < pd.Timedelta(hours=1):
        base = float(window["open"].iloc[0])
    else:  # closed then (a stock before the open): from the close before, so the gap counts
        before = candles.loc[at - CLOSED_FOR : at]
        if before.empty:
            return None
        base = float(before["close"].iloc[-1])
    last = candles.index[-1]
    return Move(t, _change(window, base, 1, last), _change(window, base, 24, last))


def moves(times: Iterable[datetime], candles: pd.DataFrame) -> list[Move]:
    """How the symbol of ``candles`` (hourly, UTC index, ``open`` and ``close``) moved after each
    release: from the open of the release's candle (the last close, when the market was closed) to
    the close one hour and 24 hours later. A release without candles around it is left out."""
    return [m for t in times if (m := _after(t, candles)) is not None]


def typical(rows: list[Move]) -> tuple[float | None, float | None]:
    """The mean size (either direction) of the moves after an hour and after a day."""

    def mean(values):
        known = [abs(v) for v in values if v is not None]
        return sum(known) / len(known) if known else None

    return mean(m.hour for m in rows), mean(m.day for m in rows)


# -- countdown -------------------------------------------------------------------------------------
def countdown(when: datetime, now: datetime) -> str:
    """``in 21 h 40 min``, ``in 6 days``, ``released``."""
    left = int((when - now).total_seconds() // 60)
    if left < 0:
        return "released"
    if left < 60:
        return f"in {left} min"
    if left < 48 * 60:
        return f"in {left // 60} h {left % 60:02d} min"
    return f"in {left // (24 * 60)} days"


def next_high(events: Iterable[EconEvent], now: datetime) -> EconEvent | None:
    return min(
        (e for e in events if e.impact == "high" and e.time >= now),
        default=None,
        key=lambda e: e.time,
    )
