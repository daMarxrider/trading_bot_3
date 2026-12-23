# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Strategies from the research literature. Sources, exact rules and how they did in our own tests: ``RESEARCH.md``.

The defaults come from the sources or are common variants of them; none was fitted to our data.
"""

from __future__ import annotations

import numpy as np

from tradebot.algorithms.base import BaseAlgorithm
from tradebot.core import ops
from tradebot.core.registry import IntParam, Param
from tradebot.indicators.more import _back, _rows
from tradebot.indicators.research import InternalBarStrength

#: Channel lengths of the Donchian ensemble (Zarattini, Pagani & Barbon 2025).
DONCHIAN_LOOKBACKS = (5, 10, 20, 30, 60, 90, 150, 250, 360)


class IbsReversion(BaseAlgorithm):
    name = "ibs_reversion"
    description = "Buy a close near the candle's low, sell a close near its high (Internal Bar Strength)"
    params = {
        "lower": Param(0.2, 0.02, 0.9, "Buy when the close is in this lowest part of the candle's range (0.2 = the "
                                       "bottom fifth). Lower waits for weaker closes."),
        "upper": Param(0.8, 0.1, 0.98, "Sell when the close is above this part of the candle's range (0.8 = the top "
                                       "fifth)."),
    }

    def signals(self, o, p):
        ibs = InternalBarStrength.compute(o, low=p["lower"], high=p["upper"])["value"]
        return ops.latch(ibs < p["lower"], ibs > p["upper"])

    def chart_indicators(self):
        return [InternalBarStrength()]


def donchian_trend(close, n: int):
    """One model of the ensemble: in at the highest close of ``n`` candles, out at a close on or below the middle of
    the previous candle's channel.

    Simplified from the paper, whose stop follows the middle upwards only: the middle rarely falls while a position is
    held, so the two disagree on about 1 candle in 80,000 (see RESEARCH.md), and this version runs in one pass
    for a whole population of parameters.
    """
    upper = ops.rolling_max(close, n)
    middle = (upper + ops.rolling_min(close, n)) / 2
    enter = close >= upper
    # When an old high leaves the window, a new high can lie below the previous middle: that is an entry, not an exit
    # (with a position open the two never coincide).
    return ops.latch(enter, (close <= ops.shift(middle, 1)) & ~enter)


class DonchianEnsemble(BaseAlgorithm):
    name = "donchian_ensemble"
    description = "The average of nine breakout models from 5 to 360 candles, each leaving at its channel's middle"
    params = {"scale": IntParam(100, 25, 400, "Percent of the nine channel lengths (5 to 360 candles). Below 100 "
                                              "reacts faster, above 100 slower.")}

    def signals(self, o, p):
        return self.ensemble(o.close, p["scale"])

    def short_signals(self, o, p, long):  # the mirror: short breakouts to the downside, flat without a trend
        return self.ensemble(-o.close, p["scale"])

    @staticmethod
    def ensemble(close, scale: int):
        models = [donchian_trend(close, max(2, round(n * scale / 100))) for n in DONCHIAN_LOOKBACKS]
        return sum(models) / len(models)


class TimedTrend(BaseAlgorithm):
    """Our own combination, not from a paper: the Donchian ensemble, trading only into the candle's extreme."""

    name = "timed_trend"
    description = "The Donchian ensemble, but it adds only on weak closes and reduces only on strong ones"
    params = {
        "scale": DonchianEnsemble.params["scale"],
        "split": Param(0.5, 0.1, 0.9, "Add to the position only when the close is below this part of the candle's "
                                      "range, reduce it only above."),
    }
    vectorized = False
    poolable = False  # nearly the same votes as donchian_ensemble, and evaluated one by one

    def signals(self, o, p):
        ibs = InternalBarStrength.compute(o, low=0.2, high=0.8)["value"]
        return self.timed(o, DonchianEnsemble.ensemble(o.close, p["scale"]), ibs, float(p["split"]))

    def short_signals(self, o, p, long):  # the mirror: adds to the short on strong closes, covers on weak ones
        ibs = InternalBarStrength.compute(o, low=0.2, high=0.8)["value"]
        return self.timed(o, DonchianEnsemble.ensemble(-o.close, p["scale"]), 1.0 - ibs, float(p["split"]))

    @staticmethod
    def timed(o, target, ibs, split: float):
        target, shape = _rows(target)
        ibs = np.broadcast_to(_rows(ibs)[0], target.shape)
        pos, now = np.zeros_like(target), np.zeros(target.shape[0])
        for t in range(target.shape[1]):
            want = target[:, t]
            trade = ((want > now) & (ibs[:, t] < split)) | ((want < now) & (ibs[:, t] > split))
            now = np.where(trade, want, now)
            pos[:, t] = now
        return _back(pos, shape, o.close)

    def chart_indicators(self):
        return [InternalBarStrength()]
