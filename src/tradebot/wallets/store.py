# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The user's wallets, decoys and wallet settings (#312), saved in the user's config folder.

Nothing in here ever reaches the repository: ``wallets.json`` lives next to ``settings.json``.
Decoys are only ever added: removing a wallet or lowering the count keeps them, so the set an
explorer has seen never changes (a changed set would single out the wallets common to both).
"""

from __future__ import annotations

import json
import logging
from pathlib import Path

from tradebot.config import os_config_dir
from tradebot.wallets.core import (
    DECOY_DEFAULT,
    DECOY_MAX,
    DECOY_MIN,
    Chain,
    WalletError,
    address_kind,
    validate,
)

log = logging.getLogger(__name__)


def clamp_count(count: int) -> int:
    return max(DECOY_MIN, min(DECOY_MAX, int(count)))


class WalletStore:
    """Wallets and their settings, saved as JSON on every change (a failed save is raised: a
    decoy set that is not on disk would be re-rolled at the next start)."""

    def __init__(self, path: Path | None = None):
        self.path = path or os_config_dir() / "wallets.json"
        try:
            self._data = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            self._data = {}
        except (OSError, ValueError) as exc:
            raise WalletError(f"cannot read {self.path}: {exc}") from exc

    def _save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._data, indent=2, sort_keys=True), encoding="utf-8")
            tmp.replace(self.path)
        except OSError as exc:
            raise WalletError(f"cannot save {self.path}: {exc}") from exc

    # -------------------------------------------------------------- chains
    def enabled(self, chain: Chain) -> bool:
        return chain.value in self._data.get("enabled", [c.value for c in Chain if not c.optional])

    def set_enabled(self, chain: Chain, on: bool) -> None:
        now = {c for c in Chain if self.enabled(c)}
        now = now | {chain} if on else now - {chain}
        self._data["enabled"] = sorted(c.value for c in now)
        self._save()

    # -------------------------------------------------------------- wallets
    def wallets(self, chain: Chain | None = None) -> list[dict]:
        rows = self._data.get("wallets", [])
        return [dict(w) for w in rows if chain is None or w["chain"] == chain.value]

    def add_wallet(self, chain: Chain, address: str, label: str = "",
                   decoys: list[dict] | None = None) -> str:
        """Save a wallet and its new decoys in one write, so the explorer never sees a new
        address alone. Returns the canonical address."""
        address = validate(chain, address)
        if any(w["chain"] == chain.value and w["address"].lower() == address.lower()
               for w in self._data.get("wallets", [])):
            raise WalletError(f"{address} is already watched on {chain.title}")
        self._data.setdefault("wallets", []).append(
            {"chain": chain.value, "address": address, "label": label})
        self._add_decoys(chain, decoys or [])
        self._save()
        return address

    def put_wallet(self, chain: Chain, address: str, label: str = "") -> str:
        """Add a wallet or relabel the one with that address (a synced wallet, #345: its decoys
        came before it). Returns the canonical address."""
        address = validate(chain, address)
        for w in self._data.get("wallets", []):
            if w["chain"] == chain.value and w["address"].lower() == address.lower():
                w["label"] = label
                self._save()
                return w["address"]
        return self.add_wallet(chain, address, label)

    def reload(self) -> None:
        """Read the file again (a sync wrote it)."""
        try:
            self._data = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            self._data = {}
        except (OSError, ValueError) as exc:
            raise WalletError(f"cannot read {self.path}: {exc}") from exc

    def remove_wallet(self, chain: Chain, address: str) -> None:
        keep = [w for w in self._data.get("wallets", [])
                if not (w["chain"] == chain.value and w["address"] == address)]
        self._data["wallets"] = keep
        self._save()

    # -------------------------------------------------------------- decoys
    def decoy_on(self, chain: Chain) -> bool:
        return bool(self._data.get("decoy_on", {}).get(chain.value, False))

    def decoy_count(self, chain: Chain) -> int:
        return clamp_count(self._data.get("decoy_count", {}).get(chain.value, DECOY_DEFAULT))

    def set_decoys(self, chain: Chain, on: bool, count: int | None = None) -> None:
        self._data.setdefault("decoy_on", {})[chain.value] = bool(on)
        if count is not None:
            self._data.setdefault("decoy_count", {})[chain.value] = clamp_count(count)
        self._save()

    def decoys(self, chain: Chain) -> list[dict]:
        return [dict(d) for d in self._data.get("decoys", {}).get(chain.value, [])]

    def _add_decoys(self, chain: Chain, new: list[dict]) -> None:
        have = {d["address"].lower() for d in self.decoys(chain)}
        rows = self._data.setdefault("decoys", {}).setdefault(chain.value, [])
        rows += [{"address": d["address"], "kind": d["kind"]} for d in new
                 if d["address"].lower() not in have]

    def add_decoys(self, chain: Chain, new: list[dict]) -> None:
        self._add_decoys(chain, new)
        self._save()

    def missing_decoys(self, chain: Chain, extra: list[str] | None = None) -> dict[str, int]:
        """How many more decoys of each address type the saved wallets (plus the ``extra``
        addresses about to be added) need: the chain's count for every wallet, none removed."""
        if not self.decoy_on(chain):
            return {}
        kinds = [address_kind(chain, w["address"]) for w in self.wallets(chain)]
        kinds += [address_kind(chain, a) for a in extra or []]
        have = [d["kind"] for d in self.decoys(chain)]
        need = {k: kinds.count(k) * self.decoy_count(chain) for k in set(kinds)}
        return {k: n - have.count(k) for k, n in need.items() if n > have.count(k)}

    # -------------------------------------------------------------- keys and display
    def key(self, name: str) -> str:
        return self._data.get("keys", {}).get(name, "")

    def keys(self) -> dict[str, str]:
        return dict(self._data.get("keys", {}))

    def set_key(self, name: str, value: str) -> None:
        self._data.setdefault("keys", {})[name] = value.strip()
        self._save()

    @property
    def show_hidden_tokens(self) -> bool:
        return bool(self._data.get("show_hidden_tokens", False))

    @show_hidden_tokens.setter
    def show_hidden_tokens(self, on: bool) -> None:
        self._data["show_hidden_tokens"] = bool(on)
        self._save()
