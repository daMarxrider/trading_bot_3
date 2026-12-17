# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Portfolio analytics (#169): value over time, time- and money-weighted return, benchmark, correlation, risk
shares and rebalancing. Pure functions on pandas data, no network.

The history is rebuilt from the journal's fills (:mod:`tradebot.journal`): the quantity held per symbol is the
running sum of signed fills, valued at each day's close. A buy is money paid into the portfolio, a sell money taken
out (fees count against you). The return measures are the usual two:

* **Time-weighted return (TWR)**: chains the daily returns after removing that day's cash flow, so it does not depend
  on when money went in. This is the figure to compare with a benchmark.
* **Money-weighted return (MWR)**: the annualised internal rate of return of the cash flows plus today's value; it
  rewards good timing of the deposits.
"""

from __future__ import annotations

import math

from datetime import datetime, timezone

import numpy as np
import pandas as pd


def _utc(ts) -> pd.Timestamp:
    t = pd.Timestamp(ts)
    return t.tz_localize("UTC") if t.tzinfo is None else t.tz_convert("UTC")


def _day(ts) -> pd.Timestamp:
    return _utc(ts).normalize()


def cash_flows(fills: list[dict], cash: list[dict] | None = None) -> pd.Series:
    """Money paid in (+) or taken out (-) per day.

    Without a ``cash`` ledger a buy is ``amount * price + fee`` paid in and a sell
    ``-(proceeds - fee)`` taken out. With one (:func:`tradebot.ledger.account_inputs`) only its
    ``external`` entries are flows, the deposits and withdrawals: money moving between cash and
    securities inside the account is not performance and not a flow."""
    rows: dict = {}
    if cash is not None:
        for c in cash:
            if c.get("external"):
                d = _day(c["time"])
                rows[d] = rows.get(d, 0.0) + float(c["amount"])
        return pd.Series(rows, dtype=float).sort_index()
    for f in fills:
        gross = float(f["amount"]) * float(f["price"])
        flow = gross + float(f["fee"]) if f["side"] == "buy" else -(gross - float(f["fee"]))
        d = _day(f["time"])
        rows[d] = rows.get(d, 0.0) + flow
    return pd.Series(rows, dtype=float).sort_index()


def quantities(fills: list[dict], index: pd.DatetimeIndex, moves: list[dict] | None = None
               ) -> pd.DataFrame:
    """Quantity held per symbol at the end of every day of ``index`` (UTC days): the signed fills
    plus ``moves`` (``time``, ``symbol``, signed ``amount``), the quantity changes with no cash,
    corporate actions and custody transfers."""
    steps: dict[str, dict] = {}
    for f in fills:
        d = _day(f["time"])
        m = steps.setdefault(f["symbol"], {})
        m[d] = m.get(d, 0.0) + (1 if f["side"] == "buy" else -1) * float(f["amount"])
    for mv in moves or []:
        d = _day(mv["time"])
        m = steps.setdefault(mv["symbol"], {})
        m[d] = m.get(d, 0.0) + float(mv["amount"])
    cols = {}
    for sym in sorted(steps):
        s = pd.Series(steps[sym], dtype=float).sort_index().cumsum()
        cols[sym] = s.reindex(s.index.union(index)).ffill().reindex(index).fillna(0.0)
    return pd.DataFrame(cols, index=index)


def _bar_day(ts) -> pd.Timestamp:
    """The calendar day of a daily bar. yfinance stamps a bar with its exchange's local midnight, which in
    UTC is the evening before for Europe and Asia (a Monday bar at 23:00 UTC on Sunday): the nearest UTC
    midnight is the bar's day, for every exchange from UTC-12 to UTC+12 (#309)."""
    return (_utc(ts) + pd.Timedelta(hours=12)).normalize()


def _daily(close: pd.Series) -> pd.Series:
    s = close.copy()
    s.index = pd.DatetimeIndex([_bar_day(t) for t in s.index])
    return s[~s.index.duplicated(keep="last")].sort_index()


#: a close older than this many days at the end of the history is flagged as stale (weekends
#: and holidays carry the last close without a flag)
STALE_DAYS = 5


def trade_prices(fills: list[dict]) -> dict[str, pd.Series]:
    """The last trade price per symbol and day."""
    rows: dict[str, dict] = {}
    for f in sorted(fills, key=lambda f: _utc(f["time"])):
        rows.setdefault(f["symbol"], {})[_day(f["time"])] = float(f["price"])
    return {s: pd.Series(r, dtype=float).sort_index() for s, r in rows.items()}


def price_series(close: pd.Series | None, trades: pd.Series | None, index: pd.DatetimeIndex
                 ) -> tuple[pd.Series, pd.Series] | None:
    """``(price, from_trade)`` per day of ``index``, or None without any price: the latest close on
    or before the day, or the last trade price when that is newer (or no close exists yet): a thin
    listing with a single close on the last day is worth its trade price before it, not nothing.
    ``from_trade`` marks the days valued at a trade price. Days before the first price take it."""
    parts = []
    if trades is not None and len(trades):
        parts.append(pd.DataFrame({"px": trades.astype(float), "rank": 0}))
    if close is not None and len(close):
        parts.append(pd.DataFrame({"px": _daily(close).astype(float), "rank": 1}))
    if not parts:
        return None
    df = pd.concat(parts).sort_values("rank", kind="stable").sort_index(kind="stable")
    df = df[~df.index.duplicated(keep="last")]  # a close beats a trade price of the same day
    full = df.reindex(df.index.union(index)).ffill().bfill().reindex(index)
    return full["px"], full["rank"] == 0


def cash_balance(cash: list[dict], index: pd.DatetimeIndex) -> pd.Series:
    """The cash account's balance at the end of every day of ``index``."""
    rows: dict = {}
    for c in cash:
        d = _day(c["time"])
        rows[d] = rows.get(d, 0.0) + float(c["amount"])
    s = pd.Series(rows, dtype=float).sort_index().cumsum()
    return s.reindex(s.index.union(index)).ffill().reindex(index).fillna(0.0)


def value_history(fills: list[dict], closes: dict[str, pd.Series], end=None,
                  moves: list[dict] | None = None, cash: list[dict] | None = None) -> pd.DataFrame:
    """Daily value per held symbol plus ``cash`` (when a cash ledger is given) and a ``total``
    column, from the first event to ``end`` (default: the last close or event).

    A symbol without a usable close on a day is valued at its last trade price (never dropped, never
    zero); a symbol without any price is 0 and named in ``attrs["unpriced"]``. ``attrs`` also lists
    ``trade_priced`` (valued at a trade price on the last day) and ``stale`` (held, its last close
    older than :data:`STALE_DAYS` days before the last day)."""
    moves = moves or []
    days = ([_day(f["time"]) for f in fills] + [_day(m["time"]) for m in moves]
            + [_day(c["time"]) for c in cash or []])
    if not days:
        return pd.DataFrame(columns=["total"], dtype=float)
    held = {f["symbol"] for f in fills} | {m["symbol"] for m in moves}
    start = min(days)
    lasts = [_daily(closes[s]).index[-1] for s in held if s in closes and len(closes[s])]
    stop = _day(end) if end is not None else max([*lasts, *days])
    index = pd.date_range(start, max(stop, start), freq="D", tz="UTC")
    qty = quantities(fills, index, moves)
    trades = trade_prices(fills)
    val, from_trade, unpriced = {}, {}, []
    for s in qty.columns:
        priced = price_series(closes.get(s), trades.get(s), index)
        if priced is None:
            unpriced.append(s)
            val[s] = qty[s] * 0.0
            continue
        val[s], from_trade[s] = qty[s] * priced[0], priced[1]
    frame = pd.DataFrame(val, index=index)
    if cash is not None:
        frame["cash"] = cash_balance(cash, index)
    frame["total"] = frame.sum(axis=1, skipna=True)
    last = index[-1]
    open_ = [s for s in qty.columns if qty[s].iloc[-1] > 1e-9]
    frame.attrs["unpriced"] = [s for s in unpriced if s in open_]
    frame.attrs["trade_priced"] = [s for s in open_ if s in from_trade and bool(from_trade[s].iloc[-1])]
    frame.attrs["stale"] = [s for s in open_ if s in closes and len(closes[s])
                            and (last - _daily(closes[s]).index[-1]).days > STALE_DAYS]
    return frame


def time_weighted_return(value: pd.Series, flows: pd.Series) -> pd.Series:
    """Cumulative TWR per day (0.10 = +10%). Day ``t`` returns ``(V_t - F_t) / V_{t-1} - 1`` with ``F_t`` the net
    money paid in that day, so deposits and withdrawals do not count as performance."""
    f = flows.reindex(value.index).fillna(0.0)
    prev = value.shift(1)
    r = ((value - f) / prev - 1).where(prev > 0, 0.0).fillna(0.0)
    return (1 + r).cumprod() - 1


def money_weighted_return(flows: pd.Series, end_value: float, end=None) -> tuple[float | None, float | None]:
    """``(total, annualised)`` money-weighted return: ``total`` is profit over money paid in, ``annualised`` the
    internal rate of return (None when there is no solution, e.g. no flows or under a day of history)."""
    if flows.empty:
        return None, None
    paid = float(flows[flows > 0].sum())
    total = (end_value + float(-flows[flows < 0].sum()) - paid) / paid if paid else None
    end_t = _day(end) if end is not None else max(flows.index[-1], _day(datetime.now(timezone.utc)))
    years = np.array([(end_t - t).days / 365.0 for t in flows.index])
    amounts = -flows.to_numpy(dtype=float)  # the investor's view: paying in is negative

    def npv(r: float) -> float:
        return float((amounts * (1 + r) ** years).sum() + end_value)

    lo, hi = -0.999, 100.0
    if years.max() <= 0 or npv(lo) * npv(hi) > 0:
        return total, None
    for _ in range(200):
        mid = (lo + hi) / 2
        if npv(lo) * npv(mid) <= 0:
            hi = mid
        else:
            lo = mid
    return total, (lo + hi) / 2


def benchmark_return(close: pd.Series, start, end=None) -> pd.Series:
    """Cumulative return of a benchmark's close from ``start`` (the portfolio's first day)."""
    c = _daily(close)
    s = c[c.index >= _day(start)]
    if s.empty:
        return pd.Series(dtype=float)
    prior = c[c.index <= _day(start)]
    base = prior.iloc[-1] if len(prior) else s.iloc[0]
    out = s / base - 1
    return out[out.index <= _day(end)] if end is not None else out


def shadow_benchmark(flows: pd.Series, close: pd.Series, index: pd.DatetimeIndex) -> pd.Series:
    """The same money in the benchmark (#276): every day's net flow buys (money in) or sells (money
    out) benchmark units at that day's close, valued daily over ``index``. A flow before the
    benchmark's first close uses that first close. Selling more than the shadow holds empties it:
    a negative holding of an index means nothing."""
    c = _daily(close)
    if c.empty or not len(index):
        return pd.Series(dtype=float)
    px = c.reindex(index.union(c.index)).ffill().bfill().reindex(index)
    f = (flows.groupby(level=0).sum().reindex(index).fillna(0.0) if len(flows)
         else pd.Series(0.0, index=index))
    units, out = 0.0, []
    for day in index:
        p = float(px[day])
        if f[day] and p > 0:
            units = max(0.0, units + float(f[day]) / p)
        out.append(units * p)
    return pd.Series(out, index=index, dtype=float)


def period_start(name: str, end) -> pd.Timestamp | None:
    """The first day of the period chip ``name`` (``1m``, ``3m``, ``ytd``, ``1y``; ``all``: None)
    ending on ``end``."""
    e = _day(end)
    starts = {"1m": e - pd.DateOffset(months=1), "3m": e - pd.DateOffset(months=3),
              "ytd": e.replace(month=1, day=1), "1y": e - pd.DateOffset(years=1)}
    if name not in starts and name != "all":
        raise ValueError(f"unknown period {name!r}: 1m, 3m, ytd, 1y or all")
    return starts.get(name)


def performance(fills: list[dict], closes: dict[str, pd.Series], benchmark: pd.Series | None = None,
                start=None, moves: list[dict] | None = None, cash: list[dict] | None = None) -> dict:
    """Everything the page and CLI show: ``value`` (frame), ``flows``, ``twr`` and ``bench``
    (cumulative series), ``shadow`` (the same money in the benchmark, #276), ``summary`` (dict:
    value, invested, profit, twr, mwr, mwr_annual, benchmark, excess, shadow, shadow_mwr,
    shadow_mwr_annual, ahead, ahead_pp, ``cash`` (the end balance, None without a cash ledger) and
    the symbols ``trade_priced`` (valued at their last trade price), ``stale`` and ``unpriced``).

    ``moves`` and ``cash`` come from an export (:func:`tradebot.ledger.account_inputs`, #309): the
    value is then securities plus cash and only the external deposits and withdrawals are flows.

    ``start`` (a period chip's first day) restarts everything there: the value on the day before is
    the first deposit, into the portfolio and into the shadow alike."""
    value = value_history(fills, closes, moves=moves, cash=cash)
    notes = {k: list(value.attrs.get(k, [])) for k in ("trade_priced", "stale", "unpriced")}
    empty = {"value": value, "flows": pd.Series(dtype=float), "twr": pd.Series(dtype=float),
             "bench": pd.Series(dtype=float), "shadow": pd.Series(dtype=float), "summary": {}}
    if value.empty:
        return empty
    flows = cash_flows(fills, cash)
    if start is not None and _day(start) > value.index[0]:
        first = _day(start)
        before = value["total"][value.index < first]
        value = value[value.index >= first]
        if value.empty:
            return empty
        flows = flows[flows.index >= first]
        opening = float(before.iloc[-1]) if len(before) else 0.0
        if opening:
            flows = pd.concat([pd.Series({value.index[0]: opening}), flows]).groupby(level=0).sum()
    twr = time_weighted_return(value["total"], flows)
    end_value = float(value["total"].iloc[-1])
    mwr, annual = money_weighted_return(flows, end_value, value.index[-1])
    has_bench = benchmark is not None and len(benchmark)
    bench = shadow = pd.Series(dtype=float)
    if has_bench:
        bench = benchmark_return(benchmark, value.index[0], value.index[-1])
        shadow = shadow_benchmark(flows, benchmark, value.index)
    b = float(bench.iloc[-1]) if len(bench) else None
    sv = float(shadow.iloc[-1]) if len(shadow) else None
    s_mwr, s_annual = (money_weighted_return(flows, sv, value.index[-1]) if sv is not None
                       else (None, None))
    if annual is not None and s_annual is not None:
        ahead_pp = annual - s_annual
    else:
        ahead_pp = mwr - s_mwr if mwr is not None and s_mwr is not None else None
    summary = {"value": end_value, "invested": float(flows.sum()), "profit": end_value - float(flows.sum()),
               "twr": float(twr.iloc[-1]), "mwr": mwr, "mwr_annual": annual, "benchmark": b,
               "excess": float(twr.iloc[-1]) - b if b is not None else None,
               "shadow": sv, "shadow_mwr": s_mwr, "shadow_mwr_annual": s_annual,
               "ahead": end_value - sv if sv is not None else None, "ahead_pp": ahead_pp,
               "cash": float(value["cash"].iloc[-1]) if "cash" in value else None, **notes}
    return {"value": value, "flows": flows, "twr": twr, "bench": bench, "shadow": shadow,
            "summary": summary}


def returns_frame(closes: dict[str, pd.Series]) -> pd.DataFrame:
    """Daily returns per symbol on the days all of them trade (crypto + stocks: the stock calendar)."""
    df = pd.DataFrame({s: _daily(c) for s, c in closes.items() if len(c)})
    return df.dropna().pct_change().dropna()


def correlation(closes: dict[str, pd.Series]) -> pd.DataFrame:
    """Correlation matrix of the daily returns."""
    return returns_frame(closes).corr()


def risk_contributions(closes: dict[str, pd.Series], weights: dict[str, float]) -> pd.DataFrame:
    """Per holding: ``weight``, annualised ``volatility`` and ``risk_share``, the part of the portfolio's variance
    it causes (``w_i * (Sigma w)_i / w'Sigma w``; the shares add up to 1). A high share next to a small weight
    marks a volatile or highly correlated holding."""
    rets = returns_frame({s: c for s, c in closes.items() if s in weights})
    names = list(rets.columns)
    w = np.array([weights[s] for s in names], dtype=float)
    w = w / w.sum() if w.sum() else w
    cov = rets.cov().to_numpy() * 252
    var = float(w @ cov @ w)
    share = (w * (cov @ w)) / var if var > 0 else np.full(len(names), np.nan)
    return pd.DataFrame({"weight": w, "volatility": np.sqrt(np.diag(cov)), "risk_share": share}, index=names)


def parse_targets(text: str) -> dict[str, float]:
    """``"AAPL=40, MSFT=60"`` (or ``AAPL:40``) -> weights that add up to 1 (any scale works)."""
    out: dict[str, float] = {}
    for part in text.replace(";", ",").split(","):
        if not part.strip():
            continue
        sym, sep, val = part.replace(":", "=").partition("=")
        sym = sym.strip()
        if not sep or not sym:
            raise ValueError(f"target {part.strip()!r}: expected SYMBOL=percent")
        if sym in out:
            raise ValueError(f"target {sym} is given twice")
        try:
            weight = float(val.strip().rstrip("%"))
        except ValueError:
            raise ValueError(f"target {part.strip()!r}: {val.strip()!r} is not a number") from None
        if not math.isfinite(weight):
            raise ValueError(f"target {part.strip()!r}: the weight must be a finite number")
        out[sym] = weight
    total = sum(out.values())
    if not out or total <= 0 or any(v < 0 for v in out.values()):
        raise ValueError("targets must be positive numbers")
    return {s: v / total for s, v in out.items()}


def rebalance(values: dict[str, float], prices: dict[str, float], targets: dict[str, float],
              tolerance: float = 0.0) -> pd.DataFrame:
    """What to buy or sell to reach the target weights, with the money kept constant (sells fund the buys).

    ``values`` is the current value per holding, ``prices`` the price per unit (needed for every target and
    holding), ``targets`` weights summing to 1; a holding without a target gets 0 and is sold. Drifts of at most
    ``tolerance`` (in weight) are left alone. Columns: weight, target, trade_value (+ buy / - sell), quantity,
    action."""
    total = sum(values.values())
    t = {s: w / sum(targets.values()) for s, w in targets.items()}
    rows = []
    for sym in sorted(set(values) | set(t), key=lambda s: -values.get(s, 0.0)):
        cur, tgt = values.get(sym, 0.0), t.get(sym, 0.0)
        diff = tgt * total - cur
        px = prices.get(sym)
        skip = abs(diff / total) <= tolerance if total else True
        trade = 0.0 if skip else diff
        rows.append({"symbol": sym, "value": cur, "weight": cur / total if total else 0.0, "target": tgt,
                     "trade_value": trade, "quantity": trade / px if px else float("nan"),
                     "action": "hold" if trade == 0 else "buy" if trade > 0 else "sell"})
    return pd.DataFrame(rows)


def _in_base(rules, fills: list[dict], cash: list[dict] | None):
    """Fills and cash in the portfolio's currency (#347), as ``rules`` makes the closes."""
    return (fills, cash) if rules is None else (rules.fills(fills), rules.cash(cash))


def _in_base_close(rules, sym: str, close: pd.Series | None) -> pd.Series | None:
    """A plain close (the benchmark) in the portfolio's currency, by its quote currency only."""
    return close if rules is None else rules.plain(sym, close)


def _joined(*notes: dict[str, str]) -> dict[str, str]:
    """The notes per symbol of every dict in ``notes``, joined with "; "."""
    return {s: "; ".join(filter(None, (n.get(s) for n in notes))) for s in set().union(*notes)}


def analyse(get_close, summary, fills: list[dict], benchmark: str = "", targets: dict[str, float] | None = None,
            tolerance: float = 0.0, period: str = "all", moves: list[dict] | None = None,
            cash: list[dict] | None = None, rules=None) -> dict:
    """The whole report for the page and the CLI. ``get_close(symbol)`` gives a daily close series (it may raise,
    that symbol is then skipped), ``summary`` is a :class:`~tradebot.portfolio.PortfolioSummary`, ``fills`` the
    journal fills (``moves`` and ``cash``: an export's quantity moves and cash account, see
    :func:`tradebot.ledger.account_inputs`). ``rules`` (:class:`~tradebot.portfolio_prices.PriceRules`)
    converts quotes, fills and cash to the portfolio currency (#347) and optionally prices crypto
    ETPs by their coin. Keys: ``performance``,
    ``correlation``, ``risk``, ``rebalance`` (None when not computable), ``quality`` (per symbol, see
    :mod:`tradebot.portfolio_quality`) and ``price_notes`` (symbol -> how its price was made).
    Holdings are named as the journal does: stocks bare, crypto ``BTC/USDT``."""
    fills, cash = _in_base(rules, fills, cash)
    cache: dict[str, pd.Series | None] = {}

    def close(sym: str):
        if sym not in cache:
            try:
                cache[sym] = get_close(sym)
            except Exception:
                cache[sym] = None
        return cache[sym]

    def priced(sym: str):
        """The close of ``sym`` as a euro price (when ``rules`` say how), continuous with its fills."""
        if sym in done:
            return close(sym)
        done.add(sym)
        close(sym)
        if rules is not None:
            cache[sym] = rules.apply(sym, close(sym), close)
        if cache.get(sym) is not None and len(cache[sym]) and sym in by_sym:
            from tradebot.portfolio_prices import rebase_to_fills

            cache[sym], note = rebase_to_fills(cache[sym], by_sym[sym])
            if note:
                rebased[sym] = note
        return close(sym)

    done: set[str] = set()
    rebased: dict[str, str] = {}
    by_sym: dict[str, list[dict]] = {}
    for f in fills:
        by_sym.setdefault(f["symbol"], []).append(f)

    def sym_of(h) -> str:
        return f"{h.symbol}/USDT" if h.asset_class.value == "crypto" and "/" not in h.symbol else h.symbol

    out: dict = {"performance": None, "correlation": None, "risk": None, "rebalance": None,
                 "quality": []}
    syms = {f["symbol"] for f in fills} | {m["symbol"] for m in moves or []}
    closes = {s: c for s in syms if (c := priced(s)) is not None}
    bench = _in_base_close(rules, benchmark, close(benchmark)) if benchmark else None
    if fills or moves or cash:
        history = value_history(fills, closes, moves=moves, cash=cash)
        if len(history):
            out["performance"] = performance(fills, closes, bench, period_start(period, history.index[-1]),
                                             moves, cash)
            from tradebot.portfolio_quality import check_prices

            out["quality"] = check_prices(fills, closes, history.index[-1],
                                          base=getattr(rules, "base", "EUR"))
    # how prices were made, and how a holding was valued (e.g. a gettex trade, #382)
    out["price_notes"] = _joined(dict(rules.notes) if rules else {}, rebased,
                                 getattr(summary, "price_notes", {}))
    held = {sym_of(h): h for h in summary.holdings if h.value > 0 and h.symbol not in {"USD", "USDT", "USDC"}}
    hc = {s: c for s in held if (c := close(s)) is not None}
    if len(hc) >= 2:
        out["correlation"] = correlation(hc)
        total = sum(held[s].value for s in hc)
        out["risk"] = risk_contributions(hc, {s: held[s].value / total for s in hc})
    if targets:
        values = {sym_of(h): h.value for h in summary.holdings}
        prices = {sym_of(h): h.price for h in summary.holdings}
        for s in targets:
            if s not in prices and (c := close(s)) is not None and len(c):
                prices[s] = float(c.iloc[-1])
        out["rebalance"] = rebalance(values, prices, targets, tolerance)
    return out
