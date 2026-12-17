# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The cash account and price fallbacks of the performance page (#309), on made-up data.

``tests/data/scalable`` fixtures are shared with the Android tests; the rows here are written out so
each case reads on its own."""

import pandas as pd
import pytest

from tradebot import portfolio_analytics as pa
from tradebot.brokers.scalable_csv import parse_scalable
from tradebot.ledger import account_inputs, ledger_events

HEADER = "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency\n"


def export(*lines: str) -> list:
    return parse_scalable(HEADER + "\n".join(lines) + "\n")


def row(day, kind, isin="", shares="", price="", amount="", fee="0,00", tax="0,00", status="Executed"):
    asset = "Security" if isin and kind in ("Buy", "Sell", "Security transfer", "Corporate action") else "Cash"
    return f"2025-01-{day:02d};10:00:00;{status};r{day};Some name;{asset};{kind};{isin};{shares};{price};{amount};{fee};{tax};EUR"


def closes(values, start="2025-01-01"):
    return pd.Series(values, index=pd.date_range(start, periods=len(values), freq="D", tz="UTC"), dtype=float)


def fill(day, sym, side, amount, price, fee=0.0):
    return {"time": f"2025-01-{day:02d}T12:00:00+00:00", "symbol": sym, "side": side, "amount": amount,
            "price": price, "fee": fee}


def test_a_thin_listing_is_valued_at_its_trade_price_not_zero_until_its_first_close():
    # the listing has one close, on the last day: before it the old rule valued the position at 0 while the
    # purchases counted as money paid in, a long slide and then a jump (#309)
    fills = [fill(1, "THIN", "buy", 10, 100.0), fill(3, "THIN", "buy", 10, 100.0)]
    thin = pd.Series([100.0], index=pd.DatetimeIndex(["2025-01-10"], tz="UTC"))
    perf = pa.performance(fills, {"THIN": thin})
    assert perf["value"]["total"].iloc[0] == pytest.approx(1000)
    assert perf["value"]["total"].min() == pytest.approx(1000)
    assert perf["twr"].abs().max() < 1e-9, "no dip and no jump"
    assert perf["summary"]["trade_priced"] == []  # the last day has its own close


def test_a_symbol_without_any_price_data_is_kept_at_its_last_trade_price_and_named():
    fills = [fill(1, "NONE", "buy", 2, 50.0), fill(1, "A", "buy", 1, 100.0)]
    perf = pa.performance(fills, {"A": closes([100, 100, 100])})
    assert perf["value"]["total"].iloc[-1] == pytest.approx(200)
    assert perf["summary"]["trade_priced"] == ["NONE"]


def test_a_close_older_than_the_trade_price_does_not_win():
    fills = [fill(1, "A", "buy", 1, 100.0), fill(8, "A", "buy", 1, 200.0)]
    perf = pa.performance(fills, {"A": closes([100, 100], start="2025-01-01")})
    assert perf["value"]["A"].iloc[-1] == pytest.approx(400)  # 2 held x the last trade, 200
    assert "A" in perf["summary"]["trade_priced"]
    assert "A" in perf["summary"]["stale"]


def test_a_sale_kept_as_cash_leaves_the_value_unchanged():
    rows = export(
        row(1, "Deposit", amount="1.000,00"),
        row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
        row(3, "Sell", "DE0000000001", "5", "100,00", "500,00"),
    )
    fills, moves, cash = account_inputs(ledger_events(rows), {"DE0000000001": "AAA"})
    px = closes([100.0] * 5)
    perf = pa.performance(fills, {"AAA": px}, moves=moves, cash=cash)
    total = perf["value"]["total"]
    assert list(total.round(6)) == [1000.0] * 5
    assert perf["value"]["cash"].iloc[-1] == pytest.approx(500)
    assert perf["value"]["AAA"].iloc[-1] == pytest.approx(500)
    assert perf["summary"]["invested"] == pytest.approx(1000), "the sale is not a withdrawal"
    assert perf["twr"].abs().max() < 1e-9


def test_deposits_and_withdrawals_are_the_only_flows():
    rows = export(
        row(1, "Deposit", amount="1.000,00"),
        row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
        row(2, "Deposit", amount="500,00"),
        row(4, "Withdrawal", amount="-200,00"),
    )
    fills, moves, cash = account_inputs(ledger_events(rows), {"DE0000000001": "AAA"})
    perf = pa.performance(fills, {"AAA": closes([100.0, 100.0, 110.0, 110.0])}, moves=moves, cash=cash)
    assert list(perf["flows"]) == [1000.0, 500.0, -200.0]
    assert perf["summary"]["invested"] == pytest.approx(1300)
    assert perf["summary"]["value"] == pytest.approx(1100 + 300)
    assert perf["summary"]["profit"] == pytest.approx(100)
    assert perf["twr"].iloc[-1] == pytest.approx(1600 / 1500 - 1), "the price move of day 3 alone"


def test_the_cash_balance_reconciles_with_fees_taxes_distributions_and_interest():
    rows = export(
        row(1, "Deposit", amount="2.000,00"),
        row(2, "Buy", "DE0000000001", "10", "100,00", "-1.000,00", fee="1,00"),
        row(3, "Sell", "DE0000000001", "4", "110,00", "440,00", fee="1,00", tax="5,00"),
        row(4, "Distribution", "DE0000000001", amount="12,00", tax="3,00"),
        row(5, "Interest", amount="1,00", tax="0,25"),
        row(6, "Taxes", amount="-2,50"),
        row(7, "Fee", amount="-4,99"),
        row(8, "Reinvestment_Distribution", "DE0000000001", "0,1", "100,00", "-10,00"),
        row(9, "Buy", "DE0000000001", "0", "0,00", "0,00", status="Cancelled"),
    )
    cash = account_inputs(ledger_events(rows))[2]
    # 2000 - (1000 + 1) + (440 - 1 - 5) + 12 + (1 - 0.25) - 2.5 - 4.99 - 10
    assert sum(c["amount"] for c in cash) == pytest.approx(
        2000 - 1001 + 434 + 12 + 0.75 - 2.5 - 4.99 - 10)


def test_a_custody_transfer_out_and_back_in_leaves_the_position_alone():
    rows = export(
        row(1, "Deposit", amount="1.000,00"),
        row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
        row(5, "Security transfer", "DE0000000001", "-10", "100,00", "1.000,00"),
        row(6, "Security transfer", "DE0000000001", "10", "100,00", "1.000,00"),
    )
    events = ledger_events(rows)
    assert [e.kind for e in events] == ["deposit", "buy"], "the pair cancels: no move, no flow, no cash"
    fills, moves, cash = account_inputs(events, {"DE0000000001": "AAA"})
    perf = pa.performance(fills, {"AAA": closes([100.0] * 8)}, moves=moves, cash=cash)
    assert perf["value"]["total"].min() == pytest.approx(1000), "not a day at zero"


def test_an_unpaired_transfer_in_is_money_in_kind_and_a_corporate_action_a_plain_move():
    rows = export(
        row(2, "Security transfer", "DE0000000001", "4", "50,00", "200,00"),
        row(3, "Corporate action", "DE0000000002", "-4", "0,00", "0,00"),
        row(3, "Corporate action", "DE0000000003", "4", "0,00", "0,00"),
    )
    events = ledger_events(rows)
    kinds = [(e.kind, e.isin, e.cash) for e in events]
    assert ("deposit", "", 200.0) in kinds and ("buy", "DE0000000001", -200.0) in kinds
    assert ("move", "DE0000000002", 0.0) in kinds and ("move", "DE0000000003", 0.0) in kinds
    _, moves, cash = account_inputs(events, {"DE0000000001": "AAA"})
    assert [m["symbol"] for m in moves] == ["DE0000000002", "DE0000000003"], "an ISIN without ticker is its own symbol"
    assert all(c["external"] for c in cash if c["amount"] > 0)


def test_a_corporate_action_moves_the_quantity_without_cash_or_flow():
    fills = [fill(1, "OLD", "buy", 4, 100.0)]
    moves = [{"time": "2025-01-03T01:00:00+00:00", "symbol": "OLD", "amount": -4.0},
             {"time": "2025-01-03T01:00:00+00:00", "symbol": "NEW", "amount": 4.0}]
    cash = [{"time": "2025-01-01T09:00:00+00:00", "amount": 400.0, "external": True},
            {"time": "2025-01-01T12:00:00+00:00", "amount": -400.0, "external": False}]
    perf = pa.performance(fills, {"OLD": closes([100] * 2), "NEW": closes([100] * 5)}, moves=moves, cash=cash)
    assert perf["value"]["total"].iloc[-1] == pytest.approx(400)
    assert perf["value"]["OLD"].iloc[-1] == 0 and perf["value"]["NEW"].iloc[-1] == pytest.approx(400)
    assert list(perf["flows"]) == [400.0]


SHARES, RIGHTS = "DE0000000001", "DE0000000002"


def _loaded(monkeypatch, rows):
    """``load_account`` on ``rows`` with a fake broker and a resolve that gives every ISIN related
    to the shares the shares' listing ``AAA``, as :func:`tradebot.isin.resolve` does (#314)."""
    from tradebot import portfolio_account
    from tradebot.isin import related_group

    class Broker:
        def transactions(self):
            return rows

        def isin_tickers(self):
            return {}

    def resolve(isins, known, first_trade=None, related=None):
        return {i: "AAA" for i in isins if SHARES in related_group(i, related or {})}

    monkeypatch.setattr("tradebot.brokers.create_broker", lambda name, data=None: Broker())
    return portfolio_account.load_account(["scalable"], resolve=resolve)


def _rights_issue(*later):
    """Shares bought at 20, rights booked in by a corporate action and sold for cents (#387)."""
    return export(row(2, "Deposit", amount="1.000,00"),
                  row(2, "Buy", SHARES, "10", "20,00", "-200,00"),
                  row(10, "Corporate action", RIGHTS, "10", "0,00", "0,00"),
                  row(15, "Sell", RIGHTS, "10", "0,15", "1,50"), *later)


def test_rights_sold_for_cents_do_not_rescale_the_shares_history(monkeypatch):
    # #387: the shares sold later too. The provider halved the closes before the measure. Only the
    # shares' own fills may decide the rebase (x2), not the rights' sale at ~1 % of the close (that
    # made it x~260, a false spike)
    from tradebot.portfolio_prices import rebase_to_fills

    acc = _loaded(monkeypatch, _rights_issue(row(20, "Sell", SHARES, "10", "20,00", "200,00")))
    cents = {f["symbol"] for f in acc.fills if f["price"] < 1}
    assert cents == {RIGHTS}, "the rights keep their ISIN"
    px = closes([10.0] * 9 + [20.0] * 15)  # halved before the 10th
    out, note = rebase_to_fills(px, [f for f in acc.fills if f["symbol"] == "AAA"])
    assert note and "x2.00" in note
    assert out.iloc[0] == pytest.approx(20.0)
    perf = pa.performance(acc.fills, {"AAA": out}, moves=acc.moves, cash=acc.cash)
    assert perf["twr"].abs().max() < 0.01, "no jump on the buy, no drop on the measure"


def test_rights_sold_for_cents_while_the_shares_are_kept_do_not_rescale_them(monkeypatch):
    from tradebot.portfolio_prices import rebase_to_fills

    acc = _loaded(monkeypatch, _rights_issue())  # the shares are never traded again
    assert [f["symbol"] for f in acc.fills] == ["AAA", RIGHTS]
    assert [m["symbol"] for m in acc.moves] == [RIGHTS], "the rights don't double the shares"
    shares = [f for f in acc.fills if f["symbol"] == "AAA"]
    _, note = rebase_to_fills(closes([10.0] * 9 + [20.0] * 15), shares)
    assert note is None, "one fill of the shares: nothing to rebase on"


def test_without_an_export_the_flows_are_the_trades_as_before():
    perf = pa.performance([fill(1, "A", "buy", 1, 100.0)], {"A": closes([100, 110])})
    assert list(perf["flows"]) == [100.0] and perf["summary"]["cash"] is None


def test_cash_is_part_of_the_value_and_the_allocation():
    from tradebot.portfolio import CASH, DividendInfo, Holding, PortfolioSummary
    from tradebot.brokers.base import AssetClass

    h = Holding("AAA", 1.0, 300.0, None, DividendInfo(), AssetClass.STOCK)
    pf = PortfolioSummary([h], cash=100.0)
    assert pf.total_value == pytest.approx(400)
    assert pf.allocation()[CASH] == pytest.approx(0.25)
    assert pf.allocation("asset_class")["cash"] == pytest.approx(0.25)
    assert list(pf.to_frame()["symbol"])[0] == CASH
    assert PortfolioSummary([h]).total_value == pytest.approx(300), "no export: as before"
