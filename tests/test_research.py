# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The indicators and strategies from the research literature (RESEARCH.md)."""
import numpy as np
import pandas as pd
import pytest

from tradebot.algorithms.builtin import build_algorithm
from tradebot.algorithms.direction import directed
from tradebot.algorithms.research import DONCHIAN_LOOKBACKS, donchian_trend
from tradebot.core.series import OHLC
from tradebot.indicators import INDICATORS
from tradebot.indicators.research import _trend_tstat

from .conftest import make_ohlc

INDICATOR_NAMES = ("ibs", "trend_tstat", "ma_distance", "yang_zhang")
STRATEGY_NAMES = ("ibs_reversion", "donchian_ensemble", "timed_trend")


def frame(rows, freq="D"):
    index = pd.date_range("2024-01-01", periods=len(rows), freq=freq, tz="UTC")
    return pd.DataFrame(rows, columns=["open", "high", "low", "close"], index=index, dtype=float)


def with_ibs(*values):
    """Candles from 100 to 110 whose close sits at the given shares of the range."""
    return frame([(105, 110, 100, 100 + 10 * v) for v in values])


@pytest.mark.parametrize("name", INDICATOR_NAMES)
def test_indicator_values_do_not_change_when_candles_are_added(name):
    df = make_ohlc(600)
    indicator = INDICATORS.get(name)()
    pd.testing.assert_frame_equal(indicator(df).iloc[:450], indicator(df.iloc[:450]), check_freq=False, rtol=1e-9)
    assert indicator(df).iloc[-1].notna().all()


@pytest.mark.parametrize("name", STRATEGY_NAMES)
def test_strategy_positions_do_not_change_when_candles_are_added(name):
    df = make_ohlc(600)
    full = build_algorithm(name).run(df)
    np.testing.assert_allclose(full.iloc[:450], build_algorithm(name).run(df.iloc[:450]))
    assert full.nunique() > 1, "the strategy never traded, so this proves nothing"


def test_ibs_is_the_closes_place_in_the_range():
    out = INDICATORS.get("ibs")()(with_ibs(0.0, 0.1, 0.5, 1.0))
    np.testing.assert_allclose(out["ibs_value"], [0.0, 0.1, 0.5, 1.0])
    assert out["ibs_weak"].tolist() == [1, 1, 0, 0] and out["ibs_strong"].tolist() == [0, 0, 0, 1]


def test_ibs_of_a_candle_without_a_range_is_undefined():
    out = INDICATORS.get("ibs")()(frame([(100, 100, 100, 100)]))
    assert out.isna().all(axis=None)


def test_ibs_reversion_buys_weak_and_sells_strong_closes():
    pos = build_algorithm("ibs_reversion").run(with_ibs(0.5, 0.1, 0.5, 0.9, 0.5))
    assert pos.tolist() == [0, 1, 1, 0, 0]


def test_trend_tstat_matches_a_direct_newey_west_regression():
    n = 60
    df = make_ohlc(200)
    y = np.log(df["close"].to_numpy()[-n:])
    x = np.column_stack([np.ones(n), np.arange(n)])
    inv = np.linalg.inv(x.T @ x)
    coef = inv @ x.T @ y
    resid = y - x @ coef
    lags = int(4 * (n / 100) ** (2 / 9))
    weight = np.clip(1 - np.abs(np.subtract.outer(np.arange(n), np.arange(n))) / (lags + 1), 0, None)
    cov = inv @ x.T @ (np.outer(resid, resid) * weight) @ x @ inv
    out = INDICATORS.get("trend_tstat")(period=n)(df).iloc[-1]
    assert out["trend_tstat_tstat"] == pytest.approx(coef[1] / np.sqrt(cov[1, 1]), rel=1e-6)
    assert out["trend_tstat_r2"] == pytest.approx(1 - resid.var() / y.var(), rel=1e-6)


def test_trend_tstat_does_not_depend_on_the_chunk_size():
    y = np.log(make_ohlc(300)["close"].to_numpy())[None, :]
    for a, b in zip(_trend_tstat(y, 40), _trend_tstat(y, 40, chunk=7), strict=True):
        np.testing.assert_allclose(a, b)


def test_yang_zhang_matches_the_formula_in_pandas():
    df, n = make_ohlc(100), 21
    o, h, lo, c = (np.log(df[k]) for k in ("open", "high", "low", "close"))
    k = 0.34 / (1.34 + (n + 1) / (n - 1))
    rs = ((h - o) * (h - c) + (lo - o) * (lo - c)).clip(lower=0).rolling(n).mean()
    var = (o - c.shift()).rolling(n).var() + k * (c - o).rolling(n).var() + (1 - k) * rs
    np.testing.assert_allclose(INDICATORS.get("yang_zhang")(period=n)(df)["yang_zhang_value"], np.sqrt(var), rtol=1e-7)


def test_trend_tstat_of_a_straight_line_is_finite_and_clear():
    close = 100 * np.exp(-0.01 * np.arange(80))
    out = INDICATORS.get("trend_tstat")(period=50)(frame(np.column_stack([close] * 4))).iloc[-1]
    assert np.isfinite(out["trend_tstat_tstat"]) and out["trend_tstat_down"] == 1


def test_yang_zhang_recovers_the_volatility_the_candles_were_made_with():
    rng = np.random.default_rng(1)
    steps, days, sigma, gap = 400, 2000, 0.02, 0.01
    inside = np.cumsum(rng.normal(0, sigma / steps ** 0.5, (days, steps)), axis=1)
    overnight = rng.normal(0, gap, days)
    opens = np.cumsum(overnight + np.r_[0, inside[:-1, -1]])
    path = opens[:, None] + np.column_stack([np.zeros(days), inside])
    df = frame(np.exp(np.column_stack([opens, path.max(1), path.min(1), path[:, -1]])))
    value = INDICATORS.get("yang_zhang")(period=21)(df)["yang_zhang_value"].dropna()
    assert np.sqrt((value ** 2).mean()) == pytest.approx(np.hypot(sigma, gap), rel=0.05)


def donchian_by_hand(close, n, ratchet):
    """The rule candle by candle; ``ratchet``: with the paper's stop, which is never lowered."""
    pos, stop, out = 0, -np.inf, []
    for t in range(len(close)):
        window = close[max(0, t - n + 1):t + 1]
        middle = (window.max() + window.min()) / 2
        if len(window) < n:
            out.append(0)
            continue
        if pos and close[t] <= stop:
            pos = 0
        elif not pos and close[t] == window.max():
            pos, stop = 1, middle
        elif pos:
            stop = max(stop, middle) if ratchet else middle
        out.append(pos)
    return np.array(out)


@pytest.mark.parametrize("n", [5, 20, 90])
def test_donchian_trend_enters_at_the_high_and_leaves_at_the_previous_middle(n):
    close = make_ohlc(600)["close"].to_numpy()
    expected = donchian_by_hand(close, n, ratchet=False)
    assert 0 < expected.sum() < len(expected)
    np.testing.assert_array_equal(donchian_trend(close, n), expected)


def test_donchian_trend_is_all_but_the_papers_ratcheting_stop():
    different = [np.mean(donchian_trend(c, n) != donchian_by_hand(c, n, ratchet=True))
                 for c in (make_ohlc(600, seed=s)["close"].to_numpy() for s in range(5)) for n in (5, 20, 90)]
    assert np.mean(different) < 0.001


def test_donchian_trend_follows_a_middle_that_falls():
    # The middle is 95 at the last 90, then 93 once the 100 has left the window: the close at 94 stays in, where the
    # paper's stop at 95 would sell.
    close = np.array([50.0, 50, 50, 50, 100, 90, 90, 90, 90, 96, 94])
    assert donchian_trend(close, 5)[-1] == 1 and donchian_by_hand(close, 5, ratchet=True)[-1] == 0


@pytest.mark.parametrize("name", ["donchian_ensemble", "timed_trend"])
def test_the_ensembles_short_a_falling_market_as_they_buy_a_rising_one(name):
    df = make_ohlc(600)
    mirror = pd.DataFrame({"open": -df["open"], "high": -df["low"], "low": -df["high"], "close": -df["close"]}) + 1e4
    np.testing.assert_allclose(directed(build_algorithm(name), "short").run(df), -build_algorithm(name).run(mirror),
                               atol=1e-9)


def test_donchian_ensemble_is_the_average_of_its_models():
    df = make_ohlc(600)
    close = df["close"].to_numpy()
    expected = np.mean([donchian_trend(close, n) for n in DONCHIAN_LOOKBACKS], axis=0)
    np.testing.assert_allclose(build_algorithm("donchian_ensemble").run(df), expected)


def test_timed_trend_adds_on_weak_and_reduces_on_strong_closes():
    df = make_ohlc(600)
    ibs = INDICATORS.get("ibs")()(df)["ibs_value"]
    change = build_algorithm("timed_trend").run(df).diff()
    assert (change > 0).any() and (change < 0).any()
    assert (ibs[change > 0] < 0.5).all() and (ibs[change < 0] > 0.5).all()


@pytest.mark.parametrize("name", INDICATOR_NAMES)
def test_indicators_agree_on_torch(name):
    torch = pytest.importorskip("torch")
    cls, df = INDICATORS.get(name), make_ohlc(400)
    values = cls().values
    a = cls.compute(OHLC.from_frame(df), **values)
    b = cls.compute(OHLC.from_frame(df, device="cpu"), **values)
    for key in a:
        assert torch.is_tensor(b[key])
        np.testing.assert_allclose(a[key], b[key].numpy(), rtol=1e-7, atol=1e-9, equal_nan=True)


@pytest.mark.parametrize("name", STRATEGY_NAMES)
def test_strategies_agree_on_torch(name):
    pytest.importorskip("torch")
    algo, df = build_algorithm(name), make_ohlc(600)
    a = algo.signals(OHLC.from_frame(df), algo.values)
    np.testing.assert_allclose(a, algo.signals(OHLC.from_frame(df, device="cpu"), algo.values).numpy(), atol=1e-12)


def test_ibs_reversion_takes_a_population_of_parameters():
    df = make_ohlc(200)
    algo = build_algorithm("ibs_reversion")
    lower, upper = np.array([[0.1], [0.3]]), np.array([[0.9], [0.6]])
    batch = algo.signals(OHLC.from_frame(df), {"lower": lower, "upper": upper})
    for i in range(2):
        one = algo.with_params(lower=float(lower[i, 0]), upper=float(upper[i, 0])).run(df)
        np.testing.assert_array_equal(batch[i], one)
