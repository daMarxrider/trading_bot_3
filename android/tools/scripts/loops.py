"""A hand-written indicator with a loop: a streak counter and its RSI (Connors' second part)."""

import math

import numpy as np

from tradebot.core import ops
from tradebot.core.registry import IntParam, Param
from tradebot.indicators.base import BaseIndicator
from tradebot.indicators.builtin import RSI


def streak(close):
    out = np.zeros(len(close))
    for i in range(1, len(close)):
        if close[i] > close[i - 1]:
            out[i] = out[i - 1] + 1 if out[i - 1] > 0 else 1
        elif close[i] < close[i - 1]:
            out[i] = out[i - 1] - 1 if out[i - 1] < 0 else -1
        else:
            out[i] = 0
    return out


class ConnorsLite(BaseIndicator):
    name = "connors_lite"
    description = "Price RSI, streak RSI and a percent rank, averaged"
    params = {"rsi_len": IntParam(3, 2, 20), "rank_len": IntParam(50, 10, 200), "weight": Param(1.0, 0.5, 2.0)}
    outputs = ("value", "streak", "rank", "low")
    overlay = False
    levels = (10.0, 90.0)
    alerts = {"low": "Connors lite below 10"}
    hidden = ("streak",)

    @classmethod
    def compute(cls, o, rsi_len, rank_len, weight):
        price = RSI.compute(o, period=rsi_len)["value"]
        s = streak(o.close)
        change = o.close / ops.shift(o.close, 1) - 1
        rank = np.full(len(change), np.nan)
        for i in range(rank_len, len(change)):
            window = change[i - rank_len:i]
            rank[i] = 100.0 * np.sum(window < change[i]) / rank_len
        value = (price * weight + rank) / (1 + weight)
        value = np.where(np.isnan(price), np.nan, value)
        return {"value": value, "streak": s, "rank": rank, "low": ops.flag(value < 10, value)}
