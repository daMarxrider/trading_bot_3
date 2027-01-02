# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What became of an order (#425), for the single bot and the pair bot: a lost connection doesn't mean it wasn't
placed, and an accepted order isn't a filled one."""

from __future__ import annotations

import logging
import re
import time
from dataclasses import replace

from tradebot.brokers.base import BaseBroker, OrderNotSent, ReadOnlyBrokerError
from tradebot.core.models import Order, OrderStatus

log = logging.getLogger(__name__)
LOOKUPS = 5  #: how often an order is looked up after it was cancelled, over ten seconds (#506)
FEE_TOLERANCE = 0.01  #: the account may hold this share less than was bought (fees taken in the asset)


#: what a rejection never says: the exchange gave up waiting, or it already has an order with this id. ccxt files such
#: answers under ordinary errors (KuCoin 408000, a network timeout, is a BadRequest)
_OPEN = re.compile(r"time[ds]? ?-?out|try again later|unknown error|status unknown|internal error|duplicat|"
                   r"already exist", re.I)
#: BadRequest is ccxt's box for anything odd, so it counts only with a code documented as a check of the order itself:
#: Binance's filters and parameter checks, KuCoin's parameter error
_CHECKED = re.compile(r'"code"\s*:\s*"?(-1013|-11\d\d|-4\d{3}|400100)\b|Filter failure')


class OrderUnknown(RuntimeError):
    """Nobody can tell how much of an order filled: no guessing with real money."""


def in_words(exc: BaseException) -> str:
    """What failed, fit for notifications and saved files: the kind of error, and its text only where tradebot or Python
    wrote it. A library's text can hold the whole address of a signed request; it belongs in the local log only."""
    from tradebot.live.candles import OldCandles

    kind, text = type(exc).__name__, ""
    if type(exc) in (ValueError, OrderNotSent, ReadOnlyBrokerError, OldCandles, OrderUnknown):
        text = str(exc)
    elif isinstance(exc, OSError) and type(exc).__module__ == "builtins":
        text = exc.strerror or ""  # "No space left on device"
    if not isinstance(text, str) or re.search(r"://|[?&=@]|www\.", text):  # a ValueError of a library may quote one too
        text = ""
    return f"{kind}: {text}" if text else f"{kind} (details are in the log)"


def refused(exc: BaseException, broker: BaseBroker | None = None) -> bool:
    """Whether a failure to place an order means for certain that nothing was placed: the exchange said why it
    refused it, or the broker never sends any. Every other failure leaves the outcome open (#464), also one nobody
    has seen before, such as an answer that can't be read."""
    if isinstance(exc, (OrderNotSent, ReadOnlyBrokerError)) or getattr(broker, "simulated", False):
        return True
    try:
        import ccxt
    except ImportError:
        return False
    if isinstance(exc, (ccxt.DuplicateOrderId, ccxt.OrderNotFound, ccxt.OrderNotCached)):  # there is an order
        return False
    if _OPEN.search(str(exc)):
        return False
    if isinstance(exc, ccxt.BadRequest) and not isinstance(exc, ccxt.BadSymbol):
        return bool(_CHECKED.search(str(exc)))
    # not their parent ExchangeError: ccxt also raises that for answers it doesn't know
    return isinstance(exc, (ccxt.InsufficientFunds, ccxt.InvalidOrder, ccxt.BadSymbol, ccxt.ArgumentsRequired,
                            ccxt.AuthenticationError, ccxt.OperationRejected, ccxt.NotSupported))


def ambiguous(exc: BaseException) -> bool:
    """A failure that may pass (a timeout, a lost connection, an exchange in trouble): a lookup is asked again."""
    if isinstance(exc, (TimeoutError, ConnectionError)):
        return True
    try:
        import ccxt
    except ImportError:
        return False
    return isinstance(exc, ccxt.OperationFailed)  # NetworkError, BadResponse and Binance's -1001 and -1006


def _cancelled(broker: BaseBroker, o: Order, poll: float) -> Order:
    """``o`` as it ended after a cancel. Some exchanges call it open for a moment longer, or don't answer (#506)."""
    cancelled, problem = False, None
    for n in range(LOOKUPS):
        if poll and n:
            time.sleep(poll * n)
        if not cancelled:
            try:
                broker.cancel_order(o.id, o.symbol)
                cancelled = True
            except Exception as exc:  # also when it is over already
                log.warning("cancelling order %s failed (%s)", o.id, exc)
        try:
            got, problem = broker.get_order(o.id, o.symbol), None
        except Exception as exc:
            if not ambiguous(exc):
                raise
            log.warning("looking up order %s failed (%s); asking again", o.id, exc)
            problem = exc
            continue
        if got is None:
            break
        if got.status is not OrderStatus.OPEN:
            return got
    raise OrderUnknown(f"order {o.id} ({o.symbol}) is still open and couldn't be cancelled" if problem is None else
                       f"order {o.id} ({o.symbol}) was cancelled, but it can't be looked up")


def settle(broker: BaseBroker, order: Order, requested: float, timeout: float = 30.0, poll: float = 1.0
           ) -> tuple[Order, float]:
    """``(the order as it ended, how much of it filled)``: waits for an open order, and cancels the rest after
    ``timeout`` seconds. A lookup that fails for a moment is asked again until then. The order it returns has the amount
    that was sent: a lookup may leave it out, and a part of it would pass for the whole (#498). Raises
    :class:`OrderUnknown`."""
    o, asked = order, order.amount or requested
    deadline = time.monotonic() + timeout
    while o.status is OrderStatus.OPEN:
        if time.monotonic() >= deadline:
            log.warning("order %s (%s) still open after %ss; cancelling the rest", o.id, o.symbol, timeout)
            o = _cancelled(broker, o, poll)
            break
        if poll:
            time.sleep(poll)
        try:
            got = broker.get_order(o.id, o.symbol)
        except Exception as exc:
            if not ambiguous(exc):
                raise
            log.warning("looking up order %s failed (%s); asking again", o.id, exc)
            continue
        if got is None:
            raise OrderUnknown(f"order {o.id} ({o.symbol}) is open and the broker can't look it up")
        o = got
    o = replace(o, amount=asked)
    if o.status in (OrderStatus.CLOSED, OrderStatus.PENDING_MANUAL):
        return o, o.filled if o.filled > 0 else asked  # 0: not said (a broker that says 0 leaves it open)
    return o, o.filled  # cancelled (or the rest cancelled): what filled
