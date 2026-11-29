"""Most of ops and numpy, with keyword arguments, chained comparisons and a latch."""

import numpy as np

from tradebot.core import ops
from tradebot.core.registry import IntParam
from tradebot.indicators.base import BaseIndicator, INDICATORS
from tradebot.algorithms.base import BaseAlgorithm


class Kitchen(BaseIndicator):
    name = "kitchen"
    params = {"fast": IntParam(8, 2, 50), "slow": IntParam(21, 5, 200)}
    outputs = ("ema", "wilder", "std", "hi", "lo", "chan", "vwapish", "cross", "held", "clip", "cum", "mod")
    overlay = True

    @classmethod
    def compute(cls, o, fast, slow):
        ema = ops.ema(o.close, fast)
        wil = ops.wilder(o.close, slow)
        std = ops.rolling_std(o.close, slow)
        hi = ops.rolling_max(o.high, slow)
        lo = ops.rolling_min(o.low, slow)
        chan = (o.close - lo) / (hi - lo) * 100
        day = np.arange(len(o.close)) % 24 == 0
        typical = (o.high + o.low + o.close) / 3
        vwapish = ops.cumsum_since(typical * o.volume, day) / ops.cumsum_since(o.volume, day)
        cross = ops.cross_above(ema, wil) * 1.0
        held = ops.latch(ops.cross_above(ema, wil), ops.cross_below(ema, wil))
        clip = np.clip(chan, 20, 80)
        cum = ops.cumsum(ops.nan_to_num(o.close / ops.shift(o.close, 1) - 1))
        between = (20 < chan) & (chan < 80)
        mod = np.where(between, (o.close // 7) % 5 - 2 ** 2, -(abs(o.close) % 3))
        bb = INDICATORS.get("bbands").compute(o, period=slow, width=2.0)
        return {"ema": ema, "wilder": wil, "std": std, "hi": hi, "lo": lo, "chan": chan, "vwapish": vwapish,
                "cross": cross, "held": held + 0 * bb["upper"], "clip": clip, "cum": cum, "mod": mod}


class KitchenTrend(BaseAlgorithm):
    name = "kitchen_trend"
    description = "Hold while the fast EMA is above Wilder's average"
    params = {"fast": IntParam(8, 2, 50), "slow": IntParam(21, 5, 200)}

    def signals(self, o, p):
        k = Kitchen.compute(o, fast=p["fast"], slow=p["slow"])
        return ops.latch(ops.cross_above(k["ema"], k["wilder"]), ops.cross_below(k["ema"], k["wilder"]))
