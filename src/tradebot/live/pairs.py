# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Live two-legged pairs trading (#117): long one asset and short the other at the same time.

Same rule as :func:`tradebot.backtest.pairs.pair_backtest` (:func:`~tradebot.backtest.pairs.next_side`), on
each *closed* candle. The stake is split by the hedge ratio at entry, ``stake / (1 + β)`` in leg A and
``stake · β / (1 + β)`` in leg B, and the amounts that really filled are kept until the exit. Dry-run is the
default.

The short leg is an ordinary SELL, so the broker needs margin or futures for it: pass the legs as the symbols
that broker can short (e.g. perpetual contracts ``BTC/USDT:USDT``). A spot account rejects the sale; the bot
then undoes the leg already placed and stops trading that step.

Remembering the open pair (#122). With a ``state_path`` (the CLI uses :func:`pair_state_path` for ``--live``)
the bot writes the pair (side, amount in each leg) to a JSON file, atomically, and picks it up after a restart.
Every trade is written ahead: the file records the trade as *pending* before the first order and after each
fill, and only a finished trade clears it. A restart that finds a pending trade (a crash mid-trade, or an undo
that failed) refuses to trade until someone has looked at the account and run ``tradebot bot pair-state``
with ``--keep`` or ``--forget``. One process per state file (#469): :class:`PairLock`. On start the saved pair is
also checked against the broker's positions
(:meth:`~tradebot.brokers.base.BaseBroker.leg_position`) where the broker can report them.

Fills: an order still open is polled (``get_order``) for ``fill_timeout`` seconds, then the rest is cancelled
and what filled counts. A partly filled first leg shrinks the second to keep the hedge; a partly filled close
leaves the rest open and the bot closes it at the next candle whatever the signal says. Anything whose outcome
the bot can't know (a timeout while placing an order, a failed undo, an order that can't be cancelled) halts
the bot with the pending trade kept in the file.

Every step with an open pair first reads the account (#495), before the candles, so a dead data source doesn't hide a
liquidation. A failed look is repeated for some seconds. A loss counts when two more looks show it too, some
seconds apart; what is left of the pair is then closed at once. A close, once decided, is
saved as ``intent`` before anything else, and tried until it is done, whatever the signal says: after a pause that doubles
from ``RETRY`` to ``RETRY_MAX`` seconds, and at every candle (#500). The same goes for an account that can't be read. These
tries look at the account and close; they never read a signal, so nothing is opened between two candles.

Two pairs with one contract: the exchange adds them up to one position. A pair isn't opened on a contract that another
saved pair of the account uses, or a live single-symbol bot (``bots run``, the app, ``bot run --live``). Pairs that already
share one are read as the account minus what the others have saved. What the account itself holds in a leg's direction is
always closed reduce-only. Only a leg that the others really offset gets an ordinary order, and only when their positions are
believable: a stopped bot's file may be stale, and the order would then open a position (:class:`Unsure`). A loss on such a
leg can't be assigned to one of them. In both cases nothing is sent, and the user is told.

Closing (#479): the account is read before the first order of a close. A leg that is gone or reversed (closed by hand,
liquidated) gets no order, a contract that shrank is closed as far as it is there, and the other leg is closed: alone it is no
pair. Closing orders on contracts are reduce-only. When the account can't be read, nothing is sent and the next candle
that says close tries again. A broker that can't report positions is trusted to hold the saved pair.

Fees taken in the coin (#478): the account then holds a little less than a spot leg bought. Closing it, or undoing it,
sells the free balance when that is at most ``FEE_TOLERANCE`` short. When more is missing, :class:`CloseRefused`: nothing
is sent for either leg, and the pair stays saved.

Kill switch: read before each step, as the single-symbol bots do. While it is on (and until the bot is restarted)
no pair is opened and an open one is left alone, both legs. It never splits a trade: one that already began is
finished, including the rest of a partly filled close.
"""

from __future__ import annotations

import dataclasses
import json
import logging
import math
import os
import re
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import pandas as pd

from tradebot import notify
from tradebot.analysis.pairs import kalman_pair, rolling_pair
from tradebot.analysis.reversion import check_filter, reversion
from tradebot.backtest.pairs import next_side
from tradebot.brokers.base import AccountUnclear, BaseBroker, OrderNotSent
from tradebot.core.models import Order, Side
from tradebot.core.timeframes import candle_close
from tradebot.journal import Journal
from tradebot.live.candles import check_candles, drop_forming
from tradebot.live.lock import FileLock, Locked
from tradebot.live.orders import FEE_TOLERANCE, refused, settle
from tradebot.live.risk import RiskEvent, RiskGuard, RiskLimits, check_stake
from tradebot.live.state import write_json_atomic

log = logging.getLogger(__name__)
STATE_VERSION = 1
EPS = 1e-12
RETRY, RETRY_MAX = 15.0, 900.0  #: seconds until an unfinished close or an unread account is tried again: first, at most
FULL = 1 - 1e-3  #: a fill this close to the order counts as complete (exchange rounding)


class PairStateError(RuntimeError):
    """The pair bot can't trust what it holds (state file unreadable, a trade interrupted, broker disagrees):
    it refuses to trade until the account has been checked."""


#: an exchange (or ccxt, before sending) saying that an order is too small: Binance's filters and -4164, KuCoin's minimum
_TOO_SMALL = re.compile(r"notional|lot_size|minimum|too small|smaller than|less than or equal to zero", re.I)


class AccountUnread(PairStateError):
    """The start can't compare the saved pair with the account, because the account can't be read now."""


class CloseRefused(RuntimeError):
    """The pair can't be closed now: coins of a leg are missing or locked in other orders, or another pair shares its
    contract and it's unclear whose position is gone. Nothing was sent; the bot tries again after a pause."""


class Unsure(CloseRefused):
    """The pair looks whole only if a position that another bot saved is real, and nobody can tell: that bot doesn't run,
    or the account contradicted it. A closing order could open a position, so none is sent."""


def pair_state_path(broker: str, legs: tuple[str, str], sandbox: bool = False) -> Path:
    """Where ``bot pair-run --live`` keeps the open pair: one file per broker (testnet apart) and pair, in
    ``$TRADEBOT_PAIR_STATE_DIR`` or the ``pair_bots`` folder of the OS config dir."""
    from tradebot.config import os_config_dir

    folder = os.environ.get("TRADEBOT_PAIR_STATE_DIR")
    return (Path(folder).expanduser() if folder else os_config_dir() / "pair_bots") / f"{pair_account(broker, sandbox)}_{_legs_name(legs)}"


def pair_account(broker: str, sandbox: bool = False) -> str:
    """The account a pair is traded on, as its state file and the file's name hold it."""
    return f"{_safe(broker)}{'-testnet' if sandbox else ''}"


def _account_of(path: Path, legs, saved: dict | None = None) -> str:
    """The account of a state file: what it says itself, else (older versions) what its name says; "" when unknown."""
    name = "_" + _legs_name(legs)
    return (saved or {}).get("account") or (path.name.removesuffix(name) if path.name.endswith(name) else "")


def _safe(s: str) -> str:
    return re.sub(r"[^A-Za-z0-9._-]+", "-", s).strip("-")


def _legs_name(legs: tuple[str, str]) -> str:
    return f"{_safe(legs[0])}_{_safe(legs[1])}.json"


def swapped_path(path: Path | str, legs: tuple[str, str]) -> Path | None:
    """The state file of the same pair with its legs the other way round (#496); None for a file that isn't named after
    the legs (:func:`pair_state_path`)."""
    path, name = Path(path), _legs_name(legs)
    if not path.name.endswith("_" + name) or legs[0] == legs[1]:
        return None
    return path.with_name(path.name.removesuffix(name) + _legs_name((legs[1], legs[0])))


class PairLock:
    """The right to trade a pair, for this process alone (#469): two bots on one pair would both open it. It locks a file
    next to the state (every write replaces the state file itself), and the one of the swapped legs as well (#496): always
    both, in the order of their names, so two starts at once can't block each other."""

    def __init__(self, path: Path | str, legs: tuple[str, str]):
        self._locks: list[FileLock] = []
        try:
            for p in sorted(p for p in (Path(path), swapped_path(path, legs)) if p):
                self._locks.append(FileLock(p.with_name(p.name + ".lock")))
        except Locked:
            self.release()
            raise PairStateError(f"another process is using this pair ({p}): a running pair bot, or `tradebot bot pair-state` "
                                 "waiting for an answer. Stop it first") from None
        except OSError as exc:
            self.release()
            raise PairStateError(f"can't make sure that no other process uses this pair ({p}): {exc}") from exc

    def release(self) -> None:
        while self._locks:
            self._locks.pop().release()


def check_swapped(path: Path | str, legs: tuple[str, str]) -> None:
    """Raises :class:`PairStateError` when the pair is saved with its legs the other way round and isn't flat (#496): a
    second pair on top of it would double or cancel its positions."""
    other = swapped_path(path, legs)
    s = read_pair_state(other) if other else None
    if s is None or s["legs"] != [legs[1], legs[0]] or not (s["side"] or s.get("pending")):
        return
    b, a = legs[1], legs[0]
    raise PairStateError(f"{a}:{b} is already saved as {b}:{a}, {'with an unfinished trade' if s.get('pending') else 'open'} "
                         f"({other}). Give the legs in that order to go on with it: `tradebot bot pair-run {b} {a}`. Or close "
                         f"both legs at the broker, then run `tradebot bot pair-state {b} {a}` with --forget. Use the same "
                         "--broker and --sandbox as before")


def saved_pairs(leg: str, account: str, folder: Path, own: Path | None = None, unreadable: list[Path] | None = None
                ) -> list[tuple[Path, dict]]:
    """The pairs saved in ``folder`` on ``account``, without the one in ``own``, that hold, or may hold, the contract ``leg``.
    A file that can't be read and has ``leg`` in its name raises :class:`CloseRefused`, or is added to ``unreadable``."""
    found = []
    for path in sorted(folder.glob("*.json")) if ":" in leg else ():  # coins add up
        if path == own:
            continue
        try:
            s = read_pair_state(path)
        except PairStateError as exc:
            if _safe(leg) in path.name and path.name.startswith(account + "_"):
                if unreadable is not None:
                    unreadable.append(path)
                    continue
                raise CloseRefused(f"another pair may use {leg} as well: {exc}") from exc
            continue
        if s and leg in s["legs"] and (s["side"] or s.get("pending")) and _account_of(path, s["legs"], s) == account:
            found.append((path, s))
    return found


def pair_positions(leg: str, pairs: list[tuple[Path, dict]], broker: BaseBroker) -> list[tuple[str, float, Path, bool]]:
    """``(name, signed coins, state file, whether it runs)`` in ``leg`` of each of the saved ``pairs``, with what filled of a
    trade they are in. Raises :class:`CloseRefused` while nobody knows that."""
    found = []
    for path, s in pairs:
        i = s["legs"].index(leg)
        unit = 1.0 if "unit" in s else broker.contract_size(leg)  # older versions saved contracts (#465)
        total = s["side"] * (1 if i == 0 else -1) * s["amounts"][i] * unit
        for o in (s.get("pending") or {}).get("orders", []):
            if o["symbol"] == leg:
                if o.get("filled") is None:
                    raise CloseRefused(f"the pair {':'.join(s['legs'])} trades {leg} too and has an order there whose outcome "
                                       f"is unknown ({path}): check it with `tradebot bot pair-state {' '.join(s['legs'])}`")
                total += o["filled"] if o["side"] == "buy" else -o["filled"]
        found.append((f"pair {':'.join(s['legs'])}", total, path, _locked(path)))
    return found


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _claim(holder: tuple) -> tuple[str, float]:
    """What identifies a saved position of another bot: its file and how much."""
    return str(holder[2]), round(holder[1], 9)


def _locked(path: Path) -> bool:
    """Whether a pair bot runs on the state file ``path``, in this process or another."""
    lock = path.with_name(path.name + ".lock")
    if Path(os.path.abspath(lock)) in FileLock._held:
        return True
    try:
        if lock.is_file():
            FileLock(lock).release()
        return False
    except Locked:
        return True
    except OSError:
        return False


def read_pair_state(path: Path | str) -> dict | None:
    """The saved state, ``None`` without a file; :class:`PairStateError` when it is unreadable or malformed."""
    path = Path(path)
    if not path.is_file():
        return None
    try:
        s = json.loads(path.read_text(encoding="utf-8"))
        if s.get("version") != STATE_VERSION:
            raise ValueError(f"unknown version {s.get('version')!r}")
        legs, amounts = [str(x) for x in s["legs"]], [float(x) for x in s["amounts"]]
        side = float(s["side"])
        if len(legs) != 2 or len(amounts) != 2 or side not in (-1.0, 0.0, 1.0) or min(amounts) < 0:
            raise ValueError("bad legs, side or amounts")
        if s.get("pending") is not None and not isinstance(s["pending"], dict):
            raise ValueError("bad pending trade")
        s["legs"], s["amounts"], s["side"], s["closing"] = legs, amounts, side, bool(s.get("closing"))
        return s
    except (OSError, ValueError, KeyError, TypeError) as exc:
        raise PairStateError(f"pair state file {path} is unreadable ({exc}); check the positions at the broker, "
                             "then fix the file or delete it") from exc


def describe_pending(s: dict) -> str:
    p = s["pending"]
    orders = "; ".join(
        f"{o['side']} {o['amount']:.8g} {o['symbol']} "
        + ("(may have been placed)" if o.get("filled") is None else f"(filled {o['filled']:.8g})")
        for o in p.get("orders", [])) or "none"
    problem = f": {p['problem']}" if p.get("problem") else ""
    return f"the trade '{p.get('action')}' started {p.get('started')} did not finish{problem}. Orders: {orders}"


@dataclass
class PairEvent:
    time: datetime
    pair: str
    z: float  #: NaN, like the prices, for a close that didn't need the candles (#495)
    beta: float
    action: str  #: "open long", "open short", "close" or "hold" (long = long A / short B)
    price_a: float
    price_b: float
    amount_a: float = 0.0
    amount_b: float = 0.0
    orders: list[Order] = field(default_factory=list)
    dry_run: bool = True
    note: str = ""
    #: chance that a trade opened now closes before the stop within the horizon (#223); NaN when not computed
    probability: float = float("nan")


@dataclass
class PairBot:
    broker: BaseBroker
    legs: tuple[str, str]
    timeframe: str = "1h"
    stake: float = 100.0  #: quote-currency value of both legs together per entry
    window: int = 60
    entry: float = 2.0
    exit: float = 0.5
    stop: float = 4.0
    method: str = "rolling"
    history: int = 500
    dry_run: bool = True
    on_event: Callable[[PairEvent], None] | None = None
    side: float = 0.0  #: +1 long A / short B, -1 the reverse, 0 flat
    amounts: tuple[float, float] = (0.0, 0.0)  #: what the open pair holds in each leg
    _unread: bool = field(default=False, init=False, repr=False)  #: the last look at the account failed
    _unsure: bool = field(default=False, init=False, repr=False)  #: the last look left open whose position is gone
    _netted: set[str] = field(default_factory=set, init=False, repr=False)  #: contracts where other bots offset this pair
    _refuted: set[tuple] = field(default_factory=set, init=False, repr=False)  #: saved positions the account contradicted
    _told: str = field(default="", init=False, repr=False)  #: the mismatch notified last, so it isn't said every candle
    events: list[PairEvent] = field(default_factory=list)
    state_path: Path | str | None = None  #: keep the open pair here across restarts (live only)
    fill_timeout: float = 30.0  #: seconds to wait for an open order before cancelling the rest
    poll_seconds: float = 1.0
    closing: bool = False  #: a close that didn't finish: the rest is closed after a pause
    intent: bool = False  #: a close was decided and isn't done: tried again until it is
    opened: str | None = None  #: when the open pair was opened (ISO time)
    halted: str = ""  #: why the bot stopped trading (an outcome it can't know); a restart needs a check
    journal: Journal | None = None  #: every order is stored here (#159)
    #: open only when the gap's chance to close before the stop within ``horizon`` candles is this high (#223); 0 = off
    min_probability: float = 0.0
    horizon: float = 30
    account: str = ""  #: :func:`pair_account`; default: from the name of the state file, else the broker without testnet

    def __post_init__(self):
        self.stake = check_stake(self.stake)
        if not 0 <= self.exit < self.entry < self.stop:
            raise ValueError("need 0 <= exit < entry < stop")
        self.min_probability, self.horizon = check_filter(self.min_probability, self.horizon)
        if self.method not in ("rolling", "kalman"):
            raise ValueError("method must be rolling or kalman")
        self.legs = (str(self.legs[0]), str(self.legs[1]))
        self.guard = RiskGuard(RiskLimits(), self.stake, self._risk_trigger)  # no limits: only the kill switch
        if self.state_path is not None:
            if self.dry_run:
                raise ValueError("the pair state is only kept for live trading")
            self.state_path = Path(self.state_path)
            self.account = self.account or _account_of(self.state_path, self.legs) or pair_account(self.broker.name)
            self.lock = PairLock(self.state_path, self.legs)  # before the state is read, until the process ends
            try:
                check_swapped(self.state_path, self.legs)
                self._resume()
                clash = self._clash() if not self.side else ""
                if clash:
                    raise PairStateError(f"{self.name}: {clash}")
            except BaseException:
                self.lock.release()
                raise

    def _risk_trigger(self, e: RiskEvent) -> None:
        notify.notify("risk", f"Risk guard: {self.name} {e.kind}", e.message)

    @property
    def name(self) -> str:
        return f"{self.legs[0]}:{self.legs[1]}"

    # --- state -------------------------------------------------------------------------------------------
    def _resume(self) -> None:
        s = read_pair_state(self.state_path)
        if s is None:
            return
        if s["legs"] != list(self.legs):
            raise PairStateError(f"{self.state_path} belongs to {s['legs'][0]}:{s['legs'][1]}, not {self.name}")
        if s.get("pending"):
            raise PairStateError(
                f"{self.name}: {describe_pending(s)}. Check the positions at the broker, then run "
                "`tradebot bot pair-state` with --keep (the saved pair is right) or --forget (these legs are flat)")
        self.side, self.amounts, self.closing = s["side"], tuple(s["amounts"]), s["closing"]
        self.opened, self.intent = s.get("opened"), bool(s.get("intent"))
        self._refuted = {(str(path), float(coins)) for path, coins in s.get("refuted") or []}
        if self.side and "unit" not in s and any(":" in leg for leg in self.legs):
            try:  # older versions booked what the exchange reported: contracts (#465)
                sizes = [self.broker.contract_size(leg) for leg in self.legs]
            except Exception as exc:
                raise PairStateError(f"{self.name}: an older version saved the pair in contracts, and how many coins that "
                                     f"is can't be told ({exc})") from exc
            self.amounts = (self.amounts[0] * sizes[0], self.amounts[1] * sizes[1])
        if self.side:
            log.info("%s: resumed the open pair %s (%.8g / %.8g) from %s", self.name,
                     "long" if self.side > 0 else "short", *self.amounts, self.state_path)

    def state(self, pending: dict | None = None) -> dict:
        return {"version": STATE_VERSION, "unit": "coins", "account": self.account, "legs": list(self.legs), "side": self.side, "amounts": list(self.amounts),
                "closing": self.closing, "intent": self.intent, "opened": self.opened, "refuted": sorted(map(list, self._refuted)), "updated": _now(), "pending": pending}

    def _save(self, pending: dict | None = None) -> None:
        if self.state_path is not None:
            write_json_atomic(self.state_path, self.state(pending))

    def _begin(self, action: str) -> dict:
        pending = {"action": action, "started": _now(), "orders": []}
        self._save(pending)  # written ahead: a crash from here on is seen at the next start
        return pending

    def _halt(self, pending: dict, problem: str) -> PairStateError:
        pending["problem"] = problem
        try:
            self._save(pending)
        except OSError as exc:
            log.critical("%s: can't write the pair state (%s)", self.name, exc)
        return PairStateError(f"{self.name}: {problem}")

    def expected(self) -> tuple[float, float]:
        """Signed amount the open pair should hold in each leg (0, 0 when flat)."""
        if not self.side:
            return 0.0, 0.0
        s = 1.0 if self.side > 0 else -1.0
        return s * self.amounts[0], -s * self.amounts[1]

    def _sharing(self, leg: str, unreadable: list[Path] | None = None) -> list[tuple[Path, dict]]:
        """:func:`saved_pairs` without this one."""
        if self.state_path is None:
            return []
        return saved_pairs(leg, self.account, self.state_path.parent, self.state_path, unreadable)

    def _bots(self, leg: str) -> list[tuple[str, float, Path, bool]]:
        """``(name, coins, state file, whether to believe it)`` of the live single-symbol bots of this account that hold, or
        may hold, the contract ``leg``. Believed is a bot that runs and whose position the account didn't contradict (#511).
        A file that can't be read is skipped: nothing tells which symbol it is about."""
        from tradebot.config import os_config_dir
        from tradebot.live.manager import STALE

        found = []
        if self.state_path is None or ":" not in leg:
            return found
        for folder in ("bots", "bot_run"):  # `bots run` and the app; `bot run --live`
            for path in sorted((os_config_dir() / folder).glob("*.json")):
                try:
                    s = json.loads(path.read_text(encoding="utf-8"))
                    if s["symbol"] != leg or s["mode"] != "live":
                        continue
                    coins = float(s.get("position") or 0)
                    if not (coins > 0 or s.get("pending")):
                        continue
                    runs = s.get("state") != "stopped" and time.time() - float(s.get("heartbeat") or 0) < STALE \
                        and s.get("found") is None
                    if s.get("broker") and pair_account(s["broker"], bool(s.get("sandbox"))) != self.account:
                        continue
                except (OSError, ValueError, KeyError, TypeError) as exc:
                    log.warning("%s: can't read the saved state of a bot, %s (%r)", self.name, path, exc)
                    continue
                unit = 1.0 if "unit" in s else self.broker.contract_size(leg)  # older versions saved contracts (#465)
                found.append((f"bot {s.get('name') or path.stem}", coins * unit, path, runs))
        return found

    def _clash(self) -> str:
        """Why no pair may be opened now: another one, or a bot, uses a contract of it. Empty when nothing is in the way."""
        try:
            for leg in self.legs:
                for path, s in self._sharing(leg):
                    return (f"the pair {':'.join(s['legs'])} on the same account already uses {leg} ({path}). The exchange adds "
                            "both up to one position, so neither could be checked or closed by itself. Close that pair first, "
                            "or trade another contract. If it is flat already, run `tradebot bot pair-state "
                            f"{' '.join(s['legs'])}` with --forget")
                for bot, _, path, _ in self._bots(leg):
                    return (f"the {bot} on the same account already holds {leg}, or has an order there ({path}). The exchange "
                            "adds both up to one position, so neither could be checked or closed by itself. Let that bot sell "
                            "first, or trade another contract")
        except CloseRefused as exc:
            return str(exc)
        return ""

    def _others(self, leg: str) -> list[tuple[str, float, Path, bool]]:
        """:func:`pair_positions` of the other pairs that have ``leg``. One whose file can't be read counts as 0 coins that nobody
        vouches for: it doesn't stop a close of what the account shows by itself, but a loss next to it stays unexplained."""
        unreadable: list[Path] = []
        return pair_positions(leg, self._sharing(leg, unreadable), self.broker) \
            + [(f"a pair whose state file can't be read, {path.name}", 0.0, path, False) for path in unreadable]

    def _pause(self, times: float = 5) -> None:
        if self.poll_seconds:
            time.sleep(times * self.poll_seconds)

    def _look(self, leg: str, want: float) -> float | None:
        """This pair's signed position in ``leg``, None when the broker never tells. Asks three times before it gives up.
        What a single-symbol bot has saved is counted only when ``want`` isn't there without it: such a bot can have started
        after the pair was opened. When the pair is whole only because positions of others offset it, these have to be
        believable, and the account has to hold exactly the sum of them all: two pairs that are 10 long and 16 short make -6.
        At 0 that sum was liquidated, and selling the 10 would open a short (:class:`Unsure`)."""
        sign = 1 if want > 0 else -1
        need, most = abs(want) * (1 - FEE_TOLERANCE), abs(want) * (1 + FEE_TOLERANCE)
        for last in (False, False, True):
            try:
                others, bots = self._others(leg), self._bots(leg) if want else []  # before the account: it has them then
                raw = self.broker.leg_position(leg)
                self._netted.discard(leg)
                if raw is None:
                    return None
                held = raw - sum(o[1] for o in others)
                if not want:
                    return held
                against = [o for o in others + bots if o[1] * sign < 0]
                if raw * sign >= need:  # there without any netting, so reduce-only works, and who claims to offset it is wrong
                    wrong = {_claim(o) for o in against if abs(o[1]) > 2 * FEE_TOLERANCE * abs(want)} - self._refuted
                    if wrong:
                        self._refuted |= wrong
                        self._save()  # also known after a restart
                    return sign * min(held * sign, raw * sign)
                used = others
                if not need <= held * sign <= most and bots:
                    held, used = held - sum(o[1] for o in bots), others + bots
                if held * sign >= need:
                    self._netted.add(leg)
                    self._believe(leg, want, raw, used, held * sign <= most)
                return held
            except Unsure:
                raise
            except Exception as exc:
                if last:
                    raise
                log.warning("%s: can't read the position in %s (%r); asking again", self.name, leg, exc)
            self._pause()

    def _believe(self, leg: str, want: float, raw: float, used: list[tuple], fits: bool) -> None:
        """Raises :class:`Unsure` unless the saved positions ``used`` explain why the account doesn't show this pair."""
        if not fits:
            names = ", ".join(f"{name} ({coins:+.8g}, {path})" for name, coins, path, _ in used)
            raise Unsure(
                f"{leg}: the account holds {raw:+.8g}. That doesn't add up with this pair ({want:+.8g}) and what else is saved for "
                f"this contract: {names}. Something was closed or liquidated, and it can't be told whose position is gone. "
                "Nothing is sent, because a close could open a position; the bot keeps looking. Stop these bots, close the "
                "positions by hand and run `tradebot bot pair-state` with --forget for each pair")
        doubtful = [o for o in used if not o[3] or _claim(o) in self._refuted]
        if doubtful:
            names = ", ".join(f"{name} ({path})" for name, _, path, _ in doubtful)
            raise Unsure(
                f"{leg}: the pair holds {want:+.8g}, the account {raw:+.8g}. That fits only if the saved position of {names} is "
                "real, and that can't be told: it doesn't run, or the account already showed otherwise. Nothing is sent, because "
                "a close could open a position; the bot keeps looking. Two ways out: compare that saved position with the "
                "account, correct it and start that bot; or stop this bot, close its legs by hand and run `tradebot bot "
                "pair-state` with --forget")

    def reconcile(self) -> list[str]:
        """Check the saved pair against the broker's positions. Raises :class:`PairStateError` when the
        account holds less than the pair (or the other direction); returns warnings that don't stop it."""
        if self.dry_run:
            return []
        problems, notes = [], []
        for leg, want in zip(self.legs, self.expected()):
            try:
                held = self._look(leg, want)
            except Unsure as exc:  # no reason to leave the pair alone: two pairs that share a contract start one by one
                notes.append(str(exc))
                continue
            except Exception as exc:
                why = str(exc) if isinstance(exc, (CloseRefused, AccountUnclear)) else "see the log"
                raise AccountUnread(f"{self.name}: can't read the position in {leg} ({why})") from exc
            if held is None:
                if want:
                    notes.append(f"{leg}: the broker can't report positions; trusting the saved pair")
            elif not want:
                if abs(held) > EPS:
                    notes.append(f"{leg}: the account holds {held:+.8g} although this bot has no open pair")
            elif held * want <= 0 or abs(held) < abs(want) * (1 - FEE_TOLERANCE):
                problems.append(f"{leg}: the saved pair holds {want:+.8g}, the account {held:+.8g}")
        for n in notes:
            log.warning("%s: %s", self.name, n)
        if problems:
            raise PairStateError(f"{self.name}: the account doesn't match the saved pair ({'; '.join(problems)}). "
                                 "Fix the positions or run `tradebot bot pair-state` with --forget")
        return notes

    # --- orders ------------------------------------------------------------------------------------------
    def _fill(self, order: Order, requested: float) -> float:
        """How much of ``order`` filled: waits for an open order, cancels the rest after ``fill_timeout``."""
        return settle(self.broker, order, requested, self.fill_timeout, self.poll_seconds)[1]

    def _journal(self, order: Order, note: str) -> None:
        if self.journal:
            try:
                mode = "paper" if getattr(self.broker, "simulated", False) else "live"
                self.journal.record_order(order, self.broker, mode=mode, bot=f"pair {self.name}", note=note)
            except Exception:  # a broken journal must never stop the bot
                log.exception("journal write failed for %s", order.symbol)

    def _place(self, symbol: str, side: Side, amount: float, pending: dict, note: str = "", closes: bool = False
               ) -> tuple[Order, float]:
        rec = {"symbol": symbol, "side": side.value, "amount": amount, "id": None, "filled": None}
        pending["orders"].append(rec)
        self._save(pending)
        try:
            order = (self.broker.reduce_order if closes else self.broker.place_order)(symbol, side, amount)
        except Exception as exc:
            if not refused(exc, self.broker):
                raise self._halt(pending, f"{side.value} {amount:.8g} {symbol} failed with {exc!r}; "
                                          "the order may have gone through") from exc
            rec["filled"], rec["error"] = 0.0, str(exc)
            self._save(pending)
            raise
        rec["id"] = order.id
        try:
            filled = self._fill(order, amount)
        except Exception as exc:
            self._journal(order, (note + " " if note else "") + "fill unknown")
            raise self._halt(pending, f"can't tell how much of order {order.id} ({side.value} {symbol}) filled: "
                                      f"{exc}") from exc
        rec["filled"] = filled
        if filled > 0:
            self._journal(dataclasses.replace(order, filled=filled), note)
        try:
            self._save(pending)
        except OSError as exc:
            raise self._halt(pending, f"can't write the pair state: {exc}") from exc
        return order, filled

    def _open(self, new: float, want: tuple[float, float], event: PairEvent) -> None:
        buy_leg = 0 if new > 0 else 1
        buy, sell = self.legs[buy_leg], self.legs[1 - buy_leg]
        prices = (event.price_a, event.price_b)  # both legs are checked before the first is bought: undoing it costs fees
        least = self.broker.check_order(buy, want[buy_leg], prices[buy_leg])
        self.broker.check_order(sell, want[1 - buy_leg] * min(1.0, least / want[buy_leg]), prices[1 - buy_leg])
        rest = [0.0, 0.0]  # what lies on the account against each leg: the order uses it up first
        for i, leg in enumerate(self.legs):
            on = (self._look(leg, 0.0) or 0.0) if ":" in leg else 0.0
            rest[i] = max(-on if i == buy_leg else on, 0.0)
            if rest[i] > want[i] * FEE_TOLERANCE and not self._unsellable(leg, rest[i], prices[i]):
                text = (f"not opened: the account already holds {on:+.8g} {leg}, against the direction of this pair, and the exchange "
                        "would offset both. Close it first, or trade another contract")
                self._tell(text)
                event.action, event.amount_a, event.amount_b, event.note = "hold", 0.0, 0.0, text
                return
        pending = self._begin(event.action)
        clash = self._clash()  # after writing this trade down, so of two bots that open at once at least one sees the other
        if clash:
            self._save()
            self._tell(f"not opened: {clash}")
            event.action, event.amount_a, event.amount_b, event.note = "hold", 0.0, 0.0, f"not opened: {clash}"
            return
        try:
            first, f1 = self._place(buy, Side.BUY, want[buy_leg], pending)
        except PairStateError:
            raise
        except Exception:
            self._save()  # rejected: nothing was bought, still flat
            raise
        event.orders.append(first)
        if f1 - rest[buy_leg] <= EPS:
            self._save()
            event.action, event.amount_a, event.amount_b = "hold", 0.0, 0.0
            event.note = f"buying {buy} didn't fill; nothing opened"
            return
        sell_amt = want[1 - buy_leg] * min(1.0, f1 / want[buy_leg])  # a partial first leg shrinks the second
        try:
            second, f2 = self._place(sell, Side.SELL, sell_amt, pending)
            event.orders.append(second)
            if f2 - rest[1 - buy_leg] <= EPS:
                raise RuntimeError(f"selling {sell} didn't fill")
        except PairStateError:
            raise
        except Exception as exc:
            log.error("%s: selling %s failed (%s), undoing the purchase of %.8g %s", self.name, sell, exc, f1, buy)
            try:
                sell_back = f1 - rest[buy_leg]
                try:
                    free = self._free(buy)
                    if free is not None and sell_back * (1 - FEE_TOLERANCE) <= free < sell_back:  # the fee was taken in the coin (#478)
                        sell_back = free
                except Exception as exc1:  # try the whole amount: the exchange refuses more than there is
                    log.warning("%s: can't read the balance of %s (%s)", self.name, buy, exc1)
                undo, fu = self._place(buy, Side.SELL, sell_back, pending, "undo", closes=True)
            except PairStateError:
                raise
            except Exception as exc2:
                raise self._halt(pending, f"selling {sell} failed ({exc}) and undoing the purchase failed too "
                                          f"({exc2}): the account holds {f1:.8g} {buy}") from exc2
            event.orders.append(undo)
            if fu <= 0 or self._unsold(undo, fu, sell_back) > 0:
                raise self._halt(pending, f"selling {sell} failed ({exc}) and the undo sold only {fu:.8g} of "
                                          f"{f1:.8g} {buy}: the account holds the rest") from exc
            self._save()  # back to flat
            raise
        fills = [0.0, 0.0]
        fills[buy_leg], fills[1 - buy_leg] = f1, f2
        if f1 < want[buy_leg] * FULL or f2 < sell_amt * FULL:
            event.note = "partly filled"
            if f2 < sell_amt * FULL:
                event.note += ": the legs are not in the hedge ratio"
        fills = [max(f - r, 0.0) for f, r in zip(fills, rest)]  # the position the account has now (#507)
        self.side, self.amounts, self.closing, self.opened = new, (fills[0], fills[1]), False, _now()
        event.amount_a, event.amount_b = fills
        self._save()

    def _there(self, leg: str, want: float) -> tuple[float | None, float]:
        """``(how much of ``want`` the account holds, its signed position)``; None when the broker can't tell. Less than
        the pair bought counts only when a second look a moment later shows it too: one wrong or empty answer must not
        close a healthy pair (#495)."""
        there, held = 0.0, 0.0
        for look in range(2):
            if look:
                self._pause()
            got = self._look(leg, want)
            if got is None:
                return None, 0.0
            now = max(got if want > 0 else -got, 0.0)
            if not look or now > there:
                there, held = now, got
            if there >= abs(want) * (1 - FEE_TOLERANCE):
                break
        return there, held

    def _compare(self) -> tuple[list[float], dict[str, str], str, Exception | None]:
        """What the account still holds of each leg, at most what the pair bought; which legs (or much of them) are gone;
        what is wrong with a leg shared with another pair; and why a leg couldn't be read."""
        left, lost, shared, unread = list(self.amounts), {}, "", None
        for i, (leg, want) in enumerate(zip(self.legs, self.expected())):
            if abs(want) <= EPS or (want < 0 and ":" not in leg):  # a balance of coins can't show a short
                continue
            try:
                there, held = self._there(leg, want)
                others = [o[0] for o in self._others(leg) + self._bots(leg)]
            except Exception as exc:
                unread = exc  # the other leg may still tell of a loss
                continue
            if there is None:
                continue
            if there <= (EPS if ":" in leg else left[i] * FEE_TOLERANCE):  # selling coins by hand may leave some dust
                there = 0.0
            elif ":" not in leg:  # part of the coins is missing: _sellable decides (#478)
                if there < left[i] * (1 - FEE_TOLERANCE):
                    self._tell(f"{leg}: the pair holds {want:+.8g}, the account only {held:+.8g}. They were sold or moved outside "
                               "this bot, which sends no order because of it. Check the account.")
                continue
            if there < left[i] * (1 - FEE_TOLERANCE):
                if others:
                    shared = (f"{leg}: this pair holds {want:+.8g}, but next to what else trades this contract "
                              f"({', '.join(others)}) the account has only {held:+.8g} for it. It "
                              "can't be told whose position is gone, so nothing is sent. Stop these bots, close the "
                              "positions by hand and run `tradebot bot pair-state` with --forget for each pair")
                    continue
                lost[leg] = f"{leg}: the pair holds {want:+.8g}, the account {held:+.8g}"
            left[i] = min(left[i], there)  # never more than there is, also when it is only a little less
        return left, lost, shared, unread

    def _still_held(self, act: bool = True) -> tuple[list[float], bool]:
        """What the account still holds of each leg, at most what the pair bought, and whether a leg (or much of it) is
        gone (#479). Such a loss is saved right here, before anything can fail: what is left is no pair, so it is closed
        whatever the signal says, also after a restart. Raises when the account can't be read. ``act`` False (kill
        switch): only notify."""
        left, lost, shared, unread = self._compare()
        if lost:  # the leg is about to be forgotten: look once more, after a longer pause
            self._pause(10)
            again = self._compare()
            if again[1].keys() != lost.keys():  # not confirmed
                raise again[3] or AccountUnclear(f"{self.name}: the account contradicts itself about the open pair")
            left, lost, shared, unread = again
        if lost and not act:
            self._tell(f"{'; '.join(lost.values())}. It was closed or liquidated outside this bot. The kill switch is on, so the rest "
                       "of the pair stays open without its hedge: close it by hand.")
            return list(self.amounts), False
        if lost:
            self._tell(f"{'; '.join(lost.values())}. It was closed or liquidated outside this bot, which now closes only what is left "
                       "of the pair.")
            self.amounts, self.closing = (left[0], left[1]), True
            self._save()
        if unread is not None:
            raise unread
        if shared:
            raise CloseRefused(shared)
        return left, bool(lost)

    def _tell(self, text: str) -> None:
        if text != self._told:
            self._told = text
            log.error("%s: %s", self.name, text)
            notify.notify("error", f"Pair bot: the account doesn't match {self.name}", text)

    def _free(self, leg: str) -> float | None:
        """The coins of a spot ``leg`` that can be sold; None for a contract, or when the broker doesn't say."""
        if ":" in leg:
            return None
        balance = self.broker.get_balance()
        held = balance.get(leg.split("/")[0])
        return held.free if held else 0.0 if balance else None  # brokers leave out what the account doesn't have

    def _sellable(self, leg: str, amount: float) -> float:
        """What to sell to close ``amount`` of a leg: less when its fee was taken in the coin (#478)."""
        if ":" in leg or self.broker.leg_position(leg) is None:  # its balance doesn't follow the orders either: trust the saved pair
            return amount
        free = self._free(leg)
        if free is None or free >= amount:
            return amount
        if free < amount * (1 - FEE_TOLERANCE):
            raise CloseRefused(f"the pair can't be closed: {amount:.8g} {leg} to sell, but only {free:.8g} are free. The rest "
                               "is locked in another order, or was sold or moved. Nothing was sent, the bot tries again "
                               "after a pause. Free the coins, or stop the bot, close the pair by hand and run "
                               "`tradebot bot pair-state` with --forget")
        return free

    def _unsold(self, order: Order, filled: float, sent: float) -> float:
        """What is left of a closing order for ``sent``. When all of it filled that the exchange's step size allows, the
        cut-off part doesn't count: no order can sell it (#478)."""
        if filled >= sent * FULL:
            return 0.0
        if order.amount > 0 and filled >= order.amount * FULL:
            if sent - filled > sent * FEE_TOLERANCE:
                text = (f"{sent - filled:.8g} {order.symbol} stay on the account: less than the exchange's smallest step. "
                        "The bot no longer counts them.")
                log.warning("%s: %s", self.name, text)
                notify.notify("error", f"Pair bot: a rest can't be sold ({self.name})", text)
            return 0.0
        return sent - filled

    def _unsellable(self, leg: str, amount: float, price: float) -> bool:
        """Whether the exchange's published limits allow no order for ``amount``. Sends nothing."""
        self.broker.contract_size(leg)  # so that a refusal below is about the amount
        try:
            self.broker.check_order(leg, amount, price)
        except Exception as exc:
            return refused(exc) and bool(_TOO_SMALL.search(str(exc)))
        return False

    def _too_small(self, leg: str, amount: float, exc: Exception) -> bool:
        """Whether ``exc`` refused the closing order for ``amount`` because the exchange takes no order that small (#507).
        It has to say so, and its published limits have to agree at the current price: a rest whose order failed for any
        other reason is still to be closed. The order itself is always tried first, as a reduce-only one may be smaller."""
        import ccxt

        kinds = (OrderNotSent, ccxt.InvalidOrder, ccxt.BadRequest)  # not InsufficientFunds: "below the minimum margin"
        if not isinstance(exc, kinds) or not refused(exc, self.broker) or not _TOO_SMALL.search(str(exc)):
            return False
        try:
            price = float(self.broker.get_ticker(leg).last)
            small = math.isfinite(price) and price > 0 and self._unsellable(leg, amount, price)
        except Exception as err:
            log.warning("%s: can't check the least order for %s (%r)", self.name, leg, err)
            return False
        if small:
            text = (f"{amount:.8g} {leg} (worth about {amount * price:.4g}) stay on the account: the exchange takes no order that "
                    "small. The bot no longer counts them and treats this leg as closed.")
            log.warning("%s: %s", self.name, text)
            notify.notify("error", f"Pair bot: a rest can't be closed ({self.name})", text)
        return small

    def _close(self, event: PairEvent) -> None:
        if not self.intent:  # saved first: whatever fails from here on, the next candle closes, also after a restart
            self.intent = True
            self._save()
        left, lost = self._still_held()  # before anything is sent
        reduce = [leg not in self._netted for leg in self.legs]  # a netted position can't be reduced (see _look)
        sell_leg = 0 if self.side > 0 else 1
        send = list(left)
        if left[sell_leg] > EPS:
            send[sell_leg] = self._sellable(self.legs[sell_leg], left[sell_leg])
        event.amount_a, event.amount_b = send
        if lost:
            event.note = "closed or liquidated outside the bot; only the rest is closed"
        buy_leg = 1 if self.side > 0 else 0  # long gap = long A / short B, so closing buys B back
        pending = self._begin("close")
        error, closed = None, False
        for leg, side in ((buy_leg, Side.BUY), (1 - buy_leg, Side.SELL)):
            if left[leg] <= EPS:
                continue
            try:
                order, f = self._place(self.legs[leg], side, send[leg], pending, closes=reduce[leg])
            except PairStateError:
                raise
            except Exception as exc:
                if self._too_small(self.legs[leg], send[leg], exc):
                    closed, left[leg] = True, 0.0
                    event.note = f"{send[leg]:.8g} {self.legs[leg]} left: too small for an order"
                    continue
                error = exc
                break  # the other leg stays open as well: still hedged when nothing was closed
            event.orders.append(order)
            if f > 0:
                closed = True
                left[leg] = self._unsold(order, f, send[leg])
        if max(left) <= EPS:
            self.side, self.amounts, self.closing, self.intent, self.opened = 0.0, (0.0, 0.0), False, False, None
        else:
            self.closing = self.closing or closed
            if self.closing:
                self.amounts = (left[0], left[1])
            event.note = (f"closed partly; {left[0]:.8g} {self.legs[0]} / {left[1]:.8g} {self.legs[1]} left, "
                          "closed after a pause") if self.closing else "close failed; tried again after a pause"
        self._save()
        if error is not None:
            log.error("%s: closing failed (%s); %s", self.name, error, event.note)
            raise error

    # --- loop --------------------------------------------------------------------------------------------
    def closed_closes(self) -> tuple[pd.Series, pd.Series]:
        """Close prices of both legs (the second in the first's currency), without the candle still forming."""
        a, b = self.broker.data.pair_legs(self.legs, self.timeframe, bars=self.history)
        for leg, df in zip(self.legs, (a, b)):
            check_candles(df, leg, self.timeframe)
        ca, cb = a["close"], b["close"]
        ca, cb = (drop_forming(c, self.legs, self.timeframe) for c in (ca, cb))  # a stock's day ends at 00:00 UTC (#483)
        both = pd.concat([ca, cb], axis=1, join="inner").dropna()
        check_candles(both, self.legs, self.timeframe)  # the newest candle both legs have
        return both.iloc[:, 0], both.iloc[:, 1]

    def _attend(self) -> PairEvent | None:
        """Look after an open pair without any candles, since a dead data source must not hide a lost leg (#495): check the
        account, and close when that is due. The event of a close, else None."""
        if self.halted:
            raise PairStateError(f"{self.name} halted: {self.halted}")
        self._unread = self._unsure = False
        if not self.side or self.dry_run:
            return None
        note, killed = "", self.guard.check()
        if not self.closing and (killed or not self.intent):
            try:
                self._still_held(act=killed is None)
            except CloseRefused as exc:
                self._tell(str(exc))
                self._unsure = True
            except Exception as exc:
                log.warning("%s: can't check the open pair against the account (%r)", self.name, exc)
                self._unread = True
            note = "closed or liquidated outside the bot; only the rest is closed"
        if not self.closing and (killed or not self.intent):  # the switch leaves a pair alone that no order has touched yet
            return None
        nan = float("nan")
        event = PairEvent(datetime.now(timezone.utc), self.name, nan, nan, "close", nan, nan, dry_run=False, note=note)
        self._or_halt(self._close, event)
        return self._done(event)

    @property
    def unfinished(self) -> bool:
        """Whether something can't wait for the next candle (#500): a close that isn't done, an account that wasn't read."""
        if not self.side or self.dry_run or self.halted:
            return False
        return self.closing or self._unread or self._unsure or (self.intent and self.guard.check() is None)

    def step(self) -> PairEvent:
        event = self._attend()
        if event is not None:
            return event
        ca, cb = self.closed_closes()
        if len(ca) < self.window + 2:
            raise ValueError(f"need at least {self.window + 2} common candles, got {len(ca)}")
        roll = kalman_pair(ca, cb) if self.method == "kalman" else rolling_pair(ca, cb, self.window)
        z, beta = float(roll.zscore.iloc[-1]), float(roll.beta.iloc[-1])
        pa, pb = float(ca.iloc[-1]), float(cb.iloc[-1])
        prob = float(reversion(roll.zscore, self.horizon, self.exit, self.stop, 2 * self.window)["probability"].iloc[-1])
        new = next_side(self.side, z, beta, self.entry, self.exit, self.stop, prob, self.min_probability)
        event = PairEvent(datetime.now(timezone.utc), self.name, z, beta, "hold", pa, pb, dry_run=self.dry_run,
                          probability=prob)
        if new == 0.0 == self.side and self.min_probability > 0 \
                and next_side(0.0, z, beta, self.entry, self.exit, self.stop) != 0.0:  # only the filter said no
            event.note = (f"not opened: the gap closes before the stop with {prob:.1%} chance in {self.horizon:g} "
                          f"candles, below {self.min_probability:.1%}" if prob == prob else
                          "not opened: the chance to close is unknown (the gap shows no reversion over the last "
                          f"{2 * self.window} candles, or there are fewer than {3 * self.window + 2})")
        killed = self.guard.check()  # a close that began before the switch was finished above: no leg is left alone
        if killed:
            event.note = f"halted: {killed.message}"
        elif new != self.side:
            if self.side != 0.0:  # close what is open: the reverse of the entry, same amounts
                event.action, (event.amount_a, event.amount_b) = "close", self.amounts
                if self.dry_run:
                    self.side, self.amounts = 0.0, (0.0, 0.0)
                else:
                    self._or_halt(self._close, event)
            else:
                want = (self.stake / (1 + beta) / pa, self.stake * beta / (1 + beta) / pb)
                event.action = "open long" if new > 0 else "open short"
                event.amount_a, event.amount_b = want
                if self.dry_run:
                    self.side, self.amounts = new, want
                else:
                    self._or_halt(self._open, new, want, event)
        if self._unread and event.action == "hold":  # a close has read it again by itself
            event.note = f"{event.note}; the account can't be read" if event.note else "the account can't be read"
            notify.notify("error", f"Pair bot: can't read the account ({self.name})",
                          "The open pair wasn't checked. See the log; the bot looks again after a pause.")
        return self._done(event)

    def _or_halt(self, trade: Callable, *args) -> None:
        try:
            trade(*args)
        except PairStateError as exc:
            self.halted = str(exc)
            log.critical("%s", exc)
            notify.notify("error", f"Pair bot halted: {self.name}", str(exc))
            raise

    def _done(self, event: PairEvent) -> PairEvent:
        self.events.append(event)
        log.info("%s %s z=%+.2f β=%.2f%s%s", self.name, event.action, event.z, event.beta, " (dry run)" if self.dry_run else "",
                 f" [{event.note}]" if event.note else "")
        if self.on_event:
            self.on_event(event)
        return event

    def run(self, max_steps: int | None = None) -> None:
        """Evaluate once per candle close until interrupted (or ``max_steps`` reached). A halt (an outcome the
        bot can't know) ends the loop with :class:`PairStateError`."""
        self._start(wait=max_steps is None)
        n = 0
        while max_steps is None or n < max_steps:
            failed = set()
            try:
                self.step()
            except PairStateError:
                raise
            except Exception as exc:
                log.exception("pair bot step failed for %s; retrying %s", self.name, self._when())
                self._step_failed(exc)
                failed = {type(exc)}
            n += 1
            if max_steps is not None and n >= max_steps:
                break
            now = time.time()
            due = candle_close(now, self.timeframe) + 2  # just after the next candle closes
            self._retry_until(due, failed)
            time.sleep(max(0.0, due - time.time()))

    def _when(self) -> str:
        return "after a pause" if self.unfinished else "next candle"

    def _step_failed(self, exc: Exception) -> None:
        if isinstance(exc, Unsure):  # lasts until somebody acts: said once, not at every candle
            self._tell(str(exc))
            return
        # other errors stay in the log: an exchange's may hold the signed address of the request
        notify.notify("error", f"Pair bot step failed: {self.name}", str(exc) if isinstance(exc, (CloseRefused, AccountUnclear))
                      else f"See the log; retrying {self._when()}.")

    def _retry_until(self, due: float, failed: set[type]) -> None:
        """Try what is :attr:`unfinished` again, in growing pauses, until it is done or the candle closes at ``due``. Each
        kind of failure is notified once per candle; ``failed`` are those already told."""
        pause = RETRY
        while self.unfinished and time.time() + pause < due:
            time.sleep(pause)
            pause = min(pause * 2, RETRY_MAX)
            try:
                self._attend()
            except PairStateError:  # the outcome of an order is unknown: nothing is sent a second time
                raise
            except Exception as exc:
                log.warning("%s: still not closed (%r); trying again", self.name, exc)
                if type(exc) not in failed:
                    failed.add(type(exc))
                    self._step_failed(exc)

    def _start(self, wait: bool) -> None:
        """:meth:`reconcile`, and a refusal is notified: after a restart nobody may be looking at the console, and a leg may
        be open. With ``wait`` an open pair whose account can't be read is not given up, but looked at again (#500)."""
        pause, told = RETRY, False
        while True:
            try:
                self.reconcile()
                return
            except AccountUnread as exc:
                if not (wait and self.side):
                    notify.notify("error", f"Pair bot not started: {self.name}", str(exc))
                    raise
                log.warning("%s; trying again in %g s", exc, pause)
                if not told:
                    told = True
                    notify.notify("error", f"Pair bot waits for the account: {self.name}",
                                  f"{exc}. The open pair isn't watched until it can be read; the bot keeps trying.")
            except PairStateError as exc:
                notify.notify("error", f"Pair bot not started: {self.name}", str(exc))
                raise
            time.sleep(pause)
            pause = min(pause * 2, RETRY_MAX)
