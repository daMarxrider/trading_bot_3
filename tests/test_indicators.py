# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Indicator accuracy against straightforward pandas reference implementations."""

import numpy as np
import pandas as pd
import pytest

from tradebot.core import ops
from tradebot.core.series import OHLC
from tradebot.indicators import INDICATORS
from tradebot.indicators.builtin import (
    ATR,
    EMA,
    MACD,
    RSI,
    SMA,
    Bollinger,
    Donchian,
    Ichimoku,
    Stochastic,
    StochasticShortWaves,
)


def close_eq(a, b):
    np.testing.assert_allclose(np.asarray(a, float), np.asarray(b, float), rtol=1e-9, atol=1e-9, equal_nan=True)


def test_sma_ema(ohlc):
    c = ohlc["close"]
    close_eq(SMA(period=20)(ohlc)["sma_value"], c.rolling(20).mean())
    close_eq(EMA(period=20)(ohlc)["ema_value"], c.ewm(span=20, adjust=False).mean())


def test_rsi_matches_wilder(ohlc):
    c = ohlc["close"]
    d = c.diff()
    gain = d.clip(lower=0).ewm(alpha=1 / 14, adjust=False).mean()
    loss = (-d.clip(upper=0)).ewm(alpha=1 / 14, adjust=False).mean()
    ref = 100 - 100 / (1 + gain / loss)
    ref.iloc[:14] = np.nan
    close_eq(RSI(period=14)(ohlc)["rsi_value"], ref)


def test_rsi_bounds_and_all_gains():
    df = pd.DataFrame({k: np.arange(1.0, 51.0) for k in ("open", "high", "low", "close")})
    rsi = RSI(period=14)(df)["rsi_value"]
    assert rsi.iloc[:14].isna().all()
    assert (rsi.iloc[14:] == 100).all()


def test_macd(ohlc):
    c = ohlc["close"]
    macd = c.ewm(span=12, adjust=False).mean() - c.ewm(span=26, adjust=False).mean()
    sig = macd.ewm(span=9, adjust=False).mean()
    out = MACD()(ohlc)
    close_eq(out["macd_macd"], macd)
    close_eq(out["macd_signal"], sig)
    close_eq(out["macd_hist"], macd - sig)


def test_bollinger(ohlc):
    c = ohlc["close"]
    mid, sd = c.rolling(20).mean(), c.rolling(20).std(ddof=0)
    out = Bollinger(period=20, width=2)(ohlc)
    close_eq(out["bbands_upper"], mid + 2 * sd)
    close_eq(out["bbands_lower"], mid - 2 * sd)


def test_atr(ohlc):
    prev = ohlc["close"].shift()
    tr = pd.concat([ohlc.high - ohlc.low, (ohlc.high - prev).abs(), (ohlc.low - prev).abs()], axis=1).max(axis=1)
    close_eq(ATR(period=14)(ohlc)["atr_value"], tr.ewm(alpha=1 / 14, adjust=False).mean())


def test_stoch_donchian_ichimoku(ohlc):
    hh, ll = ohlc.high.rolling(14).max(), ohlc.low.rolling(14).min()
    k = 100 * (ohlc.close - ll) / (hh - ll)
    out = Stochastic()(ohlc)
    close_eq(out["stoch_k"], k)
    close_eq(out["stoch_d"], k.rolling(3).mean())
    close_eq(Donchian(period=20)(ohlc)["donchian_upper"], ohlc.high.rolling(20).max())
    ich = Ichimoku()(ohlc)
    conv = (ohlc.high.rolling(9).max() + ohlc.low.rolling(9).min()) / 2
    base = (ohlc.high.rolling(26).max() + ohlc.low.rolling(26).min()) / 2
    close_eq(ich["ichimoku_span_a"], (conv + base) / 2)


def test_registry_contains_builtins():
    for name in ("sma", "ema", "rsi", "macd", "bbands", "atr", "stoch", "donchian", "ichimoku"):
        assert name in INDICATORS


def test_unknown_param_rejected():
    with pytest.raises(ValueError):
        SMA(length=3)


@pytest.mark.skipif(ops.torch is None, reason="torch not installed")
def test_torch_backend_matches_numpy(ohlc):
    o_np, o_t = OHLC.from_frame(ohlc), OHLC.from_frame(ohlc, device="cpu")
    for cls in INDICATORS:
        p = {k: v.default for k, v in cls.params.items()}
        p = {k: int(v) if cls.params[k].integer else v for k, v in p.items()}
        a, b = cls.compute(o_np, **p), cls.compute(o_t, **p)
        for key in a:
            close_eq(b[key].numpy(), a[key])


def test_latch():
    enter = np.array([0, 1, 0, 0, 1, 0, 0], bool)
    exit_ = np.array([1, 0, 0, 1, 0, 0, 1], bool)
    np.testing.assert_array_equal(ops.latch(enter, exit_), [0, 1, 1, 0, 1, 1, 0])
    both = np.array([1, 1], bool)
    np.testing.assert_array_equal(ops.latch(both, both), [0, 0])


def test_batched_float_params_broadcast(ohlc):
    o = OHLC.from_frame(ohlc)
    rsi = RSI.compute(o, period=14)["value"]
    lowers = np.array([[20.0], [30.0], [40.0]])
    pos = ops.latch(rsi < lowers, rsi > 70)
    assert pos.shape == (3, len(ohlc))
    # lower entry threshold => never more time in the market than a higher one
    assert pos[0].sum() <= pos[2].sum()


def _wilder_rsi(c, n):
    d = c.diff()
    gain = d.clip(lower=0).ewm(alpha=1 / n, adjust=False).mean()
    loss = (-d.clip(upper=0)).ewm(alpha=1 / n, adjust=False).mean()
    ref = 100 - 100 / (1 + gain / loss)
    ref.iloc[:n] = np.nan
    return ref


@pytest.mark.parametrize("period", [22, 5])
def test_stochastic_short_waves_matches_the_pine_definition(ohlc, period):
    # Pine: sma(rsi(close,5),period), sma(rsi(close,14),period), and three constant levels
    c = ohlc["close"]
    out = StochasticShortWaves(period=period, first_drop=60, ath=90, lower=30)(ohlc)
    close_eq(out["ssw_fast"], _wilder_rsi(c, 5).rolling(period).mean())
    close_eq(out["ssw_slow"], _wilder_rsi(c, 14).rolling(period).mean())
    assert (out["ssw_lower"] == 30).all() and (out["ssw_first_drop"] == 60).all() and (out["ssw_ath"] == 90).all()


def test_stochastic_short_waves_defaults_and_drawing():
    ssw = StochasticShortWaves()
    assert ssw.values == {"period": 22, "first_drop": 66, "ath": 83, "lower": 35}  # Pine's inputs, same order
    assert list(ssw.params) == ["period", "first_drop", "ath", "lower"]
    assert not ssw.overlay and INDICATORS.get("ssw") is StochasticShortWaves
    colors = {k: s.color for k, s in ssw.styles.items()}
    assert colors == {"fast": "#ffeb3b", "slow": "#4caf50", "lower": "#4caf50", "first_drop": "#ff9800", "ath": "#ff5252"}


def test_ma_cross_alerts_fire_on_exactly_the_crossing_bar():
    from tradebot.indicators.builtin import MACross

    close = np.r_[np.full(10, 10.0), np.linspace(10, 4, 8), np.linspace(4, 14, 12)]
    df = pd.DataFrame({k: close for k in ("open", "high", "low", "close")})
    out = MACross(fast=2, slow=4)(df)
    fast, slow = out["ma_cross_fast"], out["ma_cross_slow"]
    up, down = out["ma_cross_cross_up"], out["ma_cross_cross_down"]
    ref_up = (fast > slow) & (fast.shift() <= slow.shift())
    ref_down = (fast < slow) & (fast.shift() >= slow.shift())
    valid = slow.shift().notna()
    assert up[valid].astype(bool).equals(ref_up[valid]) and down[valid].astype(bool).equals(ref_down[valid])
    assert up.sum() == 1 and down.sum() == 1 and up.idxmax() > down.idxmax()
    assert up.iloc[:4].isna().all()  # warm-up is NaN, not False


def test_alerts_are_hidden_zero_one_and_nan_in_warmup(ohlc):
    for cls in INDICATORS:
        for alert in cls.alerts:
            assert alert in cls.outputs and alert in cls.hidden and not cls().is_line(f"{cls.name}_{alert}")
            a = cls()(ohlc)[f"{cls.name}_{alert}"]
            assert set(a.dropna().unique()) <= {0.0, 1.0}
            assert np.isnan(a.iloc[0]) or cls.name == "ibs"  # one candle is all the IBS needs: no warm-up
    assert [c.name for c in INDICATORS if c.alerts] == [
        "adx", "avwap", "bbands", "candles", "cci", "chart_patterns", "donchian", "ema", "ibs", "ichimoku", "keltner", "ma_cross", "macd", "mfi",
        "momentum", "obv", "pivots", "psar", "regime", "roc", "rsi", "sma", "stoch", "supertrend", "support_resistance", "trend_tstat", "volume",
        "volume_levels", "volume_profile",
        "volume_ratio", "vwap", "williams_r"]


def test_screenable_rules():
    from tradebot.indicators.base import BaseIndicator, is_screenable

    assert is_screenable(INDICATORS.get("ma_cross"))[0]
    ok, why = is_screenable(INDICATORS.get("elliott"))
    assert not ok and why

    class OnlyHidden(BaseIndicator):
        name = "only_hidden_test"
        hidden = ("value",)

        @classmethod
        def compute(cls, o):
            return {"value": o.close}

    assert not is_screenable(OnlyHidden)[0]
    INDICATORS._items.pop("only_hidden_test")


def test_plugin_without_alerts_unchanged():
    assert INDICATORS.get("atr").alerts == {} and INDICATORS.get("atr").hidden == ()
