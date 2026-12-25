# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Sending the plans: HTTP with per-host throttling, the lock-step run of wallets and decoys (#312).

``Runner.batch`` is the privacy core. Every round it sends one request for every address of the
set (the user's wallets and all decoys), in a fresh random order, so the explorer sees N+1
requests of one shape in a row and cannot tell which belongs to the user. A decoy that has run
out of pages repeats its last request, so the shapes stay identical. Decoy answers are discarded;
a decoy that fails never fails the user's query.
"""

from __future__ import annotations

import logging
import random
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlsplit

import requests

from tradebot.wallets.core import (
    SYNC,
    ChainClient,
    Request,
    TransportError,
    UnavailableError,
    UnsupportedError,
    WalletError,
)

log = logging.getLogger(__name__)
USER_AGENT = "tradebot-wallets"
MAX_RETRY_WAIT = 60.0


@dataclass
class Pacing:
    """Time and randomness, injectable so tests need neither real sleeps nor luck."""

    sleep: Callable = time.sleep
    clock: Callable = time.monotonic
    rng: random.Random = field(default_factory=random.Random)
    jitter: float = 0.3  #: each gap is the interval times 1 .. 1 + jitter
    #: seconds; Blockscout has taken 51 s for an address with a long history (#339)
    timeout: float = 90.0
    retries: int = 2


class Transport:
    """HTTP for the clients. The only place that builds the HTTP session (a proxy goes there)."""

    def __init__(self, session: requests.Session | None = None, pacing: Pacing | None = None):
        self.session = session or self._new_session()
        self.pacing = pacing or Pacing()
        self.sleep, self.clock = self.pacing.sleep, self.pacing.clock
        self._next_ok: dict[str, float] = {}

    @staticmethod
    def _new_session() -> requests.Session:
        s = requests.Session()
        s.headers["User-Agent"] = USER_AGENT
        return s

    def _wait(self, host: str, interval: float) -> None:
        wait = self._next_ok.get(host, 0.0) - self.clock()
        if wait > 0:
            self.sleep(wait)
        gap = interval * (1.0 + self.pacing.rng.random() * self.pacing.jitter)
        self._next_ok[host] = max(self.clock(), self._next_ok.get(host, 0.0)) + gap

    def send(self, req: Request, interval: float = 1.0) -> Any:
        """The parsed JSON (or the text) answer; a 429 waits for ``Retry-After`` and tries again."""
        host = urlsplit(req.url).netloc
        for attempt in range(self.pacing.retries + 1):
            self._wait(host, interval)
            try:
                resp = self.session.request(
                    req.method, req.url, params=list(req.params) or None, json=req.json,
                    headers=dict(req.headers) or None, timeout=self.pacing.timeout)
            except requests.RequestException as exc:
                raise TransportError(f"{host}: {exc}") from exc
            if resp.status_code in (429, 503) and attempt < self.pacing.retries:
                self.sleep(self._retry_after(resp))
                continue
            if resp.status_code >= 400:
                raise TransportError(f"{host}: HTTP {resp.status_code}")
            try:
                return resp.json()
            except ValueError:
                return resp.text
        raise TransportError(f"{host}: still rate limited")  # pragma: no cover

    @staticmethod
    def _retry_after(resp) -> float:
        try:
            return min(float(resp.headers.get("Retry-After", 5)), MAX_RETRY_WAIT)
        except ValueError:
            return 5.0


class _Run:
    """One address's plan: its next request and, when finished, its result."""

    def __init__(self, address: str, gen, is_user: bool):
        self.address, self.gen, self.is_user = address, gen, is_user
        self.request: Request | None = None
        self.done = self.failed = self.waiting = False
        self.result = None

    def start(self) -> None:
        self._step(None, first=True)

    def advance(self, answer) -> None:
        self._step(answer)

    def release(self) -> None:
        """Leave the barrier the plan stopped at."""
        self.waiting = False
        self._step(None)

    def stop(self) -> None:
        """End a decoy that is still paging after the wallet's own phase ended."""
        self.gen.close()
        self.done = True

    def _step(self, answer, first: bool = False) -> None:
        try:
            self.request = next(self.gen) if first else self.gen.send(answer)
            self.waiting = self.request is SYNC
        except StopIteration as stop:
            self.done, self.result = True, stop.value
        except WalletError:
            if self.is_user:
                raise
            self.done = self.failed = True
        except Exception as exc:
            if self.is_user:  # an answer of another shape: the next explorer may do better
                raise UnavailableError(
                    f"unexpected answer ({type(exc).__name__}: {exc})") from exc
            self.done = self.failed = True


class Runner:
    """Runs plans over a transport; ``rng`` shuffles the order of every round."""

    def __init__(self, transport: Transport, rng: random.Random | None = None):
        self.transport = transport
        self.rng = rng or random.Random()

    def batch(self, client: ChainClient, op: str, addresses: list[str],
              users: set[str]) -> dict[str, Any]:
        """Run ``client.<op>(address)`` for every address in lock step; the users' results.

        Plans mark the end of each variable-length phase (pages, one call per transaction) with
        ``SYNC``: everyone waits there, repeating its last request, until the wallets' own phase
        is over, so the explorer never sees a decoy move on while a wallet is still paging."""
        runs = [_Run(a, getattr(client, op)(a), a in users) for a in addresses]
        for run in runs:
            run.start()
        last: dict[str, Request] = {}
        while any(r.is_user and not r.done for r in runs):
            due = [r for r in runs if not r.failed]
            self.rng.shuffle(due)
            for run in due:
                self._turn(client, run, last)
            if all(r.waiting or r.done for r in runs if r.is_user):
                self._release(runs)
        return {r.address: r.result for r in runs if r.is_user}

    @staticmethod
    def _release(runs: list[_Run]) -> None:
        for run in runs:
            if run.waiting:
                run.release()
            elif not run.done and not run.is_user:
                run.stop()

    def _turn(self, client: ChainClient, run: _Run, last: dict[str, Request]) -> None:
        if run.done or run.waiting:  # padding: the same request again, the answer is not used
            if run.address in last:
                self._pad(client, last[run.address])
            return
        last[run.address] = run.request
        try:
            answer = self.transport.send(run.request, client.interval)
        except TransportError:
            if run.is_user:
                raise
            run.done = run.failed = True
            return
        run.advance(answer)

    def _pad(self, client: ChainClient, req: Request) -> None:
        try:
            self.transport.send(req, client.interval)
        except TransportError as exc:
            log.debug("decoy padding request failed: %s", exc)

    def one(self, client: ChainClient, op: str, *args) -> Any:
        """A plan that belongs to no wallet (decoy discovery): no companions needed."""
        gen = getattr(client, op)(*args)
        try:
            req = next(gen)
            while True:
                answer = None if req is SYNC else self.transport.send(req, client.interval)
                req = gen.send(answer)
        except StopIteration as stop:
            return stop.value


class Explorers:
    """The clients of one chain in the order they are tried: the first that answers wins."""

    def __init__(self, clients: list[ChainClient], runner: Runner):
        self.clients, self.runner = clients, runner

    def _first(self, call) -> Any:
        problem: Exception | None = None
        for client in self.clients:
            try:
                return call(client)
            except (UnavailableError, TransportError) as exc:
                log.info("%s failed: %s", client.name, exc)
                if problem is None or not isinstance(exc, UnsupportedError):
                    problem = exc  # "cannot do that" must not hide why another one failed
        raise problem or UnavailableError("no explorer is configured for this chain")

    def batch(self, op: str, addresses: list[str], users: set[str]) -> dict[str, Any]:
        return self._first(lambda c: self.runner.batch(c, op, addresses, users))

    def one(self, op: str, *args) -> Any:
        return self._first(lambda c: self.runner.one(c, op, *args))
