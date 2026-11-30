# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Scalable Capital's transaction export (web broker, Transactions, Export CSV), read the way
the Android app reads it (``android/.../account/CsvImport.kt``, #269), so both apps book the
same file the same way.

The export is semicolon-separated with the header
``date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency``,
ISO dates, and numbers with comma decimals and dot thousands (``-5.743,51``). Only ``Executed``
rows are booked. The ``type`` (Buy, Savings plan, Sell, Distribution, Deposit, Withdrawal,
Taxes, ...) says what a row is; ``amount`` is signed and gross, with fee and tax in their own
columns.

The desktop uses it for the dividends received (#270): the ``Distribution`` rows.
"""

from __future__ import annotations

import csv
import io
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

COLUMNS = ("isin", "shares", "type", "status", "amount")
_NUMBER_COLUMNS = ("shares", "price", "amount", "fee", "tax")
_NBSP = "\u00a0"


@dataclass(frozen=True)
class ScalableRow:
    line: int  #: the line in the file (the header is line 1)
    time: datetime  #: the export's local date and time, naive
    status: str
    reference: str
    description: str
    asset_type: str
    type: str
    isin: str
    shares: float | None
    price: float | None
    amount: float | None
    fee: float | None
    tax: float | None
    currency: str

    @property
    def executed(self) -> bool:
        return self.status.strip().lower() == "executed"

    @property
    def is_distribution(self) -> bool:
        """A dividend or fund distribution paid in cash. Reinvestments
        (``Reinvestment_Distribution``) buy shares and are not counted again as income."""
        return self.type.strip().lower() in ("distribution", "dividend")


def _delimiter(text: str) -> str:
    header = text.split("\n", 1)[0]
    return ";" if header.count(";") > header.count(",") else ","


def is_scalable_export(text: str) -> bool:
    """True when the header has Scalable's transaction columns."""
    text = text.removeprefix("﻿")
    first = text.split("\n", 1)[0]
    header = next(csv.reader(io.StringIO(first), delimiter=_delimiter(text)), [])
    cols = {c.strip().lower() for c in header}
    return all(c in cols for c in COLUMNS)


def scalable_number(text: str, german: bool) -> float | None:
    """``3.150`` (German thousands) and ``-1,54321`` when ``german``, else dot decimals;
    None when empty or not a number."""
    t = text.strip().replace(_NBSP, "").replace(" ", "")
    if not t:
        return None
    t = t.replace(".", "").replace(",", ".") if german else t.replace(",", "")
    try:
        return float(t)
    except ValueError:
        return None


def _time(date: str, clock: str, line: int) -> datetime:
    for fmt in ("%Y-%m-%dT%H:%M:%S", "%d.%m.%YT%H:%M:%S"):
        try:
            return datetime.strptime(f"{date}T{clock}", fmt)
        except ValueError:
            pass
    raise ValueError(f"Line {line}: '{date} {clock}' is not a date.")


class _Columns:
    """Cells of a row by column name, numbers in the file's notation."""

    def __init__(self, head: list[str], german: bool):
        self.head, self.german = head, german

    def text(self, r: list[str], name: str) -> str:
        i = self.head.index(name) if name in self.head else -1
        return r[i].strip() if 0 <= i < len(r) else ""

    def number(self, r: list[str], name: str, line: int) -> float | None:
        s = self.text(r, name)
        if not s:
            return None
        v = scalable_number(s, self.german)
        if v is None:
            raise ValueError(f"Line {line}: {name} '{s}' is not a number.")
        return v

    def row(self, r: list[str], line: int) -> ScalableRow:
        t, n = self.text, self.number
        when = _time(t(r, "date"), t(r, "time") or "00:00:00", line)
        return ScalableRow(
            line, when, t(r, "status"), t(r, "reference"), t(r, "description"),
            t(r, "assettype"), t(r, "type"), t(r, "isin").upper(), n(r, "shares", line),
            n(r, "price", line), n(r, "amount", line), n(r, "fee", line), n(r, "tax", line),
            t(r, "currency"))


def parse_scalable(text: str) -> list[ScalableRow]:
    """Reads the export; a row that can't be read raises ValueError naming its line. Numbers
    are German throughout a file that writes any decimal comma (``3.150`` is then three
    thousand), as Scalable's export does."""
    text = text.removeprefix("﻿")
    reader = csv.reader(io.StringIO(text), delimiter=_delimiter(text))
    rows = [r for r in reader if any(c.strip() for c in r)]
    if not rows:
        raise ValueError("The file is empty.")
    head = [c.strip().lower() for c in rows[0]]
    probe = _Columns(head, german=False)
    german = any("," in probe.text(r, c) for r in rows[1:] for c in _NUMBER_COLUMNS)
    cols = _Columns(head, german)
    return [cols.row(r, i + 2) for i, r in enumerate(rows[1:])]


def read_scalable(path: str | Path) -> list[ScalableRow]:
    return parse_scalable(Path(path).expanduser().read_text(encoding="utf-8-sig"))


#: what a row does to a position, as the Android import has it (``CsvImport.kt`` ``effectOf``)
BUY, SELL, TRANSFER_IN, TRANSFER_OUT, NONE, UNKNOWN = (
    "buy", "sell", "transfer_in", "transfer_out", "none", "unknown")
_CASH_TYPES = {"distribution", "taxes", "tax", "fee", "fees", "interest", "dividend", "deposit",
               "withdrawal"}


def effect_of(r: ScalableRow) -> str:
    """Buy, sell, transfer in or out (a custody move or a corporate action, signed by ``shares``),
    none (cash), or unknown (a new type: listed, not guessed)."""
    t = r.type.strip().lower()
    if not r.isin or t in _CASH_TYPES:
        return NONE
    if "sell" in t or "verkauf" in t:
        return SELL
    if any(k in t for k in ("buy", "savings plan", "sparplan", "kauf", "staking", "reinvest")):
        return BUY
    if any(k in t for k in ("transfer", "übertrag", "corporate", "kapitalmaßnahme")):
        return TRANSFER_OUT if (r.shares or 0) < 0 else TRANSFER_IN
    return UNKNOWN
