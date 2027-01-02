# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Live trading loop.

Uses the exact execution model of the backtester: on each *closed* candle the
algorithm's target position is evaluated and the bot buys/sells to match it.
``stake`` caps the quote-currency value of a single entry (the legacy
``max_trading_value``). Dry-run is the default; nothing is sent unless
``dry_run=False``.

With a sizing model (``tradebot.algorithms.sizing``, #147) the entry buys ``stake`` times the size instead of
the whole stake; the target it follows is the algorithm's own signal.

A target above 0.5 buys; once in, a lower target sells that share of the holding (a combo's take-profits in
steps scale out, #150) and a target of 0 sells everything. The bot follows the same rules as the backtest
(the algorithm decides on the closed candles), but acts at the close: a combo's intrabar stop that the
backtest fills inside a candle is sold here at that candle's close.

With a ``stream`` (:class:`tradebot.data.stream.MarketStream`, #158) the bot also watches the price between the
closes. A combo with ``fills="intrabar"`` then sells inside the candle when the candle's low reaches its stop
or its high a take-profit (the levels the backtest fills against, :meth:`~tradebot.algorithms.combo.Combo.
exit_levels`), and the risk guard checks the open profit on every price, so a halt with ``close_on_halt``
sells right away. Entries (a limit entry too) still go in at the close. Without the stream, or when it falls
back to polling, the same happens on every poll. As in the backtest, the bot doesn't enter again at the close of a candle
it got out in, nor before (:attr:`TradingBot.exit_candle`), and only prices from after the entry count.
"""

from __future__ import annotations

import logging
import math
import queue
import re
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Callable

import pandas as pd

from tradebot import notify
from tradebot.algorithms.base import BaseAlgorithm
from tradebot.brokers.base import BaseBroker
from tradebot.core.models import Order, Side
from tradebot.core.timeframes import candle_close, to_timedelta
from tradebot.journal import Journal
from tradebot.live.candles import check_candles, closes_at, drop_forming, too_old
from tradebot.live.orders import FEE_TOLERANCE, in_words, refused, settle
from tradebot.live.risk import RiskEvent, RiskGuard, RiskLimits, check_stake, check_tradable

log = logging.getLogger(__name__)
#: For so many seconds, and so many times, every look has to miss a position until it counts as gone (#511)
MISSED, LOOKS = 300.0, 3
RETRY_FIRST, RETRY_MAX = 2.0, 60.0  #: seconds between two attempts at an exit that fails: doubling up to the maximum
STEP_RETRY_FIRST, STEP_RETRY_MAX = 5.0, 300.0  #: the same for a whole step that left a position without its exit (#500)


@dataclass
class BotEvent:
    time: datetime
    symbol: str
    target: float
    action: str  #: "buy", "sell" or "hold"
    price: float
    amount: float = 0.0
    order: Order | None = None
    dry_run: bool = True
    note: str = ""


@dataclass
class TradingBot:
    broker: BaseBroker
    algorithm: BaseAlgorithm
    symbol: str
    timeframe: str = "1h"
    stake: float = 100.0
    history: int = 500
    dry_run: bool = True
    on_event: Callable[[BotEvent], None] | None = None
    holding: float = 0.0  #: base-asset amount this bot currently manages
    fraction: float = 0.0  #: the target the holding stands for (1 after a full entry, less after scaling out)
    events: list[BotEvent] = field(default_factory=list)
    risk: RiskLimits | None = None  #: safety limits (#154); see :mod:`tradebot.live.risk`
    on_risk: Callable[[RiskEvent], None] | None = None  #: called on every risk trigger (notification hook)
    entry_price: float = 0.0  #: price the current position was bought at
    guard: RiskGuard | None = field(default=None, init=False, repr=False)
    journal: Journal | None = None  #: every order is stored here (#159); see :mod:`tradebot.journal`
    stream: object | None = None  #: a :class:`~tradebot.data.stream.MarketStream`: act inside the candle (#158)
    levels: dict | None = field(default=None, init=False, repr=False)  #: the intrabar exits for the current candle
    _levels_for: pd.Timestamp | None = field(default=None, init=False, repr=False)  #: the candle they apply to
    #: limits shared with other bots (#157): ``check(bot)`` returns a halt message or None, ``check_entry(bot,
    #: value)`` a rejection or None, ``close_on_halt`` sells the position on a shared halt; see :mod:`tradebot.live.manager`
    account: object | None = None
    realized: float = 0.0  #: profit of the closed trades since start (quote currency, before fees)
    last_price: float = 0.0  #: the last closed candle's close, or a newer price of the stream while it holds a position
    stopped: bool = False  #: set (from any thread) to stop the bot: it begins no order from then on
    pending: str = ""  #: a live order whose outcome isn't known (yet): the bot trades no more until it is cleared (#425)
    pending_target: float = 0.0  #: the :attr:`fraction` the bot has once the pending order has filled
    pending_buy: float = 0.0  #: how much the pending order buys (0: it sells); the shared limits count it as bought (#484)
    before_order: Callable[[], None] | None = None  #: called with ``pending`` set, before a live order goes out: save it, or raise and it isn't sent
    fill_timeout: float = 30.0  #: seconds to wait for a live order to fill; then the rest is cancelled
    poll_seconds: float = 1.0
    ordering: bool = field(default=False, init=False, repr=False)  #: this step began an order; its result may be open
    entered: float = 0.0  #: when the position was bought (epoch seconds); prices from before it don't count against it
    exit_candle: float = 0.0  #: end of the candle a stop, take-profit or halt last sold in: no entry until a later one has closed
    taken: list[float] = field(default_factory=list)  #: the prices of the take-profits sold in that candle
    unsold: bool = field(default=False, init=False)  #: the last step should have sold (more) and couldn't
    retry_pause: float = field(default=0.0, init=False, repr=False)  #: seconds until the step is tried again in the same candle; 0: it isn't
    found: float | None = None  #: how much of :attr:`holding` the account had when it contradicted it (#511); None: it didn't
    offset: Callable[[], float] = field(default=float, repr=False)  #: what saved pairs are short in the bot's contract: the exchange shows the sum
    check_command: str = "the `checked` command"  #: how the user corrects the position
    _doubt: int = field(default=0, init=False, repr=False)  #: how many looks in a row found less than the bot holds
    _missed: float = field(default=0.0, init=False, repr=False)  #: for how many seconds they did
    _missed_at: float | None = field(default=None, init=False, repr=False)  #: when the last look did; None: it failed or found all
    _unread: bool = field(default=False, init=False, repr=False)  #: the last look at the account failed
    clock: Callable[[], float] = field(default=time.monotonic, repr=False)
    _forming: pd.Timestamp | None = field(default=None, init=False, repr=False)  #: the newest candle heard of
    _before: tuple[float, float] | None = field(default=None, init=False, repr=False)  #: the entry candle's low and high before the entry; saved, or a restart would take a newer low for an old one
    _retry: dict[str, tuple[float, float]] = field(default_factory=dict, init=False, repr=False)  #: exit that failed -> (not before, pause)
    _told: set[str] = field(default_factory=set, init=False, repr=False)  #: why it failed, as far as the user was told (#477)

    def _risk_trigger(self, e: RiskEvent) -> None:
        notify.notify("risk", f"Risk guard: {self.symbol} {e.kind}", e.message)
        if self.on_risk:
            self.on_risk(e)

    def __post_init__(self):
        check_tradable(self.symbol)
        self.stake = check_stake(self.stake)
        if self.risk is not None:
            self.guard = RiskGuard(self.risk, self.stake, self._risk_trigger)
        if getattr(self.broker, "simulated", False) and not self.dry_run:  # resume a persistent paper account
            held = self.broker.get_balance().get(self.base_asset)
            self.holding = held.total if held else 0.0

    @property
    def base_asset(self) -> str:
        return self.symbol.split("/")[0]

    def closed_candles(self) -> pd.DataFrame:
        df = self.broker.get_klines(self.symbol, self.timeframe, self.history)
        df = drop_forming(df, self.symbol, self.timeframe)
        check_candles(df, self.symbol, self.timeframe)
        return df

    @property
    def mode(self) -> str:
        return "dry" if self.dry_run else "paper" if getattr(self.broker, "simulated", False) else "live"

    def _journal(self, event: BotEvent) -> None:
        if not self.journal or event.action not in ("buy", "sell"):
            return
        try:
            bot = f"{self.algorithm.__class__.__name__} {self.timeframe}"
            if event.order:
                self.journal.record_order(event.order, self.broker, mode=self.mode, bot=bot, note=event.note)
            else:  # dry run: nothing was sent, record the intended fill at the candle's close
                self.journal.record(self.symbol, event.action, event.amount, event.price, mode=self.mode,
                                    broker=getattr(self.broker, "name", ""), bot=bot, note=event.note)
        except Exception:  # a broken journal must never stop the bot
            log.exception("journal write failed for %s", self.symbol)

    def _order(self, event: BotEvent, side: Side) -> bool:
        """Send the order of ``event`` (nothing in a dry run); ``event.amount`` is then what filled. False when nothing
        was bought or sold: the bot was stopped, nothing filled, or (:attr:`pending`) nobody knows."""
        self.ordering = True  # before the check, so whoever sets ``stopped`` sees either no order or this flag
        if self.stopped:
            self.ordering = False
            event.action, event.amount, event.note = "hold", 0.0, "stopped before the order was sent"
            return False
        if self.dry_run:
            return True
        if self.mode != "live":  # the paper account fills at once, here
            event.order = self.broker.place_order(self.symbol, side, event.amount)
            return True
        return self._live_order(event, side)

    def _live_order(self, event: BotEvent, side: Side) -> bool:
        what = f"{side.value} {event.amount:.8g} {self.symbol}"
        self.pending = f"{what} was sent at {datetime.now(timezone.utc):%Y-%m-%d %H:%M} UTC and may have gone through"
        self.pending_target, self.pending_buy = event.target, event.amount if side is Side.BUY else 0.0
        if self.before_order:
            try:
                self.before_order()
            except Exception:  # not written down, so not sent (#481)
                self.pending = ""
                raise
        try:
            # a sale never opens a short, also when the position went away since it was looked up (#479)
            send = self.broker.reduce_order if side is Side.SELL else self.broker.place_order
            order = send(self.symbol, side, event.amount)
        except Exception as exc:
            if not refused(exc, self.broker):
                return self._unknown(event, exc)
            self.pending = ""  # nothing was placed
            raise
        try:
            event.order, filled = settle(self.broker, order, event.amount, self.fill_timeout, self.poll_seconds)
        except Exception as exc:
            self.pending = f"{what} was accepted as order {order.id}, but not how much of it filled"
            return self._unknown(event, exc)
        self.pending = ""
        if filled <= 0:
            event.action, event.amount, event.note = "hold", 0.0, f"order {order.id} was cancelled; nothing filled"
            return False
        if filled < event.order.amount * (1 - 1e-6):
            event.note = f"{event.note}, " if event.note else ""
            event.note += f"{filled:.6g} of {event.order.amount:.6g} filled"
            event.amount = filled
        else:  # also a sale: on futures it is rounded to whole contracts (#465)
            event.amount = filled
        return True

    def _unknown(self, event: BotEvent, exc: Exception) -> bool:
        log.critical("%s: %s (%r); no more orders until it is checked", self.symbol, self.pending, exc)
        notify.notify("error", f"Check your account: {self.symbol}",
                      f"{self.pending}. The bot places no more orders until you have checked.")
        event.action, event.amount, event.note = "hold", 0.0, f"halted: {self.pending}; check the account"
        return False

    @property
    def is_contract(self) -> bool:
        """A future or perpetual, as ccxt writes them: ``BTC/USDT:USDT``."""
        return ":" in self.symbol

    def _sellable(self) -> float | None:
        """How much of the symbol the account can sell, None when it doesn't say."""
        if self.is_contract:  # a position, not coins on the account
            held = self.broker.leg_position(self.symbol)
            return None if held is None else max(held, 0.0)
        balance = self.broker.get_balance()
        held = balance.get(self.base_asset)
        if held is None and balance and self.mode == "live":
            return 0.0  # brokers leave out what the account doesn't have
        return held.free if held else None

    def _look(self) -> None:
        """Compare the position with the account (#511): with the first step in a candle, and again after growing pauses when
        the account had less or didn't answer. Only when every look for :data:`MISSED` seconds had less it counts as a
        contradiction, as an exchange in trouble can answer "nothing" for minutes; one that shows the position starts over.
        The time around a look that failed doesn't count. Until then nothing changes for the exits. A contradiction is told
        once and saved. The position stays as it is until the user corrects it, and the exits stay on for what was
        found. That isn't taken back when the account has more again: nobody can tell whether the answers were wrong, or the
        user bought for themselves, or the coins are another bot's, and selling those is worse."""
        if self.holding <= 0:
            self.found = None
        if self.mode != "live" or self.holding <= 0 or self.pending:
            self._doubt, self._missed_at, self._unread = 0, None, False
            return
        if self.retry_pause and not (self._doubt or self._unread):  # looked already in this candle
            return
        try:
            there = self._there()
        except Exception as exc:
            log.warning("%s: can't compare the position with the account (%r)", self.symbol, exc)
            self._unread, self._missed_at = True, None
            return
        doubted, self._doubt, self._unread = self._doubt, 0, False
        last, self._missed_at = self._missed_at, None
        fee = FEE_TOLERANCE * self.holding  # coins: of the whole purchase
        if not self.is_contract and self.fraction > 0:
            fee /= self.fraction
        if there is None or there >= self.holding - fee:
            return
        there = there if there > fee else 0.0  # selling by hand may leave some dust
        if self.found is not None and there >= self.found - fee:  # known
            return
        now = self.clock()
        self._missed = 0.0 if not doubted else self._missed if last is None else self._missed + now - last
        if doubted + 1 < LOOKS or self._missed < MISSED:
            self._doubt, self._missed_at = doubted + 1, now
            return
        self.found = there
        log.error("%s: %s", self.symbol, self.contradiction)
        notify.notify("error", f"Not on the account: {self.symbol}",
                      f"{self.contradiction[0].upper()}{self.contradiction[1:]}, at every look for {self._missed / 60:.0f} minutes. The "
                      f"rest was sold, moved, closed or liquidated outside the bot, which sells no more than that from now on. Check "
                      f"the account, stop the bot and tell it what it holds with {self.check_command}, also when all of it is there.")

    def _there(self) -> float | None:
        """How much of the holding the account can have, locked coins included; None when the broker never tells. On a
        contract the exchange shows one position for all: a pair's short leg may hide what this bot holds."""
        held = self.broker.leg_position(self.symbol)
        if held is None or held >= self.holding or not self.is_contract:
            return held
        offset = self.offset()  # before the account: it has them then
        return max(self.broker.leg_position(self.symbol) + offset, 0.0) if offset else max(held, 0.0)

    @property
    def contradiction(self) -> str:
        """What the account said against the position, "" when it didn't."""
        return "" if self.found is None or self.holding <= 0 else \
            f"the bot holds {self.holding:.8g} {self.base_asset}, the account had {f'only {self.found:.8g}' if self.found else 'none'}"

    def _unsold(self, event: BotEvent, reason: str = "") -> None:
        """The position should be sold and can't be: tell the user, once per cause until a sale works again (#477)."""
        cause = re.sub(r"\S*\d\S*", "#", event.note)  # the same with another order id, amount or time is not news
        if cause in self._told:
            return
        self._told.add(cause)
        next_ = "If you closed it or it was liquidated, stop the bot and tell it with the `checked` command." \
            if event.note == self._no_position else "It keeps trying."
        notify.notify("error", f"Not sold: {self.symbol}",
                      f"The bot still holds {self.holding:.8g} {self.base_asset} that it should sell"
                      f"{f' ({reason})' if reason else ''}. {event.note}. {next_}")

    @property
    def _no_position(self) -> str:
        return f"nothing sold: the account has no long position in {self.symbol}"

    def _sell(self, event: BotEvent, target: float = 0.0, reason: str = "") -> None:
        """Sell the whole holding (``target`` 0) or scale out to ``target`` of the position; :attr:`unsold` tells whether
        something of that is still left."""
        self.unsold = True
        self._sell_now(event, target, reason)
        left = self.fraction if self.fraction > 0 else 1.0
        self.unsold = self.holding > 0 and left > target + 1e-9 and not self.pending

    def _sell_now(self, event: BotEvent, target: float, reason: str) -> None:
        free = self._sellable() if not self.dry_run and self.found != 0 else self.found
        if self.found is not None:  # more than that isn't the bot's (#511)
            free = self.found if free is None else min(free, self.found)
        fraction = self.fraction if self.fraction > 0 else 1.0
        event.action = "sell"
        share = self.holding if target <= 1e-9 else self.holding * (1 - target / fraction)
        event.amount = share if free is None else min(share, free)
        bought = self.holding / fraction  # about the whole purchase: its fee is missing from the last slice
        fees = not self.is_contract and target <= 1e-9 and share <= FEE_TOLERANCE * bought
        if fees and not self.dry_run and free is not None and free <= 0:
            self.holding, self.fraction = 0.0, 0.0
            self._retry.clear()
            self._told.clear()
            event.action, event.amount = "hold", 0.0
            event.note = f"nothing left to sell: the last {share:.6g} went into fees"
            return
        if event.amount <= 0:  # an order would be refused, or open a short
            event.action, event.amount = "hold", 0.0
            event.note = f"nothing sold: {self.contradiction}" if self.found == 0 else self._no_position if self.is_contract else \
                f"nothing sold: the account has no free {self.base_asset} (locked in other orders, or sold by hand)"
            if self.found != 0:  # else it is known and told
                self._unsold(event, reason)
            return
        limited = event.amount < share - FEE_TOLERANCE * bought  # part of the coins is locked in other orders
        if target > 1e-9:
            event.note = f"scale out to {target:.0%} of the position"
        try:
            sold = self._order(event, Side.SELL)
        except Exception:
            if not self._gone():
                raise
            log.warning("%s: the exchange refused the sale, the position is gone", self.symbol, exc_info=True)
            event.action, event.amount, event.note, sold = "hold", 0.0, self._no_position, False
        if not sold:
            if not (self.pending or self.stopped):
                self._unsold(event, reason)
            return
        self._retry.clear()
        self._told.clear()
        fill = (event.order.price if event.order else None) or event.price
        unfilled = event.order and event.amount < event.order.amount * (1 - 1e-6)
        if unfilled or limited:
            left = self.holding - event.amount  # partly filled, or partly locked (#473): the next step sells the rest
            self.holding, self.fraction = left, fraction * left / self.holding
        elif target <= 1e-9:
            self.holding, self.fraction = 0.0, 0.0
        else:
            self.holding, self.fraction = self.holding - event.amount, target
        if self.found is not None:
            self.found = max(self.found - event.amount, 0.0)
        self.realized += (fill - self.entry_price) * event.amount
        if self.guard:
            self.guard.record_trade((fill - self.entry_price) * event.amount)
            # a loss that breaks a limit halts right away; what is left is still worth something
            self.guard.check(self.holding * (event.price - self.entry_price))

    def _gone(self) -> bool:
        """After a refused sale: whether the position was closed meanwhile (liquidated, or by hand)."""
        try:
            return self.is_contract and self._sellable() == 0
        except Exception:
            return False

    def _end(self, start: pd.Timestamp) -> float:
        """When the candle from ``start`` ends. Exits are compared by it: the next candle may have another timeframe, and a
        stream may date a stock's day from midnight UTC instead of the exchange's."""
        return closes_at(start, self.timeframe, self.symbol).timestamp()

    def _get_out(self, event: BotEvent, candle: float, target: float = 0.0, reason: str = "", taken: tuple = ()) -> None:
        """A sale the closed candles don't show: a stop, a take-profit or a halt in the candle that ends at ``candle``. That
        is remembered (and saved with the order), or the strategy, which still wants in, would buy right back after a
        restart. ``taken``: the prices of the take-profits it sells."""
        before, done = (self.exit_candle, self.taken), False
        self.exit_candle, self.taken = candle, [*(self.taken if self.exit_candle == candle else ()), *taken]
        try:
            self._sell(event, target, reason)
            done = event.action == "sell" or bool(self.pending)
        finally:
            if not done:
                self.exit_candle, self.taken = before

    def _exit_while_halted(self, event: BotEvent, target: float) -> None:
        """Follow the strategy out of the position, never further in (#470)."""
        fraction = self.fraction if self.fraction > 0 else 1.0
        if self.holding > 0 and target < fraction - 1e-9:
            reason = event.note
            self._sell(event, target)
            if event.action == "sell" and not event.note.startswith(reason):
                event.note = f"{reason}; {event.note}"

    def _shared_sale(self, message: str | None = None) -> bool:
        """Whether the shared daily loss sells this bot's position."""
        if self.account is None or self.holding <= 0 or not getattr(self.account, "close_on_halt", False):
            return False
        message = message or self.account.check(self)
        return bool(message) and getattr(self.account, "halted", message) == message

    def next_step(self, due: float, now: float, failed: bool) -> float:
        """When (epoch seconds) to step again after a step: at ``due``, just after the next candle closes. With a position
        whose step failed, couldn't sell or has to look at the account again, after a short pause that grows (#500)."""
        pause = min(2 * self.retry_pause, STEP_RETRY_MAX) if self.retry_pause else STEP_RETRY_FIRST
        repeat = self.holding > 0 and not self.pending and not self.stopped \
            and (failed or self.unsold and self.found != 0 or self._doubt or self._unread)
        self.retry_pause = pause if repeat and now + pause < due else 0.0
        return now + pause if self.retry_pause else due

    def step(self) -> BotEvent:
        self.ordering = self.unsold = False
        self._look()  # before the candles: a dead data source must not hide a liquidation
        df = self.closed_candles()
        size = 1.0
        if hasattr(self.algorithm, "run_sized"):  # position sizing (#147): follow the signal, size the entry
            signal, sizes = self.algorithm.run_sized(df)
            target, size = float(signal.iloc[-1]), float(sizes.iloc[-1])
        else:
            target = float(self.algorithm.run(df).iloc[-1])
        price = self.last_price = float(df["close"].iloc[-1])
        closed = self._end(df.index[-1])
        event = BotEvent(datetime.now(timezone.utc), self.symbol, target, "hold", price, dry_run=self.dry_run)
        fraction = self.fraction if self.fraction > 0 else 1.0
        halted = self.guard.check(self.holding * (price - self.entry_price) if self.holding > 0 else 0.0) \
            if self.guard else None
        try:
            if self.pending:
                event.note = f"halted: {self.pending}; check the account"
            elif halted:
                event.note = f"halted: {halted.message}"
                if self.risk.close_on_halt and self.holding > 0 and halted.kind != "bad_data":  # a breach, not a glitch
                    self._get_out(event, closed)
                elif halted.allows_exits and self._shared_sale():  # its own halt doesn't hide the shared one (#508)
                    self._get_out(event, closed)
                elif halted.allows_exits:
                    self._exit_while_halted(event, target)
            elif self.account is not None and (shared := self.account.check(self)):
                event.note = f"halted: {shared}"
                # only the daily loss is a lasting halt (``halted``); bad price data never sells, but that of another bot
                # doesn't keep this one in its position either
                lasting = getattr(self.account, "halted", shared) == shared
                if self._shared_sale(shared):
                    self._get_out(event, closed)
                elif lasting or math.isfinite(price):
                    self._exit_while_halted(event, target)
            elif target > 0.5 and self.holding <= 0 and self.retry_pause:  # sold or closed since the step that failed
                event.note = "no entry this late after the close"
            elif target > 0.5 and self.holding <= 0 and closed <= self.exit_candle:
                event.note = "no entry yet after the last stop, take-profit or halt: another candle has to close first"
            elif target > 0.5 and self.holding <= 0:
                event.action, event.amount = "buy", self.stake * size / price
                if size < 1:
                    event.note = f"sized to {size:.0%} of the stake"
                if self.guard:
                    market = self.broker.get_ticker(self.symbol).last if self.risk.price_band else None
                    veto = self.guard.check_entry(event.amount, price, self.holding, market)
                    if veto:
                        event.action, event.amount, event.note = "hold", 0.0, f"rejected: {veto.message}"
                if event.action == "buy" and self.account is not None:
                    veto = self.account.check_entry(self, event.amount * price)
                    if veto:
                        event.action, event.amount, event.note = "hold", 0.0, f"rejected: {veto}"
                self.entered, self._before = time.time(), None  # saved with the order, and set again once it has filled
                if event.action == "buy" and self._order(event, Side.BUY):
                    self.entered = time.time()
                    self.holding, self.fraction = event.amount, target
                    self.entry_price = (event.order.price if event.order else None) or price
            elif self.holding > 0 and target < fraction - 1e-9:
                self._sell(event, target)
        finally:  # also when the exchange refused the order: the position needs its exits inside the candle
            if self.stream is not None:
                known, self.levels = self.levels, exit_levels(self.algorithm, df) if self.holding > 0 else None
                if self.levels and closed < self.exit_candle:  # again in the same candle: these were sold already
                    self.levels["take_profits"] = _left(self.levels.get("take_profits", []), self.taken)
                if self.levels is None and self.holding > 0 and self.unsold:  # the strategy is out, the coins are not
                    self.levels = known
            self._levels_for = df.index[-1] + to_timedelta(self.timeframe)
            self._forming = max(self._forming or self._levels_for, self._levels_for)
        if event.action == "hold" and not event.note:
            event.note = self.contradiction or ("the account can't be read" if self._unread else "")
        return self._finish(event)

    @property
    def after_failure(self) -> str:
        return "retrying next candle" if self.holding <= 0 else "it holds a position, so it tries again within seconds"

    def _finish(self, event: BotEvent) -> BotEvent:
        self.events.append(event)
        self._journal(event)
        log.info("%s %s target=%.2f price=%.6g amount=%.6g%s%s", self.symbol, event.action, event.target,
                 event.price, event.amount, " (dry run)" if self.dry_run else "",
                 f" [{event.note}]" if event.note else "")
        if self.on_event:
            try:
                self.on_event(event)
            except Exception:  # showing it must not undo what was done (#501)
                log.exception("the event of %s couldn't be shown", self.symbol)
        return event

    def on_price(self, price: float, low: float | None = None, high: float | None = None) -> BotEvent | None:
        """A price between two closes (#158): sell on a stop, a take-profit or a risk halt inside the candle.

        ``low``/``high``: the extremes of the candle so far (from the stream's forming candle), so a level the
        price went through between two updates counts too. Returns the event when the bot sold, else None."""
        if self.holding <= 0 or self.stopped or self.pending or not math.isfinite(price):  # a broken tick: never trade on it, wait for the next
            return None
        low = price if low is None else min(low, price)
        high = price if high is None else max(high, price)
        event = BotEvent(datetime.now(timezone.utc), self.symbol, self.fraction, "hold", price, dry_run=self.dry_run)
        self.last_price = price  # the shared limits see what the bots are worth now (#475)
        halt = None
        if self.guard:
            halted = self.guard.check(self.holding * (price - self.entry_price))
            if halted and not (halted.allows_exits and not self.risk.close_on_halt):
                if not self.risk.close_on_halt or halted.kind == "bad_data":
                    return None
                halt = halted.message
        if halt is None and self.account is not None and (shared := self.account.check(self)):
            # as in :meth:`step`: only the daily loss sells. Bad prices of another bot don't hold up this one's exits
            if getattr(self.account, "close_on_halt", False) and getattr(self.account, "halted", shared) == shared:
                halt = shared
        if halt and self._may_try("halt"):
            return self._exit(event, "halt", f"halted inside the candle: {halt}")
        lv = self.levels
        if not lv:
            return None
        stop = lv.get("stop")
        if stop is not None and low <= stop:
            return self._exit(event, "stop", f"stop {stop:.6g} reached inside the candle") if self._may_try("stop") else None
        hit = [(level, size) for level, size in lv.get("take_profits", []) if high >= level]
        reason = f"take-profit {max(level for level, _ in hit):.6g}" if hit else ""
        if not hit or halt or not self._may_try(reason):
            return None
        fraction = self.fraction if self.fraction > 0 else 1.0
        out = self._exit(event, reason, f"{reason} reached inside the candle",
                         max(fraction - sum(size for _, size in hit), 0.0), tuple(level for level, _ in hit))
        if event.action == "sell":  # one that failed stays on
            lv["take_profits"] = [t for t in lv["take_profits"] if t not in hit]
        return out

    def _may_try(self, kind: str) -> bool:
        """Whether an exit may be tried now, or still pauses after a failure. Each kind has its own pause, so that a new
        reason to sell doesn't wait for an older one."""
        return self.clock() >= self._retry.get(kind, (0.0, 0.0))[0]

    def _exit(self, event: BotEvent, kind: str, reason: str, target: float = 0.0, taken: tuple = ()) -> BotEvent | None:
        """A sale inside the candle. One that fails is told once and tried again after a pause (#477): prices come many
        times a second, and as many refused orders would only get the account blocked."""
        event.target, told = target, len(self._told)
        candle = self._end(self._forming) if self._forming is not None else 0.0
        try:
            self._get_out(event, candle, target, reason, taken)
        except Exception as exc:
            log.warning("%s: %s, but selling failed", self.symbol, reason, exc_info=True)
            event.action, event.amount, event.note = "hold", 0.0, f"not sold: {in_words(exc)}"
            self._unsold(event, reason)
        if event.action == "sell" or self.holding <= 0 or self.pending or self.stopped:
            return self._sold(event, reason)
        pause = min(2 * self._retry[kind][1], RETRY_MAX) if kind in self._retry else RETRY_FIRST
        self._retry[kind] = self.clock() + pause, pause
        return self._sold(event, reason) if len(self._told) > told else None

    def _sold(self, event: BotEvent, reason: str) -> BotEvent:
        """The end of a sale inside the candle; with coins left (part or nothing filled) the exits stay on."""
        if event.action != "sell":
            event.note = f"{event.note} ({reason})"
        else:
            event.note = f"{reason}, {event.note}" if event.note else reason
        if self.holding <= 0:
            self.levels = None
        return self._finish(event)

    def precedes_entry(self, tick) -> bool:
        """Whether the price is from before the position was bought: one that waited while the order went out. When even
        now is before the entry, the computer's clock was set back: then every price counts, or the stop would sleep."""
        at = getattr(tick, "time", None)
        return at is not None and at.timestamp() < self.entered <= time.time()

    def _on_tick(self, tick) -> BotEvent | None:
        """Handle one price of the stream; returns the event when something was done about it."""
        start = tick.candle[0]
        current = self._levels_for is not None and start == self._levels_for
        low, high = (tick.candle[3], tick.candle[2]) if current else (None, None)  # a later candle: its price only
        if isinstance(start, pd.Timestamp):
            self._forming = start if self._forming is None else max(self._forming, start)
            if too_old(start, self.symbol, self.timeframe):  # a source stuck in the past: not the price now (#503)
                log.debug("%s: ignored a price from the candle of %s", self.symbol, start)
                return None
        old = self.precedes_entry(tick)
        if current and self.entered >= start.timestamp():  # bought in this candle: only a new low or high is news
            seen = self._before
            if old or seen is None:
                self._before = low, high
            low, high = (low if seen and low < seen[0] else None), (high if seen and high > seen[1] else None)
        if old:
            return None
        try:
            ev = self.on_price(tick.price, low, high)
            if ev is not None:
                notify.bot_event(ev)
            return ev
        except Exception:
            log.exception("intrabar check failed for %s", self.symbol)
            return None

    def _wait(self, until: float, ticks: "queue.Queue | None") -> None:
        """Sleep until ``until`` (epoch seconds), handling the stream's prices meanwhile."""
        while (left := until - time.time()) > 0:
            until = min(until, candle_close(time.time(), self.timeframe) + 2)  # the clock may be set back (#508)
            if ticks is None:
                time.sleep(left)
                return
            try:
                tick = ticks.get(timeout=min(left, 1.0))
            except queue.Empty:
                continue
            self._on_tick(tick)

    def run(self, max_steps: int | None = None) -> None:
        """Evaluate once per candle close until interrupted (or ``max_steps`` reached)."""
        ticks, started = None, False
        if self.stream is not None and max_steps != 1:
            ticks = queue.Queue()
            self.stream.on_tick(ticks.put)
            if not self.stream.running:
                self.stream.start()
                started = True
        n = 0
        try:
            while max_steps is None or n < max_steps:
                again, failed, due = self.retry_pause > 0, False, candle_close(time.time(), self.timeframe) + 2
                try:
                    notify.bot_event(self.step())
                except Exception:
                    failed = True
                    log.exception("bot step failed for %s; %s", self.symbol, self.after_failure)
                    if not again:  # the tries in between are not news
                        notify.notify("error", f"Bot step failed: {self.symbol}", f"See the log; {self.after_failure}.")
                n += 1
                if max_steps is not None and n >= max_steps:
                    break
                self._wait(self.next_step(due, time.time(), failed), ticks)  # wake just after the next candle closes
        finally:
            if ticks is not None:
                self.stream.off_tick(ticks.put)
                if started:
                    self.stream.stop()


def _left(take_profits: list, taken: list[float]) -> list:
    """``take_profits`` without the ones at the prices in ``taken``. Those of a strategy that was changed meanwhile stay. A
    price counts as the same within 0.1 %, as a source may still correct its last candle a little."""
    left = list(take_profits)
    for price in taken:
        same = next((t for t in left if math.isclose(t[0], price, rel_tol=1e-3)), None)
        if same is not None:
            left.remove(same)
    return left


def exit_levels(algorithm, df: pd.DataFrame) -> dict | None:
    """The algorithm's intrabar exits for the next candle (a combo with ``fills="intrabar"``), else None."""
    inner = algorithm.__dict__.get("inner")  # a sized algorithm (#147): the combo inside, with its parameters
    try:
        if inner is not None and hasattr(inner, "exit_levels"):
            return inner.exit_levels(df, algorithm._inner_params(algorithm.values))
        if hasattr(type(algorithm), "exit_levels"):
            return algorithm.exit_levels(df)
    except Exception:
        log.exception("couldn't work out the intrabar exits")
    return None
