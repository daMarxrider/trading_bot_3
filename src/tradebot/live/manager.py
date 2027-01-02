# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Several bots at once (#157): bot definitions in ``bots.toml``, shared account limits, one scheduler.

The bot set lives in ``bots.toml`` next to ``config.toml`` (``$TRADEBOT_BOTS`` overrides the path), so it survives a
reboot: ``tradebot bots run`` starts every enabled bot again (run it from a systemd unit, a login item or cron's
``@reboot``). The file is hand-editable; ``tradebot bots add``/``remove`` and the app's Bots page rewrite it whole::

    [limits]                      # shared by the bots of one mode (live, paper, dry); 0 or missing: off
    max_total_exposure = 500      # quote value of all open positions together, after an entry
    max_open_positions = 3        # bots holding a position at the same time
    max_daily_loss = 50           # realised + open loss of them all in one UTC day: they halt until tomorrow
    close_on_halt = false         # also sell the open positions when that daily limit halts them

    [[bots]]
    name = "eth-trend"
    symbol = "ETH/USDT"
    algorithm = "sma_cross"
    broker = "binance"
    timeframe = "1h"
    stake = 50
    mode = "dry"                  # dry (nothing is sent), paper (the simulated account) or live (real orders)
    params = { fast = 10, slow = 30 }
    risk = { max_drawdown = 10 }  # the per-bot limits of `tradebot bot run`, see tradebot.live.risk

``live`` bots only run when the manager allows it (``tradebot bots run --live``); the desktop app never does.

Every running bot writes its state (position, P&L, the last events, a heartbeat) to ``bots/<name>.json`` in the config
folder after each step and once a minute, so a dashboard in another process can show it, a restarted bot resumes its
position. ``<name>.lock`` is locked while a process runs the bot, so no second one does; the lock ends with its process.
A ``<name>.stop`` file asks the process running the bot to stop it (``tradebot bots stop``).

One scheduler thread steps all bots, each just after its candle closes, so bots that share a broker (the paper account)
never trade at the same time. With a ``stream_factory`` it also hands them the prices in between (#475).
"""

from __future__ import annotations

import json
import logging
import math
import os
import queue
import re
import signal
import threading
import time
import tomllib
from collections import deque
from contextlib import contextmanager, suppress
from dataclasses import asdict, dataclass, field, fields, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Iterator

from tradebot import notify
from tradebot.config import config_path, os_config_dir
from tradebot.core.timeframes import candle_close, to_timedelta
from tradebot.live.bot import BotEvent, TradingBot
from tradebot.live.lock import FileLock, Locked
from tradebot.live.orders import FEE_TOLERANCE, in_words
from tradebot.live.risk import RiskEvent, RiskLimits, check_limit, check_stake, check_tradable
from tradebot.live.state import _replace, write_json_atomic

log = logging.getLogger(__name__)

MODES = ("dry", "paper", "live")
GROUPS = {"dry": "dry-run", "paper": "paper", "testnet": "testnet", "live": "live"}  #: bots measured together (#471)
HEARTBEAT = 60.0  #: seconds between state writes of an idle running bot
STALE = 3 * HEARTBEAT  #: a state file whose heartbeat is older than this belongs to no running process
EVENTS_KEPT = 30
ORDER_WAIT = 60.0  #: seconds a shutdown waits for the result of an order already sent


def bots_path() -> Path:
    return Path(os.environ["TRADEBOT_BOTS"]).expanduser() if os.environ.get("TRADEBOT_BOTS") \
        else config_path().with_name("bots.toml")


def state_dir() -> Path:
    return os_config_dir() / "bots"


def _slug(name: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]+", "_", name).strip("._") or "bot"


def _same_file(a: str, b: str) -> bool:
    """Whether two bots of these names keep their state in one file (#482); Windows and macOS ignore the case."""
    return _slug(a).casefold() == _slug(b).casefold()


# --- definitions -----------------------------------------------------------------------------------------
@dataclass
class BotSpec:
    """One bot of the set: what ``tradebot bot run`` takes on its command line."""

    name: str
    symbol: str
    algorithm: str
    broker: str = "binance"
    timeframe: str = "1h"
    stake: float = 100.0
    mode: str = "dry"  #: dry, paper or live
    params: dict[str, float] = field(default_factory=dict)
    members: list[str] | None = None
    entry: str | None = None
    exit: str | None = None
    fills: str | None = None
    sizing: str | None = None
    sandbox: bool = False  #: the exchange testnet (ccxt brokers)
    enabled: bool = True  #: started by ``tradebot bots run`` (and the app's Start all)
    risk: dict[str, float] = field(default_factory=dict)  #: :class:`RiskLimits` fields

    def __post_init__(self):
        self.name, self.symbol = str(self.name).strip(), str(self.symbol).strip()
        if not self.name:
            raise ValueError("a bot needs a name")
        if not self.symbol or not str(self.algorithm).strip():
            raise ValueError(f"bot {self.name!r} needs a symbol and an algorithm")
        if self.mode not in MODES:
            raise ValueError(f"bot {self.name!r}: mode must be one of {', '.join(MODES)}, not {self.mode!r}")
        try:
            check_tradable(self.symbol)
            self.stake = check_stake(self.stake)
        except ValueError as e:
            raise ValueError(f"bot {self.name!r}: {e}") from None
        try:
            to_timedelta(self.timeframe)
        except Exception:
            raise ValueError(f"bot {self.name!r}: unknown timeframe {self.timeframe!r}") from None
        # a share may be kept as percent text ("50%"); the algorithm reads it (build_algorithm checks every value)
        self.params = {str(k): v.strip() if isinstance(v, str) and v.strip().endswith("%") else float(v)
                       for k, v in (self.params or {}).items()}
        known = {f.name for f in fields(RiskLimits)}
        unknown = set(self.risk or {}) - known
        if unknown:
            raise ValueError(f"bot {self.name!r}: unknown risk limit(s) {', '.join(sorted(unknown))}")
        try:
            self.limits()
        except ValueError as e:
            raise ValueError(f"bot {self.name!r}: {e}") from None

    @property
    def broker_name(self) -> str:
        return "paper" if self.mode == "paper" else self.broker

    def limits(self) -> RiskLimits:
        """The per-bot limits; always an object, so the kill switch applies to every bot."""
        return RiskLimits(**(self.risk or {}))

    def build_algorithm(self):
        from tradebot.algorithms import build_algorithm
        from tradebot.algorithms.sizing import PREFIX, sized

        size = {k: v for k, v in self.params.items() if k.startswith(PREFIX)}
        algo = build_algorithm(self.algorithm, {k: v for k, v in self.params.items() if k not in size},
                               self.members, self.entry, self.exit, self.fills)
        return sized(algo, self.sizing, **size)

    def describe(self) -> str:
        args = " ".join(f"{k}={v:g}" for k, v in self.params.items())
        return f"{self.algorithm}{' ' + args if args else ''}"

    @classmethod
    def from_dict(cls, data: dict) -> BotSpec:
        known = {f.name for f in fields(cls)}
        unknown = set(data) - known
        if unknown:
            raise ValueError(f"bot {data.get('name', '?')!r}: unknown key(s) {', '.join(sorted(unknown))}")
        missing = [k for k in ("name", "symbol", "algorithm") if k not in data]
        if missing:
            raise ValueError(f"bot {data.get('name', '?')!r}: missing {', '.join(missing)}")
        return cls(**data)

    def to_dict(self) -> dict:
        out = {}
        defaults = BotSpec("x", "x", "x")
        for f in fields(self):
            value = getattr(self, f.name)
            if f.name in ("name", "symbol", "algorithm") or value != getattr(defaults, f.name):
                out[f.name] = value
        return out


@dataclass
class AccountLimits:
    """Limits the bots of one manager share, those of each mode among themselves; 0/None switches one off."""

    max_total_exposure: float | None = None  #: quote value of every open position together, after an entry
    max_open_positions: int = 0  #: bots holding a position at once
    max_daily_loss: float | None = None  #: realised + open loss of all bots in one UTC day
    close_on_halt: bool = False  #: sell the open positions when the daily loss halts the bots

    def __post_init__(self):
        self.max_total_exposure = check_limit("max_total_exposure", self.max_total_exposure) or None
        self.max_daily_loss = check_limit("max_daily_loss", self.max_daily_loss) or None
        positions = check_limit("max_open_positions", self.max_open_positions) or 0
        if positions != int(positions):
            raise ValueError(f"risk limit max_open_positions: {self.max_open_positions!r} must be a whole number")
        self.max_open_positions = int(positions)
        self.close_on_halt = bool(self.close_on_halt)

    def active(self) -> bool:
        return bool(self.max_total_exposure or self.max_open_positions or self.max_daily_loss)

    def unguarded(self) -> str:
        """What else a warning has to say while the bots' money can't be added up."""
        return ". Until that is solved, the shared daily loss halts nobody; only the bots' own limits do" if self.max_daily_loss else ""

    def money(self) -> list[str]:
        """The limits that are on and add up amounts of money."""
        return [k for k in ("max_total_exposure", "max_daily_loss") if getattr(self, k)]

    def describe(self) -> str:
        parts = []
        if self.max_total_exposure:
            parts.append(f"exposure ≤ {self.max_total_exposure:,.0f}")
        if self.max_open_positions:
            parts.append(f"≤ {self.max_open_positions} positions")
        if self.max_daily_loss:
            parts.append(f"daily loss ≤ {self.max_daily_loss:,.0f}")
        return " · ".join(parts) or "none"


@dataclass
class BotSet:
    bots: list[BotSpec] = field(default_factory=list)
    limits: AccountLimits = field(default_factory=AccountLimits)

    def get(self, name: str) -> BotSpec:
        for b in self.bots:
            if b.name == name:
                return b
        raise KeyError(f"no bot named {name!r}")

    def put(self, spec: BotSpec, old_name: str | None = None) -> None:
        """Add ``spec`` or replace the bot named ``old_name`` (default: its own name), keeping its place. A new name must
        have its own state file (#482); a bot that shares one already can still be edited."""
        key = old_name or spec.name
        names = [b.name for b in self.bots]
        if spec.name != key and spec.name in names:
            raise ValueError(f"there already is a bot named {spec.name!r}")
        if spec.name not in names:
            for other in names:
                if other != key and _same_file(other, spec.name):
                    raise ValueError(f"the name {spec.name!r} is too close to {other!r}: both bots would keep their state "
                                     f"in the file {_slug(spec.name)}.json. Use other letters or digits")
        for i, b in enumerate(self.bots):
            if b.name == key:
                self.bots[i] = spec
                return
        self.bots.append(spec)

    def sharing(self, name: str) -> list[str]:
        """The other bots whose state would be in the file of ``name`` (written by hand or by an older version)."""
        return [b.name for b in self.bots if b.name != name and _same_file(b.name, name)]

    def remove(self, name: str) -> None:
        self.get(name)
        self.bots = [b for b in self.bots if b.name != name]


def load_bots(path: Path | None = None) -> BotSet:
    """The bot set from ``bots.toml``; a missing file is an empty set. Raises ValueError on a broken file. Names that lead
    to one state file are loaded, so they can be changed and the other bots run; :meth:`BotManager.start` refuses them."""
    path = path or bots_path()
    if not path.is_file():
        return BotSet()
    try:
        data = tomllib.loads(path.read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as exc:
        raise ValueError(f"can't read {path}: {exc}") from None
    limits = data.get("limits", {})
    unknown = set(limits) - {f.name for f in fields(AccountLimits)}
    if unknown:
        raise ValueError(f"{path}: unknown limit(s) {', '.join(sorted(unknown))}")
    try:
        bots = [BotSpec.from_dict(b) for b in data.get("bots", [])]
        account = AccountLimits(**limits)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"{path}: {exc}") from None
    names = [b.name for b in bots]
    dup = {n for n in names if names.count(n) > 1}
    if dup:
        raise ValueError(f"{path}: more than one bot named {', '.join(sorted(dup))}")
    return BotSet(bots, account)


def _toml(value) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return f"{value:g}" if isinstance(value, float) and value == int(value) and abs(value) < 1e15 else repr(value)
    if isinstance(value, str):
        return json.dumps(value, ensure_ascii=False)  # a JSON string is a valid TOML basic string
    if isinstance(value, list):
        return "[" + ", ".join(_toml(v) for v in value) + "]"
    if isinstance(value, dict):
        key = lambda k: k if re.fullmatch(r"[A-Za-z0-9_-]+", k) else json.dumps(k)  # noqa: E731
        return "{ " + ", ".join(f"{key(k)} = {_toml(v)}" for k, v in value.items()) + " }"
    raise TypeError(f"can't write {value!r} to TOML")


def save_bots(bots: BotSet, path: Path | None = None) -> Path:
    """Write the whole set (atomically); comments in a hand-edited file are not kept."""
    path = path or bots_path()
    lines = ["# tradebot bots (#157): `tradebot bots run` starts the enabled ones; see docs/bots.md", ""]
    limits = {k: v for k, v in asdict(bots.limits).items() if v}
    lines += ["[limits]", *(f"{k} = {_toml(v)}" for k, v in limits.items()), ""]
    for b in bots.bots:
        lines.append("[[bots]]")
        lines += [f"{k} = {_toml(v)}" for k, v in b.to_dict().items() if v is not None]
        lines.append("")
    text = "\n".join(lines)
    tomllib.loads(text)  # never write a file that can't be read back
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    tmp.replace(path)
    return path


# --- shared limits ---------------------------------------------------------------------------------------
@dataclass
class _Today:
    """What one running bot adds to the day's shared profit."""

    bot: TradingBot
    carried: float = 0.0  #: made earlier today, before this start of the bot
    start: float | None = None  #: its P&L where today's counting begins; None until its first price of the day
    last: float = 0.0  #: its last P&L that was a number

    def result(self) -> float:
        now = sum(pnl(self.bot))
        if math.isfinite(now):
            self.last = now
        return self.carried + (self.last - self.start if self.start is not None else 0.0)


class AccountGuard:
    """The :class:`AccountLimits` over the bots ``bots()`` returns (TradingBot objects). The manager has one guard for
    each of its :data:`GROUPS`, so that made-up profits never hide real losses (#471); ``group`` names it.

    The day's profit is the sum of what each bot made since 00:00 UTC. A bot that joins brings only what it made
    earlier today (never its older profit), one that leaves leaves its result of the day behind, so neither changes
    the total. The manager calls :meth:`join` and :meth:`leave`; a bot it didn't announce joins at its first check.

    While :attr:`blocked` says why the bots' money can't be added up, nobody enters and the sum halts nobody, so what is
    held keeps its exits (#472)."""

    def __init__(self, limits: AccountLimits, bots: Callable[[], list[TradingBot]],
                 clock: Callable[[], float] = time.time, group: str = "",
                 unchecked: Callable[[], list[tuple[str, float]]] = list, before_entry: Callable[[TradingBot], str] = lambda bot: ""):
        self.limits, self._bots, self._clock = limits, bots, clock
        self._unchecked = unchecked  # (name, value) of the bots that don't run and have an order of unknown outcome
        self._before_entry = before_entry  # brings ``blocked`` up to date; why this bot may not enter, or ""
        self.blocked = ""  #: set by the manager; checks read it on every price, so they only look at this
        self._all = f"all {GROUPS[group]} bots" if group else "all bots"
        self._lock = threading.RLock()  # bots start and stop in the GUI thread, and check in the scheduler's
        self._day = None
        self._running: dict[int, _Today] = {}  # by id(bot)
        self._left: dict[str, float] = {}  # today's result of the bots that don't run now, by name
        self.halted: str | None = None

    @property
    def close_on_halt(self) -> bool:
        return self.limits.close_on_halt

    def update(self, limits: AccountLimits, blocked: str) -> None:
        """Both at once: a check in between could halt on a sum of different currencies."""
        with self._lock:
            if blocked and not self.blocked:
                log.warning("account guard: no entries: %s%s", blocked, limits.unguarded())
            self.limits, self.blocked = limits, blocked

    def _now(self) -> datetime:
        return datetime.fromtimestamp(self._clock(), timezone.utc)

    def _roll(self, now: datetime) -> None:
        if self._day == now.date():
            return
        self._day, self.halted, self._left = now.date(), None, {}  # a new day, a new allowance
        for t in self._running.values():
            start = sum(pnl(t.bot))
            t.carried, t.start = 0.0, start if math.isfinite(start) else None  # a bad price: from its next valid one

    def restore(self, results: dict[str, float]) -> None:
        """Results of today from the state files, so a restart of the app doesn't reset the limit."""
        with self._lock:
            self._roll(self._now())
            self._left.update(results)

    def join(self, name: str, bot: TradingBot, resumed_today: bool = False) -> None:
        """``resumed_today``: the bot's last price is from today, so moves since then count. Otherwise counting
        starts at its first new price: what an older position did before today is not today's loss."""
        with self._lock:
            self._roll(self._now())
            start = sum(pnl(bot))
            known = resumed_today and math.isfinite(start)
            self._running[id(bot)] = _Today(bot, self._left.pop(name, 0.0), start if known else None)

    def leave(self, name: str, bot: TradingBot) -> None:
        with self._lock:
            t = self._running.pop(id(bot), None)
            if t is not None:
                self._left[name] = t.result()

    def rename(self, old: str, new: str) -> None:
        with self._lock:
            if old in self._left:
                self._left[new] = self._left.pop(old)

    def left(self, name: str) -> float:
        """What ``name`` made today in this group, when it doesn't run in it now."""
        with self._lock:
            self._roll(self._now())
            return self._left.get(name, 0.0)

    def today(self, bot: TradingBot) -> tuple[str, float]:
        """The day (ISO date) and what ``bot`` made in it, for its state file."""
        with self._lock:
            t = self._running.get(id(bot))
            return (self._day.isoformat() if self._day else ""), t.result() if t else 0.0

    def check(self, bot: TradingBot | None = None, now: datetime | None = None) -> str | None:
        """The shared halt message, or None while the bots may trade."""
        with self._lock:
            for b in self._bots():
                self._running.setdefault(id(b), _Today(b))
            self._roll(now or self._now())
            bad = False
            for t in self._running.values():
                value = sum(pnl(t.bot))
                if not math.isfinite(value):
                    bad = True
                elif t.start is None and (bot is None or t.bot is bot):  # the checking bot has just got its price
                    t.start = value
            if bad:  # no trading, and the day's starting points stay valid
                return "the bots' profit is not a number (bad price data); no trading until prices are valid again"
            lost = -(sum(self._left.values()) + sum(t.result() for t in self._running.values()))
            lim = self.limits.max_daily_loss
            new = self.halted is None and not self.blocked and bool(lim) and lost >= lim
            if new:
                self.halted = f"{self._all} lost {lost:.2f} today (shared limit {lim:g})"
            halted = self.halted
        if new:
            log.warning("account guard: %s", halted)
            notify.notify("risk", f"Risk guard: {self._all}", halted)
        return halted

    def check_entry(self, bot: TradingBot, value: float) -> str | None:
        """Why ``bot`` may not buy for ``value`` now, or None. An order of unknown outcome counts at its worst: a buy as
        filled, a sale as not (#484)."""
        reason = self._before_entry(bot)
        if reason or self.blocked:
            return reason or self.blocked
        running = [b for b in self._bots() if b is not bot and (b.holding > 0 or b.pending)]
        saved = self._unchecked()  # after the running ones: a bot that stops in between counts twice rather than never
        lim, count = self.limits, len(running) + len(saved)
        orders = [b.symbol for b in running if b.pending] + [name for name, _ in saved]
        note = f", counting the unchecked orders of {', '.join(orders)}" if orders else ""
        if lim.max_open_positions and count >= lim.max_open_positions:
            return f"{count} bots already hold a position (shared limit {lim.max_open_positions}{note})"
        if not lim.max_total_exposure:
            return None
        unknown = [name for name, worth in saved if not math.isfinite(worth)]
        if unknown:
            return (f"nobody knows how much the unchecked order of {', '.join(unknown)} is worth, which the shared limit "
                    f"{lim.max_total_exposure:g} has to count; check the account and tell the bot what it holds")
        exposure = sum((b.holding + (b.pending_buy if b.pending else 0.0)) * (b.last_price or b.entry_price) for b in running) \
            + sum(worth for _, worth in saved)
        if not exposure + value <= lim.max_total_exposure:  # also when a price is NaN
            return f"{self._all}' exposure {exposure + value:.2f} above the shared limit {lim.max_total_exposure:g}{note}"
        return None


def pnl(bot: TradingBot) -> tuple[float, float]:
    """``(realised, open)`` profit of one bot in the quote currency."""
    open_ = bot.holding * (bot.last_price - bot.entry_price) if bot.holding > 0 and bot.last_price else 0.0
    return bot.realized, open_


# --- running -----------------------------------------------------------------------------------------------
@dataclass
class BotStatus:
    """One row of the dashboard."""

    name: str
    symbol: str
    strategy: str
    timeframe: str
    mode: str
    state: str  #: stopped, running, halted, error or elsewhere (run by another process)
    position: float = 0.0
    entry: float = 0.0
    last: float = 0.0
    open_pnl: float = 0.0
    realized: float = 0.0
    last_event: str = ""
    last_time: str = ""
    next_check: str = ""
    error: str = ""
    enabled: bool = True
    events: list[dict] = field(default_factory=list)

    @property
    def pnl(self) -> float:
        return self.realized + self.open_pnl

    @property
    def exposure(self) -> float:
        return self.position * (self.last or self.entry)


def event_dict(e: BotEvent) -> dict:
    return {"time": e.time.isoformat(timespec="seconds"), "symbol": e.symbol, "action": e.action,
            "target": round(e.target, 4), "price": e.price, "amount": e.amount, "note": e.note,
            "order": e.order.id if e.order else ""}


def event_text(e: dict) -> str:
    if e["action"] == "hold":
        return e["note"] or f"hold at {e['price']:.6g}"
    text = f"{e['action']} {e['amount']:.6g} at {e['price']:.6g}"
    return f"{text} · {e['note']}" if e.get("note") else text


class _Runner:
    def __init__(self, spec: BotSpec):
        self.spec = spec
        self.started = spec  #: what ``bot`` was started with (``spec`` may be edited while it finishes a step)
        self.bot: TradingBot | None = None
        self.next_due = 0.0
        self.last_beat = 0.0
        self.error = ""
        self.events: deque[dict] = deque(maxlen=EVENTS_KEPT)
        self.stepping = False
        self.lock: FileLock | None = None  #: held while ``bot`` runs, so no other process runs it
        self.ordered = False  #: the state was saved with an order on its way; its outcome has to follow
        self.ticks: queue.Queue | None = None  #: the prices of the bot's stream, not handled yet
        self.streaming: tuple | None = None  #: which of the manager's streams it follows
        self.watched = False  #: the scheduler has seen to its stream
        self.stopping = False  #: stopped in the middle of a step: the scheduler's thread finishes and saves it

    @property
    def running(self) -> bool:
        return self.bot is not None and not self.stopping


def _account(spec: BotSpec) -> tuple[str, bool]:
    """Where a bot's position is: the broker and whether it is the testnet (there is one paper account)."""
    return spec.broker_name, spec.sandbox and spec.mode != "paper"


def _group(mode: str | None, sandbox) -> str | None:
    """Which bots share their limits: those of one mode, and testnet money is no real money either (#471)."""
    return "testnet" if mode == "live" and sandbox else mode


def _currency(symbol: str) -> str:
    """What the amounts of a bot on ``symbol`` are in, US dollar stablecoins as USD (#472); "" when nobody knows yet. A
    stock's is taken from Yahoo's way of writing it, or from the cache: a start doesn't wait for the network."""
    from tradebot.data.currency import quote_currency
    from tradebot.isin import EUR_SUFFIXES
    from tradebot.symbols import kept_currency

    symbol = symbol.strip().upper()
    if "/" in symbol:
        return quote_currency(symbol)[0]
    if known := kept_currency(symbol, lambda _: ""):
        return known  # as it is: amounts in pence (GBp) don't add up with pounds
    if symbol.endswith(EUR_SUFFIXES):
        return "EUR"
    return "USD" if re.fullmatch(r"[A-Z]{1,5}(-[A-Z]{1,2})?", symbol) else ""  # no suffix: listed in the US


def _currencies(bots: Iterable[tuple[str, str]]) -> dict[str, list[str]]:
    """Currency -> the bots that trade in it, of ``(name, symbol)``. A symbol whose currency isn't known stands for
    itself, as it may be any."""
    out: dict[str, list[str]] = {}
    for name, symbol in bots:
        names = out.setdefault(_currency(symbol) or f"{symbol}: currency not known", [])
        if name not in names:
            names.append(name)
    return out


def _same_account(saved: dict, spec: BotSpec) -> bool | None:
    """Whether a state file belongs to what ``spec`` trades now; None: a live one written before the broker was saved."""
    if saved.get("mode") != spec.mode or saved.get("symbol") != spec.symbol:
        return False
    if "broker" not in saved or "sandbox" not in saved:
        return None if spec.mode == "live" else True  # dry and paper positions are never real coins
    return (saved["broker"], saved["sandbox"]) == _account(spec)


class _RunsElsewhere(ValueError):
    """Another process runs the bot, so nothing is wrong with it."""


class BotManager:
    """Runs a :class:`BotSet`: start/stop single bots, one scheduler loop, the dashboard's snapshot.

    ``broker_factory(name, sandbox)`` builds brokers (default :func:`tradebot.brokers.create_broker`); one instance
    per name is shared by the bots, so the paper account is loaded once. ``allow_live``: live-mode bots may start.
    ``stream_factory(spec, broker)`` gives a bot a price stream (or None), so it also acts inside the candle
    (:func:`price_stream`). Bots on the same account, symbol and timeframe share one. The scheduler opens them and a
    thread of their own closes them, as both may take seconds and the app starts and stops bots in its GUI thread.
    ``on_risk`` hears every risk trigger; ``check_command``: what the user runs after an order of unknown outcome.

    ``tradebot bot run --live`` is a set of one bot with its own ``state_path`` (:func:`single_bot`, #480).
    """

    def __init__(self, bots: BotSet, broker_factory: Callable | None = None, allow_live: bool = False,
                 state_path: Path | None = None, journal_factory: Callable | None = None,
                 clock: Callable[[], float] = time.time, on_event: Callable[[str, BotEvent], None] | None = None,
                 stream_factory: Callable | None = None, on_risk: Callable[[RiskEvent], None] | None = None,
                 check_command: str = "tradebot bots checked {name}"):
        self.bots, self.allow_live = bots, allow_live
        self._broker_factory = broker_factory or _default_broker
        self._journal_factory = journal_factory
        self.state_dir = state_path or state_dir()
        self.clock, self.on_event = clock, on_event
        self._stream_factory, self.on_risk, self.check_command = stream_factory, on_risk, check_command
        self._brokers: dict = {}
        self._streams: dict[tuple, list] = {}  # (account, symbol, timeframe) -> [stream, how many bots follow it]
        self._closing: list[threading.Thread] = []  # streams on their way out
        self._lock = threading.RLock()
        self._runners: dict[str, _Runner] = {b.name: _Runner(b) for b in bots.bots}
        self._leaving: list[_Runner] = []  # removed from the set while still finishing a step
        self.guards = {g: AccountGuard(bots.limits, lambda g=g: self._bots_of(g), lambda: self.clock(), g,
                                       lambda g=g: self._unchecked_orders(g), lambda b, g=g: self._before_entry(g, b))
                       for g in GROUPS}
        self._refreshed = 0.0  # when the guards' ``blocked`` was last worked out
        self._contracts: dict[str, dict] = {}  # states whose result of today isn't in the guards yet: it is in contracts
        for s in self._states():
            if not self._runs_elsewhere(s):  # a bot removed since then still counts
                self._restore(s["name"], s)
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()

    def _all(self) -> list[_Runner]:
        return [*self._runners.values(), *self._leaving]

    def _bots_of(self, group: str) -> list[TradingBot]:
        return [b for r in self._all() if (b := r.bot) and _group(r.started.mode, r.started.sandbox) == group]

    def _blocked(self, group: str, *starting: BotSpec) -> str:
        """Why the shared limits can't add up the money of ``group``, "" when they can: its enabled, running and
        ``starting`` bots, its unchecked orders and today's results are in different currencies (#472), or a result is
        in contracts of unknown size (#492). Reads the state files, see :meth:`_refresh`."""
        limits = self.bots.limits.money()
        if not limits:
            return ""
        try:
            bots = (*starting, *(b for b in self.bots.bots if b.enabled), *(r.started for r in self._all() if r.bot))
            found = [(b.name, b.symbol) for b in bots if _group(b.mode, b.sandbox) == group]
            found += [(s["name"], str(s.get("symbol"))) for s in self._states() if self._counts_in(s, group)]
            mixed = _currencies(found)
        except Exception as exc:  # not known is not the same as one currency
            log.exception("can't tell the currencies of the %s bots", GROUPS[group])
            return f"the currencies of the {GROUPS[group]} bots can't be told ({in_words(exc)})"
        if len(mixed) > 1:
            listed = "; ".join(f"{currency} ({', '.join(names)})" for currency, names in mixed.items())
            return (f"the {GROUPS[group]} bots trade in different currencies ({listed}), which the shared limits "
                    f"{' and '.join(limits)} can't add up. Use one quote currency per mode, disable the other bots (today's "
                    "results count until midnight UTC), or switch these limits off; max_open_positions works with any currency")
        for name, saved in self._contracts.items() if self.bots.limits.max_daily_loss else ():
            if self._is_today(saved) and _group(saved["mode"], saved.get("sandbox")) == group:
                return (f"an older version saved today's result of {name} in contracts, and how much money that is can't be "
                        f"told ({saved.get('why', 'not looked up yet')}), so the shared daily limit can't count it. Start "
                        f"{name} first, or wait until midnight UTC")
        return ""

    def _counts_in(self, s: dict, group: str) -> bool:
        """Whether a saved state has money in the sums of ``group``: an unchecked order, or a result of today."""
        today = self._is_today(s) and (not self._runs_elsewhere(s) or self.guards[group].left(s["name"]))
        if _group(s.get("mode"), s.get("sandbox")) == group:
            return bool(s.get("pending") or today and _day_pnl(s))
        others = s.get("day_others")
        return bool(today and isinstance(others, dict) and _finite(others.get(group)))

    def _refresh(self) -> None:
        """Work out again whether the guards can add up their bots' money: at every start, stop and reload, before an
        entry, and once a minute for what changes without them (a new day, `bots checked`, another process). Running bots
        that lose their entries or the shared daily limit by it are worth one notification."""
        with self._lock:
            self._refreshed = self.clock()
            limits = self.bots.limits
            for group, guard in self.guards.items():
                blocked, before = self._blocked(group), guard.limits
                new = blocked and (not guard.blocked or limits.max_daily_loss and not before.max_daily_loss)
                guard.update(limits, blocked)
                if new and self._bots_of(group):
                    notify.notify("risk", f"No entries: {GROUPS[group]} bots", f"They only sell: {blocked}{limits.unguarded()}")

    def _before_entry(self, group: str, bot: TradingBot) -> str:
        with self._lock:
            self._convert_results(group)
            self._refresh()
            for spec in [r.started for r in self._all() if r.bot is bot]:
                for name, holds in self._on_the_same_coin(spec):
                    if holds:  # it started although this bot ran already, to sell
                        return f"{name} holds {spec.symbol.split('/')[0]} on the same {_place_name(*_account(spec))} account"
                if pair := _pair_on(spec):
                    return f"{pair} (on the same {_place_name(*_account(spec))} account)"
        return ""

    def _guard(self, spec: BotSpec) -> AccountGuard:
        return self.guards[_group(spec.mode, spec.sandbox)]

    # -- the set ------------------------------------------------------------------------------------------
    def reload(self, bots: BotSet) -> None:
        """A changed set (edited in the app): running bots keep running unless removed or redefined."""
        with self._lock:
            new = {}
            for spec in bots.bots:
                r = self._runners.get(spec.name)
                if r is not None and r.running and r.spec != spec:
                    self.stop(spec.name)
                r = r or _Runner(spec)
                r.spec = spec
                new[spec.name] = r
            for name in set(self._runners) - set(new):
                self.stop(name)
                if self._runners[name].stopping:
                    self._leaving.append(self._runners[name])
            self._runners = new
            self.bots = bots
            self._refresh()

    def names(self) -> list[str]:
        return list(self._runners)

    def is_running(self, name: str) -> bool:
        return self._runners[name].running

    # -- start / stop ------------------------------------------------------------------------------------
    def start(self, name: str) -> None:
        """Start one bot; raises ValueError (with the reason) when it may not or can't."""
        with self._lock:
            try:
                self._start(name)
                with suppress(OSError):
                    self._told_path(name).unlink()
            except BaseException as exc:
                r = self._runners.get(name)
                if r is not None and r.bot is None:
                    self._unlock(r)
                if isinstance(exc, Exception):
                    self._tell_not_started(name, exc)
                raise
            finally:
                self._refresh()

    def _tell_not_started(self, name: str, exc: Exception) -> None:
        """A live bot that doesn't start leaves its position without an exit, and nobody reads the terminal of a service
        (#504). Not for the app, which never runs live bots, nor when the bot runs after all."""
        r = self._runners.get(name)
        if r is None or r.spec.mode != "live" or not self.allow_live or isinstance(exc, _RunsElsewhere) \
                or any(o.bot and _same_file(o.started.name, name) for o in self._all()):
            return
        path, saved = self.state_path(name), self._read_state(name)
        if saved and not self._owns(name, saved):
            return
        try:
            unknown = not saved or not math.isfinite(float(saved.get("position") or 0))
        except (TypeError, ValueError):
            unknown = True
        if unknown:
            if not path.exists() and not any(path.parent.glob(f"{path.name}.damaged*")):
                return  # it never ran
            what = "may hold a position"
        elif _holds(saved):
            held = f"holds {float(saved['position']):g} {saved.get('symbol')} on " \
                   f"{_place_name(saved.get('broker') or 'an unknown broker', saved.get('sandbox'))}" if saved.get("position") else ""
            what = " and ".join(t for t in (held, "has an unchecked order" if saved.get("pending") else "") if t)
        else:
            return
        log.error("bot %s %s and doesn't start: %s", name, what, exc)
        reason = in_words(exc).removeprefix("ValueError: ").replace(f"{self.state_dir}{os.sep}", "")
        self._tell_once_a_day(name, "error", f"Not started: {name}", f"{name} {what}, which has no exit while it doesn't run. {reason}")

    def _told_path(self, name: str) -> Path:
        return self.state_dir / f"{_slug(name)}.told"

    def _tell_once_a_day(self, name: str, kind: str, title: str, text: str) -> None:
        """A service that can't start tries again every minute; the same message is sent once a day. What was told is kept
        in ``<name>.told`` until the bot starts."""
        path = self._told_path(name)
        try:
            told = json.loads(path.read_text(encoding="utf-8"))
            if told["text"] == text and 0 <= self.clock() - told["time"] < 86400:
                return
        except (OSError, ValueError, KeyError, TypeError):
            pass
        notify.notify(kind, title, text)
        try:
            write_json_atomic(path, {"time": self.clock(), "text": text})
        except OSError as exc:
            log.warning("could not note what was told about bot %s: %s", name, exc)

    def _take_lock(self, name: str, needed: bool) -> FileLock | None:
        """The right to run ``name``, for this process alone (#468). ``needed``: raise when the system can't lock
        files, instead of relying on the heartbeat (None)."""
        other = self.elsewhere(name)
        taken = f"{name} already runs in another process" + (f" (pid {other.get('pid')})" if other else "")
        try:
            lock = FileLock(self.state_dir / f"{_slug(name)}.lock")
        except Locked:
            raise _RunsElsewhere(taken) from None
        except OSError as exc:
            if needed:
                raise ValueError(f"{name}: can't make sure that no other process runs it ({exc})") from None
            log.warning("bot %s: no lock (%s); another process running it is noticed by its heartbeat only", name, exc)
            if other:
                raise _RunsElsewhere(taken) from None
            return None
        if other and not other.get("lock"):  # a version without the lock runs it; one with it would hold the lock
            lock.release()
            raise _RunsElsewhere(taken)
        return lock

    @staticmethod
    def _unlock(r: _Runner) -> None:
        if r.lock is not None:
            r.lock.release()
            r.lock = None

    def _broker(self, name: str, sandbox: bool):
        if (name, sandbox) not in self._brokers:
            self._brokers[name, sandbox] = self._broker_factory(name, sandbox)
        return self._brokers[name, sandbox]

    def _start(self, name: str) -> None:
        with self._lock:
            r = self._runners.get(name)
            if r is None:
                raise ValueError(f"no bot named {name!r}")
            if r.running:
                return
            if any(o.stopping and _slug(o.started.name) == _slug(name) for o in self._all()):
                raise ValueError(f"{name} is still finishing its last step; start it again in a moment")
            spec = r.spec
            if spec.mode == "live" and not self.allow_live:
                raise ValueError(f"{name} is a live bot: live bots run from the terminal with "
                                 f"`tradebot bots run --live`")
            r.lock = self._take_lock(name, needed=spec.mode == "live")  # before the state is read
            self._count_today(name)
            saved = self._load_state(name, spec)
            others = self.bots.sharing(name)
            if others and not self._owns(name, saved):  # the owner goes on: its position needs a way out
                raise ValueError(
                    f"{name} and {', '.join(others)} would keep their state in the same file ({self.state_path(name).name}), "
                    f"and each would forget its position. Rename {name}"
                    + (f"; the saved state is the one of {saved['name']}. If {name} ran before, check what it bought"
                       if saved and saved.get("name") else ""))
            same = _same_account(saved, spec) if saved else False
            held = float(saved.get("position") or 0) if saved else 0.0
            if same is None and held > 0:  # neither sell coins that may not be the bot's, nor buy them a second time
                raise ValueError(
                    f"the saved position of {name} ({held:g} {spec.symbol.split('/')[0]}) is from an older version that "
                    f"didn't save where it was bought. If the bot bought it on {_place_name(*_account(spec))}, add "
                    f'"broker": {json.dumps(spec.broker_name)}, "sandbox": {json.dumps(spec.sandbox)} to '
                    f"{self.state_path(name)}; if not, delete that file and the bot starts without a position")
            if saved and same is False and saved.get("mode") == "live" and not saved.get("sandbox") and (held > 0 or saved.get("pending")):
                raise ValueError(  # this start would overwrite it, and back in live mode the bot would buy again
                    f"{name} still has a live position saved ({held:g} {saved.get('symbol')} on "
                    f"{saved.get('broker') or 'an unknown broker'}{', an order is unchecked' if saved.get('pending') else ''}). "
                    f"Add a new bot with its own name for this, or sell the position and say so with "
                    f"`{self.check_command.format(name=name)} --position 0`")
            if same is not False and saved.get("pending"):
                raise ValueError(f"{name}: {saved['pending']}. Check the account, then tell the bot what it holds with "
                                 f"`{self.check_command.format(name=name)} --position AMOUNT` (0: nothing)")
            # a position the account contradicted is nothing to sell: beside another bot it would take that one's coins (#511)
            holds = same is not False and held > 0 and saved.get("found") is None
            if not holds and (other := next(iter(self._on_the_same_coin(spec)), None)):  # a position starts: it has to be sold
                raise ValueError(f"{name} and {other[0]} would trade {spec.symbol.split('/')[0]} on the same "
                                 f"{_place_name(*_account(spec))} account; run one of them")
            if not holds and (pair := _pair_on(spec)):
                raise ValueError(f"{name} would trade {spec.symbol} on the same {_place_name(*_account(spec))} account as a "
                                 f"pair: {pair}")
            if spec.mode == "live":
                self._check_left_behind(spec, same is not False and held > 0)
            broker = self._broker(spec.broker_name, spec.sandbox)
            if spec.mode == "live" and not getattr(broker, "can_trade", True):
                raise ValueError(f"{spec.broker} is read-only")
            if same and _in_contracts(saved) and (held > 0 or _day_pnl(saved) or saved.get("realized")):
                try:  # older versions booked what the exchange reported: contracts (#465)
                    coins = broker.contract_size(spec.symbol)
                except Exception as exc:
                    raise ValueError(f"{name}: an older version saved its position in contracts, and how many coins that "
                                     f"is can't be told ({in_words(exc)})") from None
                saved = {**saved, "realized": float(saved.get("realized") or 0) * coins,
                         "day_pnl": _day_pnl(saved) * coins, "position": held if "unit" in saved else held * coins,
                         "unit": "coins", "pnl_unit": "coins"}
            try:
                algo = spec.build_algorithm()
            except (KeyError, ValueError, TypeError) as exc:
                raise ValueError(f"{name}: {exc}") from None
            bot = TradingBot(broker, algo, spec.symbol, spec.timeframe, spec.stake, dry_run=spec.mode == "dry",
                             risk=spec.limits(), account=self._guard(spec),
                             journal=self._journal_factory() if self._journal_factory else None, on_risk=self.on_risk)
            r.events.clear()
            if saved and same is not False:  # resume
                bot.holding, bot.fraction = float(saved.get("position", 0)), float(saved.get("fraction", 0))
                bot.entry_price, bot.realized = float(saved.get("entry", 0)), float(saved.get("realized", 0))
                bot.last_price = float(saved.get("last", 0))
                bot.entered, bot.exit_candle = float(saved.get("entered") or 0), float(saved.get("exit_candle") or 0)
                taken = saved.get("taken")  # a list of prices; a count in the first versions
                bot.taken = [float(x) for x in taken] if isinstance(taken, list) else []
                bot._before = tuple(saved["before"]) if saved.get("before") else None
                bot.found = None if saved.get("found") is None else _finite(saved["found"])
                r.events.extend(saved.get("events", [])[-EVENTS_KEPT:])
            elif held > 0:
                where = _place_name(saved.get("broker") or "an unknown broker", saved.get("sandbox"))
                note = f"saved position not carried over: {held:g} {saved.get('symbol')} ({saved.get('mode')}, {where})"
                log.warning("bot %s: %s", name, note)
                r.events.append(event_dict(BotEvent(datetime.now(timezone.utc), spec.symbol, 0.0, "hold", 0.0, note=note)))
            today = saved is not None and self._is_today(saved)
            if today and self._contracts.pop(name, None):  # its result was in contracts until now
                self._restore(name, saved)
            group = _group(spec.mode, spec.sandbox)
            self._convert_results(group)
            if blocked := self._blocked(group, spec):
                if bot.holding <= 0:
                    raise ValueError(f"{name}: {blocked}")
                log.warning("bot %s starts without entries, for the exits of its position: %s%s", name, blocked,
                            self.bots.limits.unguarded())
                notify.notify("risk", f"No entries: {name}", f"It starts for the exits of its position only: {blocked}"
                              f"{self.bots.limits.unguarded()}")
            self.guards[group].update(self.bots.limits, blocked)  # before the bot joins the sum
            if today and same is not False:  # the bot's own daily limit goes on too
                bot.guard.resume_day(datetime.fromtimestamp(self.clock(), timezone.utc).date(),
                                     pnl(bot)[1] - _day_pnl(saved))
            bot.offset = lambda: _short_in_pairs(spec, broker)
            bot.check_command = f"`{self.check_command.format(name=name)} --position AMOUNT` (0: nothing)"
            bot.before_order = lambda: self._save_before_order(r)  # a crash from here on is seen at the next start
            self._guard(spec).join(name, bot, resumed_today=today and same is not False)
            r.started, r.bot, r.error, r.next_due = spec, bot, "", self.clock()
            try:  # an old stop request; like the state file, a broken state folder must not keep the bot from running
                self.stop_request_path(name).unlink(missing_ok=True)
            except OSError as exc:
                log.warning("could not clear the stop request of bot %s: %s", name, exc)
            try:
                self._write_state(r, must=spec.mode == "live")
            except OSError as exc:  # its orders could not be written down either (#481)
                r.bot = None
                self._guard(spec).leave(name, bot)
                raise ValueError(f"{name}: its state can't be saved ({exc}), so it may not place live orders") from None
            r.watched = self._stream_factory is None
            log.info("bot %s started (%s %s %s, %s)", name, spec.symbol, spec.algorithm, spec.timeframe, spec.mode)

    def stop(self, name: str) -> None:
        """Stop one bot, without waiting: in the middle of a step it begins no new order, and the scheduler's thread
        saves the result (an order already sent included) when the step ends."""
        with self._lock:
            r = self._runners.get(name)
            if r is None or not r.running:
                return
            r.bot.stopped = True
            if r.stepping:
                r.stopping = True
            else:
                self._finish_stop(r)

    def _finish_stop(self, r: _Runner) -> None:
        self._write_state(r, "stopped")
        bot, r.bot, r.stopping = r.bot, None, False
        self._unlock(r)
        self._unwatch(r, bot)
        self._guard(r.started).leave(r.started.name, bot)
        self._leaving = [o for o in self._leaving if o is not r]
        self._refresh()
        log.info("bot %s stopped", r.started.name)

    # -- price streams -------------------------------------------------------------------------------------
    def _watch(self, r: _Runner) -> None:
        """Connect a bot that just started to its price stream. Without one it acts at the closes only."""
        with self._lock:
            bot, spec = r.bot, r.started
            if not r.running:
                return
            r.watched = True
            key = (*_account(spec), spec.symbol, spec.timeframe)
            shared = self._streams.get(key)
        new = None
        if shared is None:
            try:  # without the lock: this loads the exchange's websocket code
                new = self._stream_factory(spec, bot.broker)
            except Exception as exc:
                log.warning("bot %s: no price stream (%s); it acts at the closes only", spec.name, exc)
            if new is None:
                return
        with self._lock:
            if r.bot is not bot or not r.running:  # stopped meanwhile
                return
            shared = self._streams.get(key)
            if shared is None:
                if new is None:  # the last bot on it stopped just now
                    r.watched = False
                    return
                shared = self._streams[key] = [new, 0]
            stream, r.ticks, r.streaming = shared[0], queue.Queue(), key
            shared[1] += 1
            bot.stream = stream
            stream.on_tick(r.ticks.put)
            if shared[1] == 1:
                try:
                    stream.start()
                except Exception as exc:
                    log.warning("bot %s: its price stream doesn't start (%s); it acts at the closes only", spec.name, exc)
                    self._unwatch(r, bot)

    def _unwatch(self, r: _Runner, bot: TradingBot) -> None:
        """Take a bot off its stream; the last one closes it, without waiting for that."""
        if r.streaming is None:
            return
        shared = self._streams[r.streaming]
        shared[0].off_tick(r.ticks.put)
        shared[1] -= 1
        if not shared[1]:
            del self._streams[r.streaming]
            closer = threading.Thread(target=shared[0].stop, name=f"close stream {r.started.symbol}", daemon=True)
            closer.start()
            self._closing = [t for t in self._closing if t.is_alive()] + [closer]
        bot.stream = r.ticks = r.streaming = None

    def start_all(self, enabled_only: bool = True) -> dict[str, str]:
        """Start every (enabled) bot; returns name -> why it didn't start."""
        failed = {}
        for spec in self.holders_first(r.spec for r in list(self._runners.values())):
            if enabled_only and not spec.enabled:
                continue
            try:
                self.start(spec.name)
            except Exception as exc:  # one broken bot doesn't keep the others from starting
                failed[spec.name] = str(exc)
        return failed

    def stop_all(self) -> None:
        for name in list(self._runners):
            self.stop(name)

    def running(self) -> list[str]:
        return [n for n, r in self._runners.items() if r.running]

    # -- scheduling --------------------------------------------------------------------------------------
    def tick(self) -> list[tuple[str, BotEvent]]:
        """Step every bot whose candle has closed; handle stop requests and heartbeats. Returns the new events."""
        now = self.clock()
        out = []
        if not 0 <= now - self._refreshed < HEARTBEAT:  # below 0: the clock was set back (#508)
            self._refresh()
        for name, r in list(self._runners.items()):
            if r.running and self.stop_request_path(name).exists():
                try:
                    self.stop_request_path(name).unlink(missing_ok=True)
                except OSError as exc:  # the stop must happen anyway
                    log.warning("could not remove the stop request of bot %s: %s", name, exc)
                self.stop(name)
                continue
            if not r.running:
                continue
            if not r.watched:  # before the first step, which works out the exits inside the candle
                self._watch(r)
            r.next_due = min(r.next_due, candle_close(now, r.started.timeframe) + 2)  # the clock may be set back
            if now >= r.next_due:
                ev = self._step(r)
                if ev is not None:
                    out.append((name, ev))
                continue
            out += [(name, ev) for ev in self._handle_ticks(r)]
            if not 0 <= now - r.last_beat < HEARTBEAT:
                self._write_state(r)
        return out

    def _handle_ticks(self, r: _Runner) -> list[BotEvent]:
        """Act on the prices that came in since the last tick; a sale is saved like a step's."""
        out = []
        bot, ticks = r.bot, r.ticks  # the app may stop the bot in its own thread at any moment
        if bot is None:
            return out
        for tick in _condense(ticks, bot.precedes_entry):
            with self._lock:
                bot, name = r.bot, r.started.name
                if bot is None or bot.stopped:
                    return out
                r.stepping = True
            ev = None
            try:
                ev = bot._on_tick(tick)
                if ev is not None:
                    r.events.append(event_dict(ev))
                    out.append(ev)
                    self._show(name, ev)
            finally:
                with self._lock:
                    r.stepping = False
                    if r.stopping:
                        self._finish_stop(r)
                    elif ev is not None or r.ordered:
                        self._write_state(r)
        return out

    def _show(self, name: str, ev: BotEvent) -> None:
        if self.on_event:
            try:
                self.on_event(name, ev)
            except Exception:  # a closed terminal, for example: the other bots go on (#501)
                log.exception("an event of bot %s couldn't be shown", name)

    def _step(self, r: _Runner) -> BotEvent | None:
        with self._lock:
            bot, name = r.bot, r.started.name
            if bot is None or bot.stopped:
                return None
            r.stepping = True
        try:
            again = bot.retry_pause > 0
            due = r.next_due = candle_close(self.clock(), r.started.timeframe) + 2  # just after the next candle closes
            try:
                ev = bot.step()
                r.error = ""
            except Exception as exc:
                log.exception("bot %s step failed; %s", name, bot.after_failure)
                new = in_words(exc)  # saved and shown; the log has the whole text
                if not again or new != r.error:  # the tries in between are not news
                    notify.notify("error", f"Bot step failed: {name}", f"See the log; {bot.after_failure}.")
                r.error = new
                r.next_due = bot.next_step(due, self.clock(), failed=True)
                return None
            r.next_due = bot.next_step(due, self.clock(), failed=False)
            del bot.events[:-EVENTS_KEPT]  # the runner keeps the history
            last = r.events[-1] if r.events else {}
            if again and ev.action == "hold" and (last.get("action"), last.get("note")) == ("hold", ev.note):
                return None  # tried again, and nothing changed
            r.events.append(event_dict(ev))
            notify.bot_event(ev)
            self._show(name, ev)
            return ev
        finally:
            with self._lock:
                r.stepping = False
                if r.stopping:  # stopped meanwhile
                    self._finish_stop(r)
                else:
                    self._write_state(r)

    def run(self, max_ticks: int | None = None, stop: threading.Event | None = None, poll: float = 1.0) -> None:
        """The scheduler loop, until ``stop`` is set (or ``max_ticks`` passes, or no bot runs any more).

        Ctrl+C or a termination signal in the middle of a step lets that step end first (raising there would forget
        an order just sent); then, or between steps, it raises KeyboardInterrupt."""
        stop = stop or self._stop
        ticking = interrupted = False

        def on_signal(_signum, _frame):  # plain flags only: this runs in between any two instructions of the loop
            nonlocal interrupted
            bots = [r.bot for r in self._all() if r.bot]
            if not ticking or (interrupted and not any(b.ordering for b in bots)):  # a second Ctrl+C doesn't wait
                raise KeyboardInterrupt
            interrupted = True
            for b in bots:
                b.stopped = True

        main = threading.current_thread() is threading.main_thread()  # only the main thread may handle signals
        old = {s: signal.signal(s, on_signal) for s in (signal.SIGINT, signal.SIGTERM)} if main else {}
        n = 0
        try:
            while not stop.is_set():
                ticking = True
                self.tick()
                ticking = False
                if interrupted:
                    raise KeyboardInterrupt
                n += 1
                if (max_ticks is not None and n >= max_ticks) or not self.running():
                    break
                stop.wait(poll)
        finally:
            for s, handler in old.items():
                signal.signal(s, handler or signal.SIG_DFL)

    def start_loop(self) -> None:
        """Run the scheduler in a background thread (the app); it keeps going while no bot runs."""
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()

        def loop():
            while not self._stop.is_set():
                try:
                    self.tick()
                except Exception:  # the loop must survive anything a bot does
                    log.exception("bot scheduler tick failed")
                self._stop.wait(1.0)

        self._thread = threading.Thread(target=loop, name="tradebot-bots", daemon=True)
        self._thread.start()

    def shutdown(self, timeout: float = 5.0) -> None:
        """Stop the loop and every bot (their state is saved, so they resume next time)."""
        self._stop.set()
        until = time.monotonic() + timeout
        self.stop_all()  # first, so that no bot begins an order while this waits
        if self._thread:
            self._thread.join(timeout)
            deadline = time.monotonic() + ORDER_WAIT
            while self._thread.is_alive() and self._ordering() and time.monotonic() < deadline:
                self._thread.join(0.2)
        for r in self._ordering():
            log.critical("bot %s: an order was sent but its result is unknown; check the account", r.started.name)
        for r in self._all():
            self._write_state(r, "stopped")  # a step still loading data: it won't trade any more
        for t in list(self._closing):
            t.join(max(until - time.monotonic(), 0.0))

    def _ordering(self) -> list[_Runner]:
        return [r for r in self._all() if (b := r.bot) and b.ordering]

    # -- state files -------------------------------------------------------------------------------------
    def state_path(self, name: str) -> Path:
        return self.state_dir / f"{_slug(name)}.json"

    def stop_request_path(self, name: str) -> Path:
        return self.state_dir / f"{_slug(name)}.stop"

    def _read_state(self, name: str) -> dict | None:
        try:
            data = json.loads(self.state_path(name).read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else None
        except (OSError, ValueError):
            return None

    def _owns(self, name: str, saved: dict | None) -> bool:
        """Whether ``saved``, read from the file of ``name``, is its own state and not of a bot sharing that file (#482)."""
        return bool(saved) and (saved.get("name") == name or not self.bots.sharing(name))

    def _on_the_same_coin(self, spec: BotSpec) -> list[tuple[str, bool]]:
        """``(name, whether it holds the coin or may)`` of the other running bots on the account and coin of ``spec``, here
        and in other processes (by their state files): they would sell each other's coins (#505)."""
        if spec.mode == "dry":
            return []
        where = (spec.mode, *_account(spec), spec.symbol.split("/")[0])
        here = [(r.started, b) for r in self._all() if (b := r.bot)]
        out = [(o.name, b.holding > 0 or bool(b.pending)) for o, b in here
               if (o.mode, *_account(o), o.symbol.split("/")[0]) == where and not _same_file(o.name, spec.name)]
        for s in self._states():
            if self._runs_elsewhere(s) and not any(_same_file(s["name"], n) for n in (spec.name, *(o.name for o, _ in here))) \
                    and (s.get("mode"), s.get("broker"), bool(s.get("sandbox")), str(s.get("symbol")).split("/")[0]) == where:
                out.append((f"{s['name']} (in another process)", _has_coins(s)))
        return out

    def holders_first(self, specs: Iterable[BotSpec]) -> list[BotSpec]:
        """``specs`` in the order to start them: a bot with a position before a flat one on the same coin (#505), and before
        one whose position the account contradicted (#511)."""
        specs = list(specs)
        saved = {b.name: self._read_state(b.name) or {} for b in specs}
        return sorted(specs, key=lambda b: (not _has_coins(saved[b.name]), saved[b.name].get("found") is not None))

    def _check_left_behind(self, spec: BotSpec, holds: bool) -> None:
        """Refuse a live start that could buy a second time what a saved state of no bot in the set still holds on the
        same account and symbol, as after a rename by hand in ``bots.toml`` (#493). A bot that ``holds`` its own
        position starts all the same: it has to be able to sell."""
        for s in self._states():
            if not _holds(s) or _same_account(s, spec) is False or any(_same_file(b.name, s["name"]) for b in self.bots.bots):
                continue
            old = s["name"]
            what = f"{s.get('position') or 0} {s.get('symbol')}" + (", an order is unchecked" if s.get("pending") else "")
            text = (f"a live bot named {old!r}, which is no longer in the set, still has a position saved on "
                    f"{_place_name(s.get('broker') or 'an unknown broker', s.get('sandbox'))} ({what}). If {spec.name} is that "
                    f'bot under a new name, run `tradebot bots rename "{old}" "{spec.name}"`. If the position is sold, or no '
                    f'bot shall sell it, run `tradebot bots checked "{old}" --position 0`')
            title = f"A position without a bot: {s.get('symbol')}"
            if not holds:
                self._tell_once_a_day(spec.name, "risk", title, text)
                raise ValueError(f"{spec.name} could buy a second time: {text}")
            log.warning("bot %s: %s", spec.name, text)
            notify.notify("risk", title, text)

    # -- renaming (#493) -----------------------------------------------------------------------------------
    @contextmanager
    def renaming(self, old: str, new: str) -> Iterator[None]:
        """Move everything saved for the bot ``old`` to the name ``new`` while the block saves ``bots.toml``; if that
        fails, move it back. Raises ValueError, with nothing changed, when it isn't safe. No process can start either
        name meanwhile. After a crash in between, a live start finds the state of no bot and refuses."""
        locks: list[FileLock | None] = []
        undo: list[Callable[[], object]] = []
        with self._lock:
            if any(r.stepping and _same_file(r.started.name, old) for r in self._all()):
                raise ValueError(f"{old} is working on a candle; rename it in a moment")
            try:
                for name in (old,) if _same_file(old, new) else (old, new):
                    try:
                        locks.append(self._take_lock(name, needed=(self._read_state(name) or {}).get("mode") == "live"))
                    except ValueError as exc:
                        raise ValueError(f"{exc}; stop it before you rename it") from None
                try:
                    self._move_state(old, new, undo)
                    yield
                except BaseException:
                    for back in reversed(undo):
                        try:
                            back()
                        except OSError as exc:
                            log.critical("renaming %s to %s failed, and its state can't be moved back (%s)", old, new, exc)
                    raise
            finally:
                for lock in locks:
                    if lock is not None:
                        lock.release()

    def _move_state(self, old: str, new: str, undo: list[Callable[[], object]]) -> None:
        """Each step of the move adds its way back to ``undo``."""
        src, dst = self.state_path(old), self.state_path(new)
        aside = sorted(src.parent.glob(f"{src.name}.damaged*"))
        if (src.exists() or aside) and self.bots.sharing(old) and not self._owns(old, self._read_state(old)):
            return  # the file is the one of the other bot (#482)
        if not src.exists() and not aside:
            return
        moves = [] if src == dst else [(p, dst.with_name(dst.name + p.name[len(src.name):])) for p in (src, *aside) if p.exists()]
        there = [p for p in (dst, *dst.parent.glob(f"{dst.name}.damaged*")) if p.exists()
                 and not any(p.samefile(a) for a, _ in moves) and src != dst]
        if there:
            left = self._read_state(new) if there == [dst] else None
            if left is None or _holds(left) or self._is_today(left) and (_day_pnl(left) or left.get("day_others")):
                raise ValueError(f"{dst} still counts: a live position, an unchecked order, a result of today or a damaged "
                                 f"file saved under the name {new!r}. Use another name; if it is only the result, it is free "
                                 "after midnight UTC")
            kept = dst.read_bytes()  # of a bot that is gone, and nothing anybody needs
            undo.append(lambda: dst.write_bytes(kept))
        if old in self._runners:
            self.stop(old)  # saves its last state
        if saved := self._read_state(old):
            undo.append(lambda: write_json_atomic(src, saved))
            write_json_atomic(src, {**saved, "name": new})  # before the move: until then the old bot can go on with it
        for a, b in moves:
            _replace(str(a), b)
            undo.append(lambda a=a, b=b: _replace(str(b), a))
        self._rename_results(old, new)
        undo.append(lambda: self._rename_results(new, old))

    def _rename_results(self, old: str, new: str) -> None:
        for guard in self.guards.values():
            guard.rename(old, new)
        if old in self._contracts:
            self._contracts[new] = self._contracts.pop(old)

    def rename(self, old: str, new: str, save: Callable[[BotSet], object]) -> None:
        """``tradebot bots rename``: rename a bot with its state; or, when the set was renamed by hand, give the state of
        ``old`` to the bot ``new``. ``save`` writes the changed set."""
        names = [b.name for b in self.bots.bots]
        if old in names:
            bots, spec = BotSet(list(self.bots.bots), self.bots.limits), replace(self.bots.get(old), name=new)
            bots.put(spec, old_name=old)
            with self.renaming(old, spec.name):
                save(bots)
            self.reload(bots)
            return
        if new not in names:
            raise ValueError(f"no bot named {old!r} or {new!r}")
        saved, spec = self._read_state(old), self.bots.get(new)
        if not saved or not self._owns(old, saved):
            raise ValueError(f"no saved state of {old!r}")
        if _holds(saved) and _same_account(saved, spec) is False:
            raise ValueError(f"the state of {old} is a live position in {saved.get('symbol')} on "
                             f"{_place_name(saved.get('broker') or 'an unknown broker', saved.get('sandbox'))}, which {new} doesn't trade")
        with self.renaming(old, new):
            pass

    def _load_state(self, name: str, spec: BotSpec) -> dict | None:
        """The state ``name`` resumes, None without a file. A damaged one is no empty one (#467): a live bot doesn't
        start on it, as it may hold a position. A dry or paper bot starts over and keeps the damaged file aside, where
        the next live start still finds it (#492)."""
        path = self.state_path(name)
        aside = sorted(path.parent.glob(f"{path.name}.damaged*"))
        if aside and spec.mode == "live":
            raise ValueError(
                f"an earlier saved state of {name} was damaged and is kept in {', '.join(map(str, aside))}, so nobody knows "
                f"what it held. Check the account on {_place_name(*_account(spec))}, then repair the file and put it back "
                f"as {path}, or delete it if the bot holds nothing")
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                raise ValueError("not a JSON object")
            for key in ("position", "fraction", "entry", "realized"):
                if not math.isfinite(float(data.get(key) or 0)):
                    raise ValueError(f"{key} is not a number")
            if data.get("mode") not in MODES:
                raise ValueError("it doesn't say in which mode the bot ran")
            if data["mode"] == "live" and data.get("position") is None:
                raise ValueError("it doesn't say what the bot holds")
            return data
        except FileNotFoundError:
            return None
        except (OSError, ValueError, TypeError) as exc:
            if spec.mode == "live":
                raise ValueError(
                    f"the saved state of {name} can't be read ({exc}), so nobody knows what it holds. Check the account "
                    f"on {_place_name(*_account(spec))}, then repair {path}, or delete it if the bot holds nothing") from None
            kept = _free_name(path)
            try:
                path.rename(kept)
            except OSError as why:
                if path.exists():  # starting would overwrite it
                    raise ValueError(f"the saved state of {name} can't be read ({exc}) and not be kept aside either "
                                     f"({why}); move {path} away") from None
            log.warning("bot %s: its saved state can't be read (%s) and is kept as %s; it starts without a position", name, exc, kept)
            return None

    def checked(self, name: str, position: float, entry: float | None = None) -> None:
        """The user looked at the account: the bot holds ``position`` now. After an order whose outcome it didn't know
        (#425), and when its position was closed or changed by hand. Nothing is taken from the account itself."""
        if not (math.isfinite(position) and position >= 0):
            raise ValueError("the position must be 0 or a positive amount")
        if entry is not None and not (math.isfinite(entry) and entry > 0):
            raise ValueError("the entry price must be a positive number")
        try:
            lock = self._take_lock(name, needed=True)
        except ValueError as exc:
            raise ValueError(f"{exc}; stop it first") from None
        try:
            self._checked(name, position, entry)
        finally:
            lock.release()

    def _checked(self, name: str, position: float, entry: float | None) -> None:
        with self._lock:
            saved = self._read_state(name)
            if not saved or saved.get("mode") != "live" or not self._owns(name, saved):
                raise ValueError(f"{name} has no saved live position")
            if name in self._runners and self._runners[name].bot is not None:
                raise ValueError(f"{name} is still running; stop it first")
            held = float(saved.get("position") or 0)
            pending, last = str(saved.get("pending") or ""), float(saved.get("last") or 0)
            if not entry and held > 0:
                entry = float(saved.get("entry") or 0)
            elif not entry and pending:  # a buy: the saved entry is the one of the trade before
                entry = last
            if position > 0 and not entry:
                raise ValueError("say at what price it was bought with --entry")
            if "unit" not in saved and ":" in str(saved.get("symbol")):
                saved["pnl_unit"] = "contracts"  # converted at the next start; the position is in coins from here on
            saved.update(position=position, unit="coins", entry=entry if position else 0.0, pending="",
                         open_pnl=position * (last - entry) if position and last else 0.0,
                         fraction=_checked_fraction(saved, held, position, pending), pending_target=0.0, pending_buy=0.0, found=None)
            write_json_atomic(self.state_path(name), saved)
            log.info("bot %s: position set from %g to %g after a check", name, held, position)

    def elsewhere(self, name: str) -> dict | None:
        """The state of ``name`` when another live process runs it, else None."""
        s = self._read_state(name)
        return s if s and self._runs_elsewhere(s) else None

    def _runs_elsewhere(self, s: dict) -> bool:
        return s.get("state") != "stopped" and s.get("pid") != os.getpid() \
            and self.clock() - float(s.get("heartbeat", 0)) < STALE

    def _is_today(self, s: dict) -> bool:
        return s.get("day") == datetime.fromtimestamp(self.clock(), timezone.utc).date().isoformat()

    def _states(self) -> list[dict]:
        """Every saved state, also of bots that are no longer in the set. Each has a name that leads to its file, also
        after a crash in the middle of :meth:`renaming`."""
        found = [(p.stem, s) for p in self.state_dir.glob("*.json") if (s := self._read_state(p.stem)) and s.get("name")]
        return [s if _same_file(str(s["name"]), stem) else {**s, "name": stem} for stem, s in found]

    def _restore(self, name: str, saved: dict) -> None:
        """What ``name`` made today, for the shared limits: each part to the mode it was made in (#471)."""
        if not self._is_today(saved):
            return
        if _day_pnl(saved) and _in_contracts(saved):  # the size of a contract takes the broker: see _convert_results
            self._contracts[name] = saved
            saved = {**saved, "day_pnl": 0.0}
        others = saved.get("day_others")
        parts = {**(others if isinstance(others, dict) else {}), _group(saved.get("mode"), saved.get("sandbox")): _day_pnl(saved)}
        for group, value in parts.items():
            if group in self.guards:
                self.guards[group].restore({name: _finite(value)})

    def _count_today(self, name: str) -> None:
        """What ``name`` made today in another process counts here from now on, whether or not it starts: its lock is ours,
        so that process is gone, also when the heartbeat still looks alive after a crash (#504)."""
        saved = self._read_state(name)
        if not saved or not self._owns(name, saved):
            return
        if (before := str(saved.get("name") or name)) != name:  # "my bot" renamed to "my_bot", which is the same file
            self._rename_results(before, name)
        if saved.get("pid") != os.getpid():
            self._restore(name, saved)

    def _convert_results(self, group: str) -> None:
        """Under the shared daily limit: today's results of ``group`` an older version saved in contracts, as money (#492).
        They count with the bots of their mode, whether or not their own bot starts. One that can't be converted stays
        in ``_contracts`` and blocks the entries; it is looked up again at the next start or entry."""
        for name, saved in list(self._contracts.items()) if self.bots.limits.max_daily_loss else ():
            if not self._is_today(saved):
                del self._contracts[name]
            elif _group(saved["mode"], saved.get("sandbox")) == group:
                try:
                    size = self._broker(saved["broker"], bool(saved.get("sandbox"))).contract_size(saved["symbol"])
                except Exception as exc:
                    self._contracts[name] = {**saved, "why": in_words(exc)}
                    continue
                del self._contracts[name]
                self._restore(name, {**saved, "day_pnl": _day_pnl(saved) * size, "pnl_unit": "coins"})

    def _unchecked_orders(self, group: str) -> list[tuple[str, float]]:
        """``(name, value)`` of every bot that doesn't run here and whose state holds an order nobody has checked (#484),
        running elsewhere or not: after a crash its heartbeat looks alive for a while."""
        here = {_slug(r.started.name) for r in self._all() if r.bot}
        return [(s["name"], _worst_value(s)) for s in self._states() if s.get("pending") and _slug(s["name"]) not in here
                and _group(s.get("mode"), s.get("sandbox")) == group]

    def _save_before_order(self, r: _Runner) -> None:
        self._write_state(r, must=True)
        r.ordered = True

    def _write_state(self, r: _Runner, state: str | None = None, must: bool = False) -> None:
        """``must``: raise the OSError when it can't be saved, instead of only logging it."""
        with self._lock:  # a heartbeat must not overwrite what a stop in another thread just saved
            if r.bot is not None:
                self._write_state_locked(r, r.bot, state, must)

    def _write_state_locked(self, r: _Runner, bot: TradingBot, state: str | None, must: bool) -> None:
        r.last_beat, r.ordered = self.clock(), False
        realized, open_ = pnl(bot)
        broker, sandbox = _account(r.started)
        own = self._guard(r.started)
        day, day_pnl = own.today(bot)
        others = {g: v for g, guard in self.guards.items() if guard is not own and (v := guard.left(r.started.name))}
        data = {"name": r.started.name, "symbol": r.started.symbol, "mode": r.started.mode, "broker": broker,
                "sandbox": sandbox, "pid": os.getpid(), "lock": r.lock is not None, "day": day, "day_pnl": day_pnl,
                "day_others": others, "heartbeat": r.last_beat, "state": state or self._state(r), "position": bot.holding,
                "unit": "coins", "fraction": bot.fraction, "entry": bot.entry_price, "last": bot.last_price, "realized": realized,
                "entered": bot.entered, "exit_candle": bot.exit_candle, "taken": [float(x) for x in bot.taken], "before": [float(x) for x in bot._before] if bot._before else None,
                "open_pnl": open_, "pending": bot.pending, "found": bot.found if bot.holding > 0 else None,
                "pending_target": bot.pending_target,
                "pending_buy": bot.pending_buy if bot.pending else 0.0, "error": r.error or bot.contradiction, "next_check": r.next_due, "events": list(r.events)}
        try:
            write_json_atomic(self.state_path(r.started.name), data)
        except OSError as exc:
            if must:
                raise
            log.warning("could not save the state of bot %s: %s", r.started.name, exc)

    def _state(self, r: _Runner) -> str:
        if r.error or r.bot is not None and r.bot.contradiction:
            return "error"
        if self._guard(r.started).halted or r.events and r.events[-1].get("note", "").startswith("halted"):
            return "halted"
        return "running"

    # -- dashboard ---------------------------------------------------------------------------------------
    def snapshot(self) -> list[BotStatus]:
        out = []
        for name, r in list(self._runners.items()):
            spec = r.spec
            row = BotStatus(name, spec.symbol, spec.describe(), spec.timeframe, spec.mode, "stopped",
                            enabled=spec.enabled)
            bot = r.bot
            if bot is not None and r.running:
                realized, open_ = pnl(bot)
                row.state = self._state(r)
                row.position, row.entry, row.last = bot.holding, bot.entry_price, bot.last_price
                row.open_pnl, row.realized, row.error = open_, realized, r.error or bot.contradiction
                row.events = list(r.events)
                row.next_check = _hhmm(r.next_due)
            else:
                s = self.elsewhere(name) or self._read_state(name)
                if s and self._owns(name, s) and _same_account(s, spec) is not False:
                    if self.elsewhere(name):
                        row.state = "elsewhere"
                        row.next_check = _hhmm(float(s.get("next_check") or 0))
                    row.position, row.entry, row.last = (float(s.get(k) or 0) for k in ("position", "entry", "last"))
                    row.open_pnl, row.realized = float(s.get("open_pnl") or 0), float(s.get("realized") or 0)
                    row.error, row.events = s.get("error", "") if row.state != "stopped" else "", s.get("events", [])
            if row.events:
                row.last_event, row.last_time = event_text(row.events[-1]), row.events[-1]["time"][5:16].replace("T", " ")
            out.append(row)
        return out

    def summary(self, rows: list[BotStatus] | None = None) -> dict:
        rows = self.snapshot() if rows is None else rows
        live = [r for r in rows if r.state != "stopped"]
        return {"running": len(live), "bots": len(rows), "positions": sum(1 for r in live if r.position > 0),
                "exposure": sum(r.exposure for r in live), "pnl": sum(r.pnl for r in live),
                "halted": "; ".join(g.halted for g in self.guards.values() if g.halted) or None, "limits": self.bots.limits.describe()}


def _checked_fraction(saved: dict, held: float, position: float, pending: str) -> float:
    """The share of a full entry that ``position`` stands for, where ``held`` was saved as the position before."""
    if position <= 0:
        return 0.0
    fraction = float(saved.get("fraction") or 0) or 1.0
    target = float(saved.get("pending_target") or 0) if pending else 0.0
    if held <= 0:
        return target or 1.0  # bought: the whole entry, whatever part of it filled
    now = min(fraction * position / held, fraction)
    return target if target and abs(now - target) <= FEE_TOLERANCE else now


def _worst_value(saved: dict) -> float:
    """What a stopped bot may hold, in quote currency, if its unchecked order bought and didn't sell (#484); NaN when the
    file doesn't say. Older versions only wrote the order down as text."""
    buys = saved.get("pending_buy")
    if buys is None:
        said = re.match(r"(buy|sell) (\S+) ", str(saved["pending"]))
        buys = math.nan if not said else said[2] if said[1] == "buy" else 0.0
    try:
        held, buys = float(saved.get("position") or 0), float(buys)
        price = float(saved.get("last") or saved.get("entry") or math.nan)
    except (TypeError, ValueError):
        return math.nan
    if "unit" not in saved and held > 0 and ":" in str(saved.get("symbol")):
        return math.nan  # contracts of unknown size
    return (held + buys) * price


def _condense(ticks: queue.Queue | None, old: Callable = lambda tick: False) -> list:
    """The prices waiting in ``ticks``, without those that change nothing: of each candle the lowest, the highest and
    the latest. So a fast stream can't keep the scheduler busy for good, and no price that hits a level is lost.
    ``old`` ones (from before the entry) are kept apart, or a low among them would stand for a later one that counts."""
    candles: dict = {}
    for _ in range(ticks.qsize() if ticks is not None else 0):
        tick = ticks.get()
        candles.setdefault((tick.candle[0], old(tick)), []).append(tick)
    out = []
    for got in candles.values():
        keep = {id(t) for t in (min(got, key=lambda t: t.price), max(got, key=lambda t: t.price), got[-1])}
        out += [t for t in got if id(t) in keep]
    return out


def _free_name(path: Path) -> Path:
    """Where a damaged state file is kept: a name that no file has, and that no bot's state has either."""
    n = 1
    while (kept := path.with_name(f"{path.name}.damaged{f'-{n}' if n > 1 else ''}")).exists():
        n += 1
    return kept


def _pairs_of(spec: BotSpec) -> list[tuple[Path, dict]]:
    """The saved pairs that hold, or may hold, the contract of ``spec`` on its account."""
    from tradebot.live.pairs import pair_account, pair_state_path, saved_pairs

    folder = pair_state_path(spec.broker, (spec.symbol, ""), spec.sandbox).parent
    return saved_pairs(spec.symbol, pair_account(spec.broker, spec.sandbox), folder)


def _short_in_pairs(spec: BotSpec, broker) -> float:
    """How many coins the saved pairs are short in the contract of ``spec``: as much of a bot's position the account doesn't
    show (#511). Raises while an order of a pair is open."""
    from tradebot.live.pairs import pair_positions

    return sum(max(-coins, 0.0) for _, coins, _, _ in pair_positions(spec.symbol, _pairs_of(spec), broker))


def _pair_on(spec: BotSpec) -> str:
    """Why a live bot may not open a position in its contract: a saved pair of the account holds it, or may (#505). "" when
    none does. The exchange adds both up to one position, so neither could be checked or closed by itself; coins just add
    up. The pair bot looks for other pairs in the same way, and for bots before it opens."""
    if spec.mode != "live" or ":" not in spec.symbol:
        return ""
    from tradebot.live.pairs import CloseRefused  # slow to load, rarely needed

    try:
        found = _pairs_of(spec)
    except CloseRefused as exc:
        return str(exc)
    for path, s in found:
        legs = s["legs"]
        return (f"the pair {':'.join(legs)} holds {spec.symbol}, or has an order there ({path}). The exchange adds both up to "
                f"one position. Close the pair first, or trade another contract. If it is flat already, run `tradebot bot "
                f"pair-state {' '.join(legs)}` with --forget")
    return ""


def _holds(saved: dict) -> bool:
    """Whether a state stands for a live position, or may."""
    return saved.get("mode") == "live" and _has_coins(saved)


def _has_coins(saved: dict) -> bool:
    """Whether a state says that the bot holds something, or may: an unchecked order, an amount nobody can read."""
    try:
        return bool(saved.get("pending")) or float(saved.get("position") or 0) != 0
    except (TypeError, ValueError):
        return True


def _in_contracts(saved: dict) -> bool:
    """Whether a state's results count contracts, as older versions booked them, and not coins (#465)."""
    return saved.get("mode") == "live" and ":" in str(saved.get("symbol")) \
        and saved.get("pnl_unit", "coins" if "unit" in saved else "contracts") == "contracts"


def _place_name(broker: str, sandbox) -> str:
    return f"{broker} testnet" if sandbox else broker


def _finite(value) -> float:
    try:
        number = float(value or 0)
    except (TypeError, ValueError):
        return 0.0
    return number if math.isfinite(number) else 0.0


def _day_pnl(state: dict) -> float:
    return _finite(state.get("day_pnl"))


def _hhmm(epoch: float) -> str:
    return datetime.fromtimestamp(epoch).strftime("%H:%M") if epoch else ""


def single_bot(spec: BotSpec) -> tuple[BotSpec, Path]:
    """What ``tradebot bot run --live`` runs: ``spec`` under the name of its account and symbol, and the folder of its
    state. One state per symbol, whatever the strategy: the coins are the same (#480)."""
    symbol = spec.symbol if "/" in spec.symbol else spec.symbol.upper()  # a stock typed as aapl is the same position
    return (replace(spec, name=f"{_place_name(spec.broker, spec.sandbox)} {symbol}", symbol=symbol),
            os_config_dir() / "bot_run")


def price_stream(spec: BotSpec, broker):
    """The usual ``stream_factory``: the websocket that fits the bot, and polling when there is none. Raises ValueError
    when there is neither."""
    from tradebot.data.stream import open_stream

    return open_stream(spec.symbol, spec.timeframe, broker=broker, regular_hours=True)


def _default_broker(name: str, sandbox: bool = False):
    from tradebot.brokers import create_broker

    return create_broker(name, **({"sandbox": True} if sandbox else {}))


def request_stop(name: str, path: Path | None = None) -> Path:
    """Ask the process that runs ``name`` to stop it at its next tick (within a second or so)."""
    p = (path or state_dir()) / f"{_slug(name)}.stop"
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text("stop\n", encoding="utf-8")
    return p
