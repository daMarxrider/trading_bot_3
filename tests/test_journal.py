# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Trade journal (#159): storage, FIFO lots, exports, bot and CLI hooks, offline."""

import csv
from datetime import datetime, timedelta, timezone

import pandas as pd
import pytest
from typer.testing import CliRunner

from tradebot.brokers.crypto import BinanceBroker
from tradebot.cli.main import app
from tradebot.core.models import Order, OrderStatus, OrderType, Side, Ticker
from tradebot.journal import Journal, fifo_lots, order_fee, unrealised, yearly_summary
from tradebot.live import TradingBot

from .test_brokers_data import FakeExchange
from .test_services import Scripted

T0 = datetime(2024, 12, 20, tzinfo=timezone.utc)


@pytest.fixture
def j(tmp_path):
    journal = Journal(tmp_path / "j.sqlite")
    yield journal
    journal.close()


def rec(j, side, amount, price, days, fee=0.0, symbol="ETH/USDT", mode="paper"):
    return j.record(symbol, side, amount, price, fee=fee, mode=mode, time=T0 + timedelta(days=days))


def test_fifo_lots_partial_fills_and_fees(j):
    rec(j, "buy", 2, 100, 0, fee=2)
    rec(j, "buy", 1, 120, 1, fee=1)
    rec(j, "sell", 2.5, 130, 2, fee=2.5)
    lots, opens = fifo_lots(j.fills())
    assert [(lot.amount, lot.open_price) for lot in lots] == [(2, 100), (0.5, 120)]
    assert lots[0].fees == pytest.approx(2 + 2.0)  # whole buy fee + 2/2.5 of the sell fee
    assert lots[1].fees == pytest.approx(0.5 + 0.5)
    assert lots[0].pnl == pytest.approx(2 * 30 - 4) and lots[1].pnl == pytest.approx(0.5 * 10 - 1)
    assert opens[0]["amount"] == pytest.approx(0.5) and opens[0]["fee"] == pytest.approx(0.5)
    assert unrealised(opens, {"ETH/USDT": 140}) == {"ETH/USDT": pytest.approx(0.5 * 20 - 0.5)}
    assert unrealised(opens, {}) == {}


def test_short_lot_and_modes_are_separate(j):
    rec(j, "sell", 1, 100, 0, symbol="BTC/USDT:USDT")
    rec(j, "buy", 1, 90, 1, symbol="BTC/USDT:USDT")
    rec(j, "buy", 1, 50, 0, mode="dry")
    lots = j.lots()
    assert len(lots) == 1 and lots[0].direction == "short" and lots[0].pnl == pytest.approx(10)
    assert j.summary("real")["fills"] == 2 and j.summary("dry")["open"] == 1


def test_trades_pnl_notes_tags_and_filters(j):
    a = rec(j, "buy", 1, 100, 0)
    b = rec(j, "sell", 1, 110, 1, fee=1)
    assert j.annotate(b, note="took profit", tags="swing,  eth ,")
    assert not j.annotate(999, note="x")
    rows = j.trades()
    assert rows[0]["id"] == a and rows[0]["pnl"] is None and rows[1]["pnl"] == pytest.approx(9)
    assert rows[1]["tags"] == "swing, eth" and rows[1]["note"] == "took profit"
    assert [r["id"] for r in j.trades(tag="eth")] == [b] and not j.trades(tag="nope")
    assert j.summary()["win_rate"] == 1.0 and j.summary()["fees"] == 1


def test_export_lots_per_year_and_long_term(j, tmp_path):
    rec(j, "buy", 1, 100, 0)
    rec(j, "sell", 1, 150, 5)  # closes in 2024
    rec(j, "buy", 1, 100, 10)
    rec(j, "sell", 1, 80, 400)  # held 390 days, closes in 2026
    path = tmp_path / "lots.csv"
    assert j.export_lots(path) == 2
    rows = list(csv.DictReader(path.open()))
    assert [r["year"] for r in rows] == ["2024", "2026"] and [r["term"] for r in rows] == ["short", "long"]
    assert j.export_lots(path, year=2026) == 1
    summary = yearly_summary(j.lots())
    assert summary[0]["gains"] == 50 and summary[1]["losses"] == -20 and summary[1]["long_term"] == -20
    assert j.export_trades(path) == 4
    assert "pnl" in path.read_text().splitlines()[0]


def make_bot(journal, dry_run=False):
    now = pd.Timestamp.now(tz="UTC").floor("1D")
    start = int((now - pd.Timedelta(days=9)).timestamp() * 1000)
    candles = [[start + i * 86_400_000, 100, 100, 100, 100, 1] for i in range(9)]
    algo = Scripted()
    return TradingBot(BinanceBroker(exchange=FakeExchange(candles)), algo, "BTC/USDT", "1d", 100.0,
                      dry_run=dry_run, journal=journal), algo


def test_bot_records_orders_and_dry_runs(j):
    bot, algo = make_bot(j)
    algo.next = 1.0
    bot.step()
    algo.next = 0.0
    bot.step()
    fills = j.fills()
    assert [f["side"] for f in fills] == ["buy", "sell"] and {f["mode"] for f in fills} == {"live"}
    assert fills[0]["symbol"] == "BTC/USDT" and fills[0]["broker"]
    dry, algo = make_bot(j, dry_run=True)
    algo.next = 1.0
    dry.step()
    assert j.fills("dry")[0]["price"] == 100 and len(j.fills("real")) == 2


def test_bot_survives_a_broken_journal(j):
    bot, algo = make_bot(j)
    j.close()
    algo.next = 1.0
    assert bot.step().action == "buy"
    j.__init__(j.path)  # reopen for the fixture's close()


def test_cli_show_note_export(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_JOURNAL", str(tmp_path / "c.sqlite"))
    j = Journal()
    rec(j, "buy", 1, 100, 0)
    fid = rec(j, "sell", 1, 120, 1)
    j.close()
    r = CliRunner()
    assert r.invoke(app, ["journal", "note", str(fid), "--note", "good", "--tags", "a,b"]).exit_code == 0
    assert r.invoke(app, ["journal", "note", "99", "--note", "x"]).exit_code != 0
    out = r.invoke(app, ["journal", "show"])
    assert out.exit_code == 0 and "realised +20.00" in out.output and "good" in out.output
    path = tmp_path / "lots.csv"
    out = r.invoke(app, ["journal", "export", str(path), "--lots", "--year", "2024"])
    assert out.exit_code == 0 and "1 lots" in out.output and path.exists()


# -- fees in the quote currency (#419) -------------------------------------------------------------------

class Exchange:
    """Prices of other assets, as a broker's ticker gives them."""

    name = "binance"

    def __init__(self, **prices):
        self.prices = {k.replace("_", "/"): v for k, v in prices.items()}

    def get_ticker(self, symbol):
        if symbol not in self.prices:
            raise LookupError(f"no market {symbol}")
        return Ticker(symbol, self.prices[symbol])


def bought(raw, symbol="BTC/USDT"):
    return Order("1", symbol, Side.BUY, OrderType.MARKET, 0.5, 100_000.0, OrderStatus.CLOSED, 0.5, T0, raw=raw)


def test_a_fee_in_the_coin_is_booked_at_the_fill_price():
    order = bought({"fee": {"cost": 0.0005, "currency": "BTC"}})
    assert order_fee(Exchange(), order) == pytest.approx(50.0)


def test_a_fee_in_the_quote_currency_is_booked_as_it_is():
    order = bought({"fee": {"cost": 12.5, "currency": "USDT"}})
    assert order_fee(Exchange(), order) == 12.5


def test_a_fee_without_a_currency_is_taken_as_the_quote_currency():
    assert order_fee(Exchange(), bought({"fee": {"cost": 12.5, "currency": None}})) == 12.5


def test_a_fee_in_a_discount_token_is_booked_at_its_price():
    order = bought({"fee": {"cost": 0.05, "currency": "BNB"}})
    assert order_fee(Exchange(BNB_USDT=600.0), order) == pytest.approx(30.0)


def test_a_fee_in_a_token_without_a_price_is_logged_and_not_taken_as_quote(caplog):
    order = bought({"fee": {"cost": 0.05, "currency": "XYZ"}})
    assert order_fee(Exchange(), order) == 0.0
    assert "fee of 0.05 XYZ for BTC/USDT not counted" in caplog.text


def test_fees_in_two_currencies_are_added_up():
    order = bought({"fee": None, "fees": [{"cost": 0.0001, "currency": "BTC"}, {"cost": 0.05, "currency": "BNB"}]})
    assert order_fee(Exchange(BNB_USDT=600.0), order) == pytest.approx(40.0)


def test_a_fee_reported_in_both_fields_counts_once():
    fee = {"cost": 12.5, "currency": "USDT"}
    assert order_fee(Exchange(), bought({"fee": fee, "fees": [fee]})) == 12.5


def test_an_inverse_contracts_fee_is_booked_at_the_fill_price():
    order = bought({"fee": {"cost": 0.0005, "currency": "BTC"}}, symbol="BTC/USD:BTC")
    assert order_fee(Exchange(), order) == pytest.approx(50.0)


def test_a_coin_fee_lowers_the_realised_profit(j):
    j.record_order(bought({"fee": {"cost": 0.0005, "currency": "BTC"}}), Exchange(), mode="live")
    j.record("BTC/USDT", "sell", 0.5, 101_000, mode="live", time=T0 + timedelta(days=1))
    assert j.summary("live")["realised"] == pytest.approx(450.0)  # 0.5 x 1000 - 50


# -- paper order ids that began again after a reset (#419) -----------------------------------------------

def paper_fill(j, symbol, day, order_id="paper-1", broker="paper"):
    return j.record(symbol, "buy", 1, 10, broker=broker, order_id=order_id, time=T0 + timedelta(days=day))


def reopened_ids(j):
    again = Journal(j.path)
    ids = {f["symbol"]: f["order_id"] for f in again.fills()}
    again.close()
    return ids


def test_an_older_paper_fill_with_a_used_id_gets_its_own(j):
    paper_fill(j, "OLD", 0)
    paper_fill(j, "NEW", 1)
    assert reopened_ids(j)["OLD"] == f"paper-1@{int(T0.timestamp() * 1000)}"


def test_the_newest_paper_fill_keeps_the_id_the_other_device_knows(j):
    paper_fill(j, "OLD", 0)
    paper_fill(j, "NEW", 1)
    assert reopened_ids(j)["NEW"] == "paper-1"


def test_paper_fills_with_their_own_ids_are_left_alone(j):
    paper_fill(j, "A", 0, "paper-1")
    paper_fill(j, "B", 1, "paper-2")
    assert reopened_ids(j) == {"A": "paper-1", "B": "paper-2"}


def test_two_fills_of_one_exchange_order_keep_its_id(j):
    paper_fill(j, "A", 0, "77", broker="binance")
    paper_fill(j, "B", 1, "77", broker="binance")
    assert reopened_ids(j) == {"A": "77", "B": "77"}


def test_opening_the_journal_again_changes_nothing_more(j):
    paper_fill(j, "OLD", 0)
    paper_fill(j, "NEW", 1)
    assert reopened_ids(j) == reopened_ids(j)
