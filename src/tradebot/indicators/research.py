# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Indicators from the research literature: internal bar strength, trend t-statistic, moving average distance and
Yang-Zhang volatility. Sources, exact rules and how they did in our own tests: ``RESEARCH.md``.

Every output uses only the current and earlier candles.
"""

from __future__ import annotations

import numpy as np
from numpy.lib.stride_tricks import sliding_window_view

from tradebot.core import ops
from tradebot.core.registry import IntParam, Param
from tradebot.indicators.base import BaseIndicator, Style
from tradebot.indicators.more import _back, _rows


def _sqrt(x):
    return x.sqrt() if ops.is_torch(x) else np.sqrt(x)


def _log(x):
    return x.log() if ops.is_torch(x) else np.log(x)


class InternalBarStrength(BaseIndicator):
    name = "ibs"
    category = "oscillator"
    description = "Internal Bar Strength: where the close sits in the candle's range (0 = at the low, 1 = at the high)"
    params = {"low": Param(0.2, 0.02, 0.5, "a close in this lowest part of the range counts as weak"),
              "high": Param(0.8, 0.5, 0.98, "a close above this part of the range counts as strong")}
    outputs = ("value", "weak", "strong")
    overlay = False
    levels = (0.2, 0.8)
    units = {"value": "ibs"}
    alerts = {"weak": "the candle closed near its low", "strong": "the candle closed near its high"}

    @classmethod
    def compute(cls, o, low, high):
        span = o.high - o.low
        flat = ~(span > 0)  # no range (or no data): undefined
        value = ops.where(flat, ops.NAN, (o.close - o.low) / ops.where(flat, 1.0, span))
        return {"value": value, "weak": ops.flag(value < low, value), "strong": ops.flag(value > high, value)}


def _trend_tstat(y: np.ndarray, n: int, chunk: int = 2048) -> tuple[np.ndarray, np.ndarray]:
    """Rolling regression of ``y`` (``rows, time``) on time over ``n`` samples: the slope's Newey-West
    t-statistic (Bartlett weights, ``floor(4 (n/100)^(2/9))`` lags) and the fit's R²."""
    t_out, r_out = np.full(y.shape, np.nan), np.full(y.shape, np.nan)
    if y.shape[-1] < n:
        return t_out, r_out
    lags = int(4 * (n / 100) ** (2 / 9))
    x = np.arange(n) - (n - 1) / 2
    sxx = float((x * x).sum())
    windows = sliding_window_view(y, n, axis=-1)
    for row in range(y.shape[0]):
        for a in range(0, windows.shape[1], chunk):  # in chunks: a window matrix of all candles can be large
            w = windows[row, a:a + chunk]
            c = w - w.mean(-1, keepdims=True)
            slope = c @ x / sxx
            resid = c - slope[:, None] * x
            u = resid * x
            var = (u * u).sum(-1)
            for k in range(1, lags + 1):
                var = var + 2 * (1 - k / (lags + 1)) * (u[:, k:] * u[:, :-k]).sum(-1)
            total, left = (c * c).sum(-1), (resid * resid).sum(-1)
            with np.errstate(divide="ignore", invalid="ignore"):
                # an exactly straight line has no error: a very large, finite t-statistic instead of a division by 0
                t = slope * sxx / np.sqrt(np.maximum(var, 1e-18 * sxx))
                r2 = np.where(total > 0, 1 - left / total, 0.0)
            at = slice(a + n - 1, a + n - 1 + len(w))
            t_out[row, at], r_out[row, at] = t, r2
    return t_out, r_out


class TrendTStat(BaseIndicator):
    name = "trend_tstat"
    category = "trend"
    description = "Trend significance: the t-statistic of a line fitted through the log price, and how well it fits"
    params = {"period": IntParam(252, 10, 500, "candles the line is fitted through"),
              "threshold": Param(2.0, 0.5, 20.0, "a t-statistic beyond this (up or down) counts as a clear trend")}
    outputs = ("tstat", "r2", "up", "down")
    overlay = False
    hidden = ("r2",)
    levels = (-2.0, 0.0, 2.0)
    styles = {"tstat": Style(color="accent", width=1.6)}
    units = {"tstat": "tstat", "r2": "r2"}
    alerts = {"up": "clear uptrend (t-statistic above the threshold)",
              "down": "clear downtrend (t-statistic below minus the threshold)"}

    @classmethod
    def compute(cls, o, period, threshold):
        y, shape = _rows(_log(o.close))
        t, r2 = _trend_tstat(y, period)
        t, r2 = _back(t, shape, o.close), _back(r2, shape, o.close)
        return {"tstat": t, "r2": r2, "up": ops.flag(t > threshold, t), "down": ops.flag(t < -threshold, t)}


class MovingAverageDistance(BaseIndicator):
    name = "ma_distance"
    category = "trend"
    description = "Moving average distance: how far the short average is above the long one (0.1 = 10%)"
    params = {"fast": IntParam(21, 2, 100, "candles in the short average"),
              "slow": IntParam(200, 10, 500, "candles in the long average")}
    outputs = ("value",)
    overlay = False
    levels = (0.0,)
    units = {"value": "ratio"}

    @classmethod
    def compute(cls, o, fast, slow):
        return {"value": ops.sma(o.close, fast) / ops.sma(o.close, slow) - 1.0}


class YangZhang(BaseIndicator):
    name = "yang_zhang"
    category = "volatility"
    description = "Yang-Zhang volatility per candle from open, high, low and close (0.01 = 1%)"
    params = {"period": IntParam(21, 3, 250, "candles the volatility is measured over")}
    outputs = ("value",)
    overlay = False
    units = {"value": "ratio"}

    @classmethod
    def compute(cls, o, period):
        gap = _log(o.open / ops.shift(o.close, 1))
        body = _log(o.close / o.open)
        up, down = _log(o.high / o.open), _log(o.low / o.open)
        unbias = period / (period - 1)
        overnight = ops.rolling_std(gap, period) ** 2 * unbias
        open_close = ops.rolling_std(body, period) ** 2 * unbias
        # Rogers-Satchell; a candle whose open or close lies outside its high/low is bad data, never negative variance
        ranges = ops.sma(ops.maximum(up * (up - body) + down * (down - body), 0.0), period)
        k = 0.34 / (1.34 + (period + 1) / (period - 1))
        return {"value": _sqrt(overnight + k * open_close + (1 - k) * ranges)}
