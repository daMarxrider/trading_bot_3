# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Crypto exchanges, all driven through ccxt."""

from __future__ import annotations

import math
from datetime import datetime, timezone
from typing import ClassVar

from tradebot.brokers.base import AccountUnclear, BaseBroker, OrderNotSent
from tradebot.core.models import AssetClass, Balance, Order, OrderStatus, OrderType, Side, Ticker, to_ohlc_frame

_STATUS = {"open": OrderStatus.OPEN, "closed": OrderStatus.CLOSED, "canceled": OrderStatus.CANCELED,
           "expired": OrderStatus.CANCELED, "rejected": OrderStatus.CANCELED}


class CcxtBroker(BaseBroker):
    """Live-trading adapter for any ccxt exchange. Subclasses only set ``name``/``exchange_id``."""

    exchange_id: ClassVar[str]
    #: ccxt counts contract amounts of this exchange in contracts, in orders and in fills (read in its code). Without
    #: that, only contracts of one coin are traded: there both ways of counting agree.
    counts_contracts: ClassVar[bool] = False
    asset_classes = frozenset({AssetClass.CRYPTO})
    credential_keys = ("api_key", "secret")

    def __init__(self, credentials=None, data=None, sandbox: bool = False, exchange=None):
        super().__init__(credentials, data)
        if exchange is None:
            import ccxt

            if not hasattr(ccxt, self.exchange_id):
                raise NotImplementedError(f"ccxt {ccxt.__version__} has no exchange {self.exchange_id!r}")
            config = {"enableRateLimit": True}
            mapping = {"api_key": "apiKey", "secret": "secret", "password": "password", "uid": "uid"}
            config.update({mapping[k]: v for k, v in self.credentials.items() if k in mapping and v})
            exchange = getattr(ccxt, self.exchange_id)(config)
            if sandbox:
                exchange.set_sandbox_mode(True)
        self.exchange = exchange

    def get_ticker(self, symbol: str) -> Ticker:
        t = self.exchange.fetch_ticker(symbol)
        ts = datetime.fromtimestamp(t["timestamp"] / 1000, timezone.utc) if t.get("timestamp") else None
        return Ticker(symbol, float(t["last"]), t.get("bid"), t.get("ask"), ts)

    def get_klines(self, symbol: str, timeframe: str = "1d", limit: int = 500):
        rows = self.exchange.fetch_ohlcv(symbol, timeframe, limit=limit)
        return to_ohlc_frame(rows) if rows else super().get_klines(symbol, timeframe, limit)

    def place_order(self, symbol, side, amount, type=OrderType.MARKET, price=None, *, reduce_only=False) -> Order:
        type, side = OrderType(type), Side(side)
        if type is OrderType.LIMIT and price is None:
            raise ValueError("limit orders need a price")
        size = self.contract_size(symbol)
        amount = self._rounded(symbol, amount, size)
        if price is not None:
            price = float(self.exchange.price_to_precision(symbol, price))
        # a unified parameter of ccxt, for contracts only: a spot market refuses orders with parameters it doesn't know
        extra = ({"reduceOnly": True},) if reduce_only and self.exchange.market(symbol).get("contract") else ()
        raw = self.exchange.create_order(symbol, type.value, side.value, amount, price, *extra)
        return self._order(raw, symbol, side, type, amount, price, size)

    def reduce_order(self, symbol, side, amount) -> Order:
        return self.place_order(symbol, side, amount, reduce_only=True)

    def _rounded(self, symbol: str, amount: float, size: float) -> float:
        """``amount`` coins as the exchange counts them; the 12 digits keep 0.003 / 0.001 from being cut to 2."""
        return float(self.exchange.amount_to_precision(symbol, amount if size == 1 else float(f"{amount / size:.12g}")))

    def check_order(self, symbol: str, amount: float, price: float) -> float:
        size = self.contract_size(symbol)
        count = self._rounded(symbol, amount, size)  # ccxt raises InvalidOrder when nothing is left
        limits = self.exchange.market(symbol).get("limits") or {}
        for what, value in (("amount", count), ("cost", count * size * price)):
            least = float((limits.get(what) or {}).get("min") or 0)
            if count <= 0 or value < least:
                raise OrderNotSent(f"{symbol}: {amount:.8g} is too small for an order ({what} {value:.8g}, "
                                   f"at least {least:.8g})")
        return count * size

    def contract_size(self, symbol: str) -> float:
        self.exchange.load_markets()
        market = self.exchange.market(symbol)
        if not market.get("contract"):
            return 1.0
        if market.get("option") or market.get("linear") is not True or market.get("settle") != market.get("quote"):
            raise OrderNotSent(f"{symbol}: only linear futures and perpetuals (settled in the quote currency) are traded; "
                               "an inverse contract or an option isn't worth a fixed number of coins")
        size = float(market.get("contractSize") or 0)
        if not (math.isfinite(size) and size > 0):
            raise OrderNotSent(f"{symbol}: {self.name} doesn't say how many coins a contract is")
        if size != 1 and not self.counts_contracts:
            raise OrderNotSent(f"{symbol}: a contract is {size:g} coins, and it isn't verified how {self.name} counts them")
        return size

    def cancel_order(self, order_id: str, symbol: str | None = None) -> bool:
        self.exchange.cancel_order(order_id, symbol)
        return True

    def get_order(self, order_id: str, symbol: str | None = None) -> Order | None:
        if not getattr(self.exchange, "has", {}).get("fetchOrder"):
            return None
        raw = self.exchange.fetch_order(order_id, symbol)
        side = Side(raw.get("side") or "buy")
        type = OrderType(raw.get("type") if raw.get("type") in ("market", "limit") else "market")
        known = symbol or raw.get("symbol")
        size = self.contract_size(known) if known else 1.0
        return self._order(raw, symbol, side, type, float(raw.get("amount") or 0), raw.get("price"), size)

    def leg_position(self, symbol: str) -> float | None:
        """Contracts (futures, perpetuals): the open position, signed, in base units; spot: the base balance."""
        self.exchange.load_markets()
        market = self.exchange.market(symbol)
        if market.get("contract"):
            if not getattr(self.exchange, "has", {}).get("fetchPositions"):
                return None
            total = 0.0
            for p in self.exchange.fetch_positions([symbol]):
                if p.get("symbol") != market["symbol"]:
                    continue
                if p.get("contracts") is None:
                    raise AccountUnclear(f"{symbol}: {self.name} reported a position without its size")
                size = float(p["contracts"]) * float(p.get("contractSize") or market.get("contractSize") or 1)
                total += -size if p.get("side") == "short" else size
            return total
        balance, base = self.exchange.fetch_balance(), market["base"]
        sides = [balance.get(k) or {} for k in ("free", "used", "total")]
        if not any(sides) or all(s.get(base) is None for s in sides) and any(base in s for s in sides):
            raise AccountUnclear(f"{symbol}: {self.name} sent an empty balance")
        held = self._balances(balance).get(base)
        return held.total if held else 0.0

    def get_balance(self) -> dict[str, Balance]:
        return self._balances(self.exchange.fetch_balance())

    @staticmethod
    def _balances(bal: dict) -> dict[str, Balance]:
        free, used = bal.get("free", {}), bal.get("used", {})
        return {
            asset: Balance(asset, float(free.get(asset) or 0), float(used.get(asset) or 0))
            for asset in set(free) | set(used)
            if (free.get(asset) or 0) or (used.get(asset) or 0)
        }

    @staticmethod
    def _order(raw, symbol, side, type, amount, price, size=1.0) -> Order:
        """``size``: coins per contract; ``raw`` and ``amount`` count contracts, the result coins."""
        ts = raw.get("timestamp")
        status = _STATUS.get(raw.get("status"), OrderStatus.OPEN)
        if status is OrderStatus.CANCELED and raw.get("filled") is None:
            status = OrderStatus.OPEN  # over, but not how much of it filled: look it up again, never take it for nothing
        if status is OrderStatus.CLOSED and raw.get("filled") is not None and float(raw["filled"]) <= 0:
            status = OrderStatus.OPEN  # filled, and nothing of it: one of the two is wrong, so look again (#498)
        return Order(
            id=str(raw["id"]),
            symbol=raw.get("symbol") or symbol,
            side=side,
            type=type,
            amount=float(raw.get("amount") or amount) * size,
            price=raw.get("average") or raw.get("price") or price,
            status=status,
            filled=float(raw.get("filled") or 0) * size,
            timestamp=datetime.fromtimestamp(ts / 1000, timezone.utc) if ts else None,
            raw=raw,
        )


class BinanceBroker(CcxtBroker):
    name = "binance"
    counts_contracts = True
    exchange_id = "binance"


class KucoinBroker(CcxtBroker):
    name = "kucoin"
    title = "KuCoin"
    counts_contracts = True
    exchange_id = "kucoin"
    credential_keys = ("api_key", "secret", "password")  # KuCoin API passphrase


class PionexBroker(CcxtBroker):
    """Extension point: activates automatically once the installed ccxt ships a ``pionex`` exchange."""

    name = "pionex"
    exchange_id = "pionex"
