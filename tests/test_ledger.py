# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Positions rebuilt from Scalable's export, realised gains and the total return (#282).

The fixtures are the Android CsvImportTest's (made-up rows), so both rebuilds face the same cases.
"""

import importlib.util
import json
import sys
from pathlib import Path

import pytest

from tradebot.brokers.scalable_csv import effect_of, parse_scalable
from tradebot.dividends import distributions
from tradebot.ledger import Ledger, ledger_events, total_return

ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT / "tests" / "data" / "scalable"
#: the Android CsvImportTest's EXPORT and PATTERNS
EXPORT = (DATA / "export.csv").read_text(encoding="utf-8")
PATTERNS = (DATA / "patterns.csv").read_text(encoding="utf-8")


def test_holdings_are_rebuilt_as_the_android_import_does():
    h = {x.isin: x for x in Ledger(parse_scalable(EXPORT)).holdings}
    assert set(h) == {"IE00B5BMR087", "IE00B1W57M07", "US0000000001"}
    assert h["IE00B5BMR087"].quantity == pytest.approx(3.0)
    assert h["IE00B5BMR087"].avg_cost == pytest.approx((900.99 + 1440.99) / 5)
    assert (h["US0000000001"].quantity, h["US0000000001"].avg_cost) == (10.0, 0.0)
    assert h["IE00B1W57M07"].avg_cost == pytest.approx(21.395)


def test_sales_realise_proceeds_after_the_fee_minus_the_average_cost():
    ledger = Ledger(parse_scalable(EXPORT))
    gains = {x.isin: x for x in ledger.realisations}
    sp = gains["IE00B5BMR087"]  # 2 of 5 sold at 1,040.00 with 0.99 fee; average 468.396
    assert (sp.shares, sp.proceeds) == (2.0, pytest.approx(1039.01))
    assert sp.gain == pytest.approx(1039.01 - 2 * (900.99 + 1440.99) / 5)
    assert gains["LU0000000002"].gain == pytest.approx(5.0), "bought at 50, sold at 55, no fees"
    assert ledger.realised == pytest.approx(sp.gain + 5.0)


def test_transfers_and_conversions_realise_nothing_and_keep_the_cost():
    ledger = Ledger(parse_scalable(PATTERNS))
    h = {x.isin: x for x in ledger.holdings}
    bank = h["XS00TEST0031"]
    assert bank.quantity == pytest.approx(3150 + 12.5)
    assert bank.avg_cost == pytest.approx((1003.40 + 0.99 + 463.565 + 0.99 + 10.15375) / 3162.5)
    assert "DE00TEST0013" not in h and "DE00TEST0021" not in h and "US00TEST0012" not in h
    # the only sale: the converted class, carrying the preference shares' cost (55.37 + 0.99 bought,
    # moved out and back, + 33.5324 reinvested, converted)
    (sale,) = ledger.realisations
    assert sale.isin == "DE00TEST0021"
    assert sale.cost == pytest.approx(55.37 + 0.99 + 33.5324)
    assert sale.proceeds == pytest.approx(77.5772 - 0.99)


def test_total_return_adds_the_current_gain_the_realised_and_the_dividends():
    ledger = Ledger(parse_scalable(EXPORT))
    tr = total_return([(1500.0, 1405.188), (80.0, 74.989475)], ledger.realisations, 56.78)
    assert tr.unrealised == pytest.approx(94.812 + 5.010525)
    assert tr.total == pytest.approx(tr.unrealised + ledger.realised + 56.78)


def test_the_portfolio_command_prints_the_total_return(tmp_path, monkeypatch):
    from typer.testing import CliRunner

    from tradebot import data, portfolio
    from tradebot.cli.main import app
    from tradebot.portfolio import DividendInfo

    holdings, tx = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text("symbol,quantity,avg_cost\nSXR8.DE,3,468.396\n", encoding="utf-8")
    tx.write_text(EXPORT, encoding="utf-8")
    config = tmp_path / "config.toml"
    config.write_text(f'[brokers.scalable]\nholdings_csv = "{holdings.as_posix()}"\n'
                      f'transactions_csv = "{tx.as_posix()}"\n', encoding="utf-8")
    monkeypatch.setenv("TRADEBOT_CONFIG", str(config))
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))

    class Engine:
        def latest_price(self, symbol):
            return 500.0

    monkeypatch.setattr(data, "MarketDataEngine", Engine)
    monkeypatch.setattr(portfolio, "cached_dividends", lambda s: DividendInfo())
    monkeypatch.setattr(portfolio, "yf_describe", lambda s: ("", ""))
    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "EUR")  # offline
    out = CliRunner().invoke(app, ["portfolio"], terminal_width=200)
    assert out.exit_code == 0, out.output
    realised = Ledger(parse_scalable(EXPORT)).realised
    total = 3 * (500 - 468.396) + realised + 56.78
    assert "since purchase" in out.output and f"{total:+,.2f}" in out.output


# -- a whole made-up account (scripts/fake_scalable_export.py), checked against the generator's own books ----
FULL = (DATA / "full_account.csv").read_text(encoding="utf-8")
BOOKS = json.loads((DATA / "full_account.json").read_text(encoding="utf-8"))


def test_a_whole_account_arrives_at_the_simulated_holdings_and_costs():
    held = {h.isin: (h.quantity, h.avg_cost) for h in Ledger(parse_scalable(FULL)).holdings}
    assert held == {isin: (pytest.approx(b["quantity"], abs=1e-9), pytest.approx(b["avg_cost"], abs=1e-6))
                    for isin, b in BOOKS["holdings"].items()}


def test_a_whole_account_arrives_at_the_simulated_gains_dividends_and_cash():
    rows = parse_scalable(FULL)
    ledger, paid = Ledger(rows), distributions(rows)
    assert (len(ledger.realisations), ledger.realised) == (BOOKS["sales"], pytest.approx(BOOKS["realised"]))
    assert (len(paid), sum(d.paid for d in paid)) == (BOOKS["distributions"], pytest.approx(BOOKS["received"]))
    assert sum(e.cash for e in ledger_events(rows)) == pytest.approx(BOOKS["cash"])


def test_cancelled_orders_of_a_whole_account_change_nothing():
    rows = parse_scalable(FULL)
    executed = [r for r in rows if r.executed]
    assert (len(rows), len(rows) - len(executed)) == (BOOKS["rows"], BOOKS["not_executed"])
    assert Ledger(executed).holdings == Ledger(rows).holdings


def test_a_missing_sale_is_noticed():
    lines = FULL.splitlines(keepends=True)
    without = [line for line in lines if not (";Sell;" in line and "Coca-Cola" in line)]
    assert len(without) == len(lines) - 1
    assert Ledger(parse_scalable("".join(without))).realised != pytest.approx(BOOKS["realised"])


def test_the_generator_writes_the_files_in_the_repository(tmp_path, monkeypatch):
    spec = importlib.util.spec_from_file_location("fake_scalable_export", ROOT / "scripts/fake_scalable_export.py")
    fake = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, spec.name, fake)
    spec.loader.exec_module(fake)
    text, expected = fake.Account().run()
    for folder in fake.TARGETS:
        assert (folder / "full_account.csv").read_text(encoding="utf-8") == text
        assert json.loads((folder / "full_account.json").read_text(encoding="utf-8")) == expected


def test_the_made_up_account_trades_only_when_the_exchanges_are_open():
    trades = [r for r in parse_scalable(FULL) if r.executed and effect_of(r) in ("buy", "sell")]
    assert len(trades) > 150
    assert [r.time for r in trades if r.time.weekday() > 4 or f"{r.time:%m-%d}" in ("01-01", "05-01", "12-25")] == []
