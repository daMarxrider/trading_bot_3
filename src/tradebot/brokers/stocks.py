# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Neo-brokers without an official trading API (semi-automated execution).

Holdings come from a CSV file (``symbol,quantity,avg_cost[,currency]``,
e.g. converted from the broker's own export); market data comes from the
shared data engine; orders become manual :class:`OrderIntent` objects. An
optional trades file (``date,symbol,quantity``, a sale negative) dates the
shares for the dividend history (#277).
"""

from __future__ import annotations

import csv
import math
from collections.abc import Iterator
from datetime import date
from pathlib import Path

from tradebot.brokers.base import ManualExecutionBroker
from tradebot.core.models import AssetClass, Balance, Position, guess_asset_class


def _number(text: str, column: str, path: Path, line: int) -> float:
    try:
        value = float(text)
    except ValueError:
        value = math.nan
    if not math.isfinite(value):
        raise ValueError(f"{path}, line {line}: {column} {text!r} is not a number (use a dot as the decimal point)")
    return value


def _csv_rows(path: Path, needed: set[str], what: str) -> Iterator[tuple[dict[str, str], int]]:
    """The rows of a CSV with lower-case, stripped keys and values, and each row's line (comma or semicolon
    separated, UTF-8 with or without the BOM Excel writes). A file with a header but without the ``needed``
    columns raises ValueError, ``what`` describing them."""
    with path.open(newline="", encoding="utf-8-sig") as fh:
        header = fh.readline()
        fh.seek(0)
        delimiter = ";" if header.count(";") > header.count(",") else ","
        reader = csv.DictReader(fh, delimiter=delimiter)
        columns = {(k or "").strip().lower() for k in reader.fieldnames or []}
        if header.strip() and not needed <= columns:
            raise ValueError(f"{path}: needs the columns {what}; "
                             f"found {', '.join(sorted(c for c in columns if c)) or 'none'}")
        for row in reader:
            yield {k.strip().lower(): (v or "").strip() for k, v in row.items() if isinstance(k, str)}, reader.line_num


def read_trades(path: Path) -> list:
    """The share changes of a trades file (#277): ``date,symbol,quantity`` with an ISO date (2024-01-10) and
    the quantity negative for a sale, oldest first. Other columns (a price, a note) are ignored, rows
    without a date, symbol or quantity skipped; a bad date or number raises ValueError naming the line."""
    from tradebot.dividends import ShareChange

    out = []
    for row, line in _csv_rows(path, {"date", "symbol", "quantity"}, "date, symbol and quantity"):
        if not (row.get("date") and row.get("symbol") and row.get("quantity")):
            continue
        try:
            day = date.fromisoformat(row["date"])
        except ValueError:
            raise ValueError(f"{path}, line {line}: date {row['date']!r} is not a date like 2024-01-10") from None
        out.append(ShareChange(day, row["symbol"], row["symbol"], _number(row["quantity"], "quantity", path, line)))
    return sorted(out, key=lambda c: c.day)


class HoldingsFileBroker(ManualExecutionBroker):
    """Semi-automated broker whose holdings are read from ``credentials["holdings_csv"]``, and their dates
    from the optional ``credentials["trades_csv"]``."""

    credential_keys = ("holdings_csv", "trades_csv")

    def _holdings_path(self) -> Path:
        path = self.credentials.get("holdings_csv")
        if not path:
            raise NotImplementedError(
                f"{self.name}: no API for holdings; set brokers.{self.name}.holdings_csv in the config "
                "(columns: symbol,quantity,avg_cost)"
            )
        return Path(path).expanduser()

    def get_positions(self) -> list[Position]:
        """Rows of ``symbol,quantity[,avg_cost]`` (any case, comma or semicolon separated, UTF-8 with or without
        the BOM Excel writes); rows without a symbol or quantity are skipped. A file without those columns or
        with a value that isn't a number raises ValueError naming the line, so holdings never vanish silently."""
        path = self._holdings_path()
        if not path.is_file():
            raise FileNotFoundError(f"{self.name}: the holdings file {path} does not exist; fix "
                                    f"brokers.{self.name}.holdings_csv in the config")
        out = []
        for row, line in _csv_rows(path, {"symbol", "quantity"}, "symbol and quantity (optional avg_cost)"):
            if not row.get("symbol") or not row.get("quantity"):
                continue
            cost = row.get("avg_cost")
            out.append(Position(row["symbol"], _number(row["quantity"], "quantity", path, line),
                                _number(cost, "avg_cost", path, line) if cost else None,
                                guess_asset_class(row["symbol"])))
        return out

    def trade_changes(self) -> list:
        """The dated share changes of the trades file (#277), keyed by symbol; empty when that isn't set."""
        path = self.credentials.get("trades_csv")
        if not path:
            return []
        path = Path(path).expanduser()
        if not path.is_file():
            raise FileNotFoundError(f"{self.name}: the trades file {path} does not exist; fix "
                                    f"brokers.{self.name}.trades_csv in the config")
        return read_trades(path)

    def share_changes(self) -> list:
        """The dated share changes of every security ever held, for the dividend history."""
        return self.trade_changes()

    def isin_tickers(self) -> dict[str, str]:
        """ISIN -> symbol from the holdings file's optional ``isin`` column (the Android import writes it),
        and every symbol of the trades file as its own ticker."""
        tickers = {c.isin: c.isin for c in self.trade_changes()}
        path = self.credentials.get("holdings_csv")
        if not path or not Path(path).expanduser().is_file():
            return tickers
        rows = _csv_rows(Path(path).expanduser(), set(), "")
        return tickers | {r["isin"].upper(): r["symbol"] for r, _ in rows if r.get("isin") and r.get("symbol")}

    def get_balance(self) -> dict[str, Balance]:
        return {p.symbol: Balance(p.symbol, p.quantity) for p in self.get_positions()}


class ScalableCapitalBroker(HoldingsFileBroker):
    """Scalable Capital: no public trading API -> tracking + manual order intents."""

    name = "scalable"
    title = "Scalable Capital"
    asset_classes = frozenset({AssetClass.STOCK})
    credential_keys = ("holdings_csv", "transactions_csv", "trades_csv")

    def transactions(self) -> list:
        """The rows of Scalable's transaction export set with ``brokers.scalable.transactions_csv``
        (#270); empty when that isn't set."""
        from tradebot.brokers.scalable_csv import read_scalable

        path = self.credentials.get("transactions_csv")
        if not path:
            return []
        path = Path(path).expanduser()
        if not path.is_file():
            raise FileNotFoundError(f"{self.name}: the transactions file {path} does not exist; fix "
                                    f"brokers.{self.name}.transactions_csv in the config")
        return read_scalable(path)

    def distributions(self) -> list:
        """The dividends received (#270), from the transaction export."""
        from tradebot.dividends import distributions

        return distributions(self.transactions())

    def share_changes(self) -> list:
        """The dated share changes of every security ever held (#270): the transaction export's, and the
        trades file's for trades the export doesn't have."""
        from tradebot.dividends import share_changes

        return sorted(share_changes(self.transactions()) + self.trade_changes(), key=lambda c: c.day)


class TradeRepublicBroker(HoldingsFileBroker):
    """Trade Republic extension point built on `pytr` (``pip install tradebot[traderepublic]``).

    :meth:`connect` performs the pytr web login (phone number + PIN + 2FA
    code on first use). Live portfolio sync and order placement are not wired
    up yet, so holdings still come from the CSV and orders stay manual.
    """

    name = "traderepublic"
    title = "Trade Republic"
    asset_classes = frozenset({AssetClass.STOCK, AssetClass.CRYPTO})
    credential_keys = ("phone_no", "pin", "holdings_csv", "trades_csv")

    def connect(self):
        try:
            from pytr.account import login
        except ImportError as exc:
            raise ImportError("Trade Republic support needs `pytr`: pip install 'tradebot[traderepublic]'") from exc
        self.api = login(phone_no=self.credentials.get("phone_no"), pin=self.credentials.get("pin"))
        return self.api
