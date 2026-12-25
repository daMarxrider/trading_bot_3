# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Euro prices on every day: currency conversion, crypto ETPs priced by their coin, and the data-quality
check of prices against trades (#309). Made-up data."""

import numpy as np
import pandas as pd
import pytest

from tradebot import portfolio_analytics as pa
from tradebot.portfolio_prices import (
    PriceRules,
    entitlement_series,
    price_by_coin,
    to_base,
    underlying_coin,
)
from tradebot.portfolio_quality import check_prices


def series(values, start="2025-01-01", freq="D"):
    idx = pd.date_range(start, periods=len(values), freq=freq, tz="UTC")
    return pd.Series(values, index=idx, dtype=float)


def fill(day, sym, price, amount=1.0, side="buy"):
    return {"time": f"2025-01-{day:02d}T12:00:00+00:00", "symbol": sym, "side": side, "amount": amount,
            "price": price, "fee": 0.0}


def test_pence_are_pounds_and_pounds_are_euros():
    pence = series([1000.0, 1000.0])
    rate = series([0.8, 0.8])  # pounds per euro
    assert list(to_base(pence, "GBp", rate)) == pytest.approx([12.5, 12.5])
    assert list(to_base(series([100.0]), "USD", series([1.25]))) == pytest.approx([80.0])
    assert to_base(series([100.0]), "USD") is None, "no rate: not guessed"
    assert list(to_base(series([5.0]), "EUR")) == [5.0]


def test_the_rate_of_the_day_is_used_and_carried_over_the_weekend():
    close = series([100.0, 100.0, 100.0])
    rate = pd.Series([1.0, 2.0], index=pd.DatetimeIndex(["2025-01-01", "2025-01-03"], tz="UTC"))
    assert list(to_base(close, "USD", rate)) == pytest.approx([100.0, 100.0, 50.0])


def test_a_product_names_its_coin_only_when_unambiguous():
    assert underlying_coin("CoinShares Physical Bitcoin") == "BTC/EUR"
    assert underlying_coin("21Shares Ethereum ETP") == "ETH/EUR"
    assert underlying_coin("Physical Bitcoin and Ethereum ETP") is None
    assert underlying_coin("Crypto Basket Index ETP") is None
    assert underlying_coin("Bitcoin Miners ETF") is None
    assert underlying_coin("Bitcoin Corp") is None, "a company is not a backed product"


def test_the_entitlement_follows_the_slow_decay_of_the_fee():
    days = 120
    coin = series([20000 + 50 * i for i in range(days)])
    ent_true = pd.Series([0.001 * (1 - 0.0005 * i) for i in range(days)], index=coin.index)
    product = (coin * ent_true).where(pd.Series(range(days), index=coin.index) % 7 < 5)  # no weekends
    ent = entitlement_series(product.dropna(), coin)
    assert len(ent) == days
    assert ent.iloc[-1] == pytest.approx(ent_true.iloc[-1], rel=0.02)
    assert ent.iloc[-1] < ent.iloc[40], "dated: it falls with the fee"


def test_the_coin_prices_the_nights_and_the_early_days_of_a_product():
    coin = series([100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 110.0])
    prod = series([1.0] * 9 + [1.1], start="2025-01-01")
    prod = prod.drop(prod.index[7:9])  # missing days
    by = price_by_coin(prod, coin)
    assert by.iloc[8] == pytest.approx(1.0) and by.iloc[9] == pytest.approx(1.1)
    assert len(by) == 10, "every day of the coin"
    assert price_by_coin(series([1.0, 1.0]), coin) is None, "too little overlap to derive an entitlement"


def test_the_setting_off_keeps_the_products_own_price_and_on_prices_by_coin():
    coin = series([100.0] * 10)
    prod = series([1.0] * 10).iloc[:5]
    names = {"ETP": "Some Physical Bitcoin ETP", "MIX": "Physical Bitcoin Ethereum ETP"}
    off = PriceRules(names=names)
    assert len(off.apply("ETP", prod, lambda s: coin)) == 5 and off.notes == {}
    on = PriceRules(names=names, by_coin=True)
    assert len(on.apply("ETP", prod, lambda s: coin)) == 10
    assert on.notes["ETP"] == "priced by BTC/EUR x entitlement"
    on.apply("MIX", prod, lambda s: coin)
    assert on.notes["MIX"] == "own price: its underlying is not unambiguous"
    on.apply("ETP", prod, lambda s: None)
    assert on.notes["ETP"] == "own price: no BTC/EUR history"


def test_a_quote_in_a_currency_without_a_rate_is_not_used():
    rules = PriceRules(currency_of=lambda s: "USD", fx=lambda c: None)
    assert rules.apply("X", series([1.0, 2.0]), lambda s: None) is None
    assert "USD" in rules.notes["X"]


def test_analyse_converts_and_notes():
    pf = type("S", (), {"holdings": []})()
    rules = PriceRules(currency_of=lambda s: "USD", fx=lambda c: series([2.0] * 4))
    out = pa.analyse(lambda s: series([200.0] * 4), pf, [fill(1, "X", 100.0)], rules=rules)
    assert out["performance"]["value"]["X"].iloc[-1] == pytest.approx(100.0)
    assert out["quality"] == [] or all(q.ok for q in out["quality"])


def test_the_quality_check_names_each_kind_of_problem():
    fills = [fill(2, "OK", 100.0), fill(2, "LATE", 100.0), fill(2, "PENCE", 5.0),
             fill(2, "NONE", 10.0), fill(2, "GAP", 100.0)]
    gap = series([100.0] * 3 + [100.0] * 3, start="2025-01-01")
    gap.index = pd.DatetimeIndex(list(gap.index[:3]) + [i + pd.Timedelta(days=20) for i in gap.index[3:]])
    closes = {"OK": series([100.0] * 30), "LATE": series([100.0] * 5, start="2025-01-20"),
              "PENCE": series([500.0] * 30), "GAP": gap}
    res = {q.symbol: q for q in check_prices(fills, closes, end="2025-01-30", currencies={"PENCE": "GBp"})}
    assert res["OK"].ok
    assert any("starts 2025-01-20" in i for i in res["LATE"].issues)
    assert any("off that day's close" in i for i in res["PENCE"].issues) and res["PENCE"].deviation > 0.9
    assert any("quoted in GBp" in i for i in res["PENCE"].issues)
    assert any("no price history" in i for i in res["NONE"].issues)
    assert any("gap of 21 days" in i for i in res["GAP"].issues) and res["GAP"].max_gap_days == 21
    assert not any("stale" in i for i in res["GAP"].issues)
    assert [q.ok for q in check_prices(fills, closes, end="2025-01-30")][-1] is True, "problems come first"


# -- a provider's rewritten history against the broker's fills ----------------------------------------------------------


def _recapitalised(days=60, step_at=40):
    """Closes that were scaled down before a capital measure (x0.5 until ``step_at``), then jump to the
    real price level, as Yahoo shows a history it adjusted without a split on record."""
    return series([5.0 + 0.01 * i if i < step_at else 10.0 + 0.01 * i for i in range(days)])


def _late(price):
    return {**fill(1, "X", price), "time": "2025-02-18T12:00:00+00:00"}


def test_a_history_adjusted_by_the_provider_is_made_continuous_with_the_fills():
    from tradebot.portfolio_prices import rebase_to_fills

    close = _recapitalised()
    fills = [fill(5, "X", 10.1), fill(1, "X", 10.0), _late(10.5)]  # early fills: twice the close; late: on it
    out, note = rebase_to_fills(close, fills)
    assert out.iloc[0] == pytest.approx(10.0, rel=0.01)
    assert out.iloc[39] == pytest.approx(10.78, rel=0.01)
    assert out.iloc[45] == pytest.approx(close.iloc[45]), "the latest run is the reference"
    assert note and "2025-02-10" in note


def test_fills_off_the_close_without_a_break_in_the_closes_change_nothing():
    from tradebot.portfolio_prices import rebase_to_fills

    close = series([10.0 + 0.01 * i for i in range(60)])
    out, note = rebase_to_fills(close, [fill(5, "X", 13.0), _late(10.4)])  # one bad quote
    assert note is None
    assert list(out) == list(close)


def test_a_break_against_the_direction_of_the_fills_is_not_used():
    from tradebot.portfolio_prices import rebase_to_fills

    close = series([10.0 if i < 40 else 5.0 for i in range(60)])  # steps down, the fills say up
    _, note = rebase_to_fills(close, [fill(5, "X", 20.0), _late(5.0)])
    assert note is None


def test_one_fill_far_off_the_close_between_fills_that_agree_is_no_break():
    # #387: the closes double on day 20 and the fills before and after sit on them; one fill in
    # between at ten times the close (a booking at a nominal or wrong price) must not rescale the
    # history before the step
    from tradebot.portfolio_prices import rebase_to_fills

    close = series([10.0 if i < 19 else 20.0 for i in range(30)])
    fills = [fill(3, "X", 10.0), fill(10, "X", 100.0), fill(25, "X", 20.0)]
    out, note = rebase_to_fills(close, fills)
    assert note is None
    assert list(out) == list(close)


def _halved():
    """Closes at half the real level until day 20 (a provider-adjusted history)."""
    return series([5.0 if i < 19 else 10.0 for i in range(30)])


def test_a_lone_fill_far_outside_both_neighbours_is_no_break_even_when_they_differ():
    # #387, the real shape: buy at 2x the adjusted close, rights booked at ~1 % of it, sell on it.
    # The rebase is the buy's and the sale's (x2), not the cents' (x266)
    from tradebot.portfolio_prices import rebase_to_fills

    fills = [fill(3, "X", 10.0), fill(10, "X", 0.0375), fill(25, "X", 10.0)]
    _, note = rebase_to_fills(_halved(), fills)
    assert note and "x2.00" in note


def test_a_lone_last_fill_far_off_is_no_break():
    from tradebot.portfolio_prices import rebase_to_fills

    close = _halved()
    fills = [fill(3, "X", 10.0), fill(5, "X", 10.0), fill(25, "X", 0.075)]
    out, note = rebase_to_fills(close, fills)
    assert note is None
    assert list(out) == list(close)


def test_a_lone_fill_between_its_neighbours_is_a_real_step():
    # two measures: the history is a quarter, then half, then the real level; the middle fill is
    # alone but lies between the others, so both breaks are kept
    from tradebot.portfolio_prices import rebase_to_fills

    close = series([2.5 if i < 9 else 5.0 if i < 19 else 10.0 for i in range(30)])
    fills = [fill(3, "X", 10.0), fill(15, "X", 10.0), fill(25, "X", 10.0)]
    out, note = rebase_to_fills(close, fills)
    assert note and note.count("x2.00") == 2, "x2 at each step"
    assert out.iloc[0] == pytest.approx(10.0)


def test_one_early_buy_against_a_history_scaled_six_times_is_rebased():
    # a real provider adjustment beyond 5x with one buy before it: the buy is no outlier (#387)
    from tradebot.portfolio_prices import rebase_to_fills

    close = series([10.0 / 6 if i < 19 else 10.0 for i in range(30)])
    out, note = rebase_to_fills(close, [fill(3, "X", 10.0), fill(25, "X", 10.0)])
    assert note and "x6.00" in note
    assert out.iloc[0] == pytest.approx(10.0)


def test_analyse_rebases_and_says_so():
    class Summary:
        holdings: list = []

    out = pa.analyse(lambda s: _recapitalised(), Summary(), [fill(5, "X", 10.0), _late(10.5)])
    assert "scaled" in out["price_notes"]["X"]
    assert out["quality"][0].deviation < 0.1


class _RateEngine:
    def __init__(self, asked):
        self.asked = asked

    def get_ohlc(self, symbol, tf, **kw):
        self.asked.append(symbol)
        return pd.DataFrame({"close": series([160.0] * 10)})


def test_journal_fills_in_euros_are_valued_in_euros_not_in_the_listings_yen(monkeypatch):
    # #345: without a transactions export no rules were built, so a Tokyo share bought at 20 EUR
    # was valued at its 3200 JPY close, and the time-weighted return jumped by hundreds of percent
    from tradebot.portfolio_account import Account, price_rules

    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "JPY")
    asked = []
    rules = price_rules(_RateEngine(asked), Account().names)
    close = series([3200.0] * 10)
    euros = rules.apply("XYZ.T", close, lambda s: None)
    assert euros.round(6).unique().tolist() == [20.0]
    assert asked == ["EURJPY=X"]
    fills = [fill(2, "XYZ.T", 20.0, amount=100)]
    value = pa.value_history(fills, {"XYZ.T": euros})["total"]
    twr = pa.time_weighted_return(value, pa.cash_flows(fills))
    assert abs(twr.iloc[-1]) < 1e-9, "a flat price is no return"


def test_a_pair_and_its_fills_are_converted_from_its_quote_without_asking_yahoo(monkeypatch):
    # #347: BTC/USDT is quoted and booked in USDT, which counts as USD
    from tradebot.portfolio_account import price_rules

    def no(sym, ask):
        raise AssertionError(f"asked for the currency of {sym}")

    monkeypatch.setattr("tradebot.symbols.kept_currency", no)

    class Usd:
        def get_ohlc(self, symbol, tf, **kw):
            assert symbol == "EURUSD=X"
            return pd.DataFrame({"close": series([1.25] * 5)})

    rules = price_rules(Usd(), {}, base="EUR")
    assert list(rules.apply("BTC/USDT", series([60000.0] * 5), lambda s: None)) == [48000.0] * 5
    [f] = rules.fills([{**fill(2, "BTC/USDT", 60000.0), "broker": "binance"}])
    assert f["price"] == 48000.0


class _Fx:
    """Yahoo's ``<base><code>=X``: units of ``code`` per one ``base``."""

    def __init__(self, base, **per_base):
        self.base, self.per_base, self.asked = base, per_base, []

    def get_ohlc(self, symbol, tf, **kw):
        self.asked.append(symbol)
        code = symbol[len(self.base):-2]
        return pd.DataFrame({"close": series([self.per_base[code]] * 40, start="2024-12-01")})


def test_the_portfolio_currency_is_the_setting_and_euros_without_one(monkeypatch):
    from tradebot import config

    for given, want in [({}, "EUR"), ({"currency": "usd"}, "USD"), ({"currency": "XYZ"}, "EUR")]:
        monkeypatch.setattr(config, "load_config", lambda g=given: {"portfolio": g})
        assert config.portfolio_currency() == want


def test_everything_is_converted_into_the_chosen_currency(monkeypatch):
    from tradebot.portfolio_account import price_rules

    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "JPY")
    fx = _Fx("USD", EUR=0.8, JPY=150.0)
    rules = price_rules(fx, {}, base="USD")
    close = rules.apply("XYZ.T", series([3000.0] * 5), lambda s: None)
    assert list(close) == pytest.approx([20.0] * 5), "yen close in dollars"
    [f] = rules.fills([{**fill(2, "XYZ.T", 16.0), "broker": "scalable", "fee": 0.8}])
    assert (f["price"], f["fee"]) == pytest.approx((20.0, 1.0)), "booked in euros, now dollars"
    [c] = rules.cash([{"time": "2025-01-02T00:00:00+00:00", "amount": 80.0, "external": True}])
    assert c["amount"] == pytest.approx(100.0)
    assert rules.amount(4.0, "EUR") == pytest.approx(5.0)
    assert rules.amount(4.0, "USDT") == 4.0 and rules.amount(4.0, "USD") == 4.0
    assert rules.booked_in("wallet:ETH") == "EUR" and rules.quote_of("wallet:ETH") == "EUR"


def test_an_amount_without_a_rate_is_not_guessed():
    from tradebot.portfolio_prices import PriceRules

    rules = PriceRules(fx=lambda unit: None, base="USD")
    assert rules.amount(10.0, "EUR") is None
    [f] = rules.fills([{**fill(2, "X", 10.0), "broker": "scalable"}])
    assert f["price"] == 10.0 and "no exchange rate" in rules.notes["X"]


def test_holdings_are_valued_in_the_portfolio_currency(monkeypatch):
    from tradebot.core.models import AssetClass, Position
    from tradebot.portfolio import DividendInfo
    from tradebot.portfolio_account import price_rules, value_holdings

    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "JPY")
    fx = _Fx("USD", EUR=0.8, JPY=150.0)

    class Engine(_Fx):
        def latest_price(self, sym):
            return {"XYZ.T": 3000.0, "BTC/USDT": 50000.0}[sym]

    engine = Engine("USD", EUR=0.8, JPY=150.0)
    rules = price_rules(engine, {}, base="USD")
    positions = {"scalable": [Position("XYZ.T", 10, 16.0)],
                 "binance": [Position("BTC", 1, 40000.0, AssetClass.CRYPTO)]}
    pf = value_holdings(positions, engine, rules, describe=lambda s: ("", ""),
                        dividends=lambda s: DividendInfo(30.0, 15.0))
    jp, btc = pf.holdings
    assert (jp.price, jp.avg_cost) == pytest.approx((20.0, 20.0))
    assert jp.dividends.forward_annual == pytest.approx(0.2)
    assert jp.current_yield == pytest.approx(0.01), "both in dollars"
    assert (btc.price, btc.avg_cost) == (50000.0, 40000.0), "USDT is dollars already"
    assert fx.asked == []


# -- one portfolio at several brokers, with stablecoins and gaps (#418) ----------------------------------

class _Quotes:
    def __init__(self, **prices):
        self.prices = {k.replace("_", "/"): v for k, v in prices.items()}

    def latest_price(self, symbol):
        if symbol not in self.prices:
            raise LookupError(f"no quote for {symbol}")
        return self.prices[symbol]


def _valued(positions, rates, **prices):
    from tradebot.portfolio import DividendInfo
    from tradebot.portfolio_account import value_holdings
    from tradebot.portfolio_prices import PriceRules

    rules = PriceRules(currency_of=lambda s: {"PNC": "GBp"}.get(s, "USD"), base="EUR",
                       fx=lambda unit: series([rates[unit]] * 60) if unit in rates else None)
    pf = value_holdings(positions, _Quotes(**prices), rules, describe=lambda s: ("", ""),
                        dividends=lambda s: DividendInfo())
    return pf, rules


def _held(symbol, quantity, cost=None, crypto=False):
    from tradebot.core.models import AssetClass, Position

    return Position(symbol, quantity, cost, asset_class=AssetClass.CRYPTO if crypto else AssetClass.STOCK)


def test_a_stablecoin_is_worth_a_dollar_in_the_portfolio_currency():
    pf, _ = _valued({"binance": [_held("USDT", 10_000, 1.0, crypto=True)]}, {"USD": 1.25})
    [h] = pf.holdings
    assert (h.value, h.cost) == pytest.approx((8000.0, 8000.0))


def test_a_stablecoin_in_a_dollar_portfolio_is_worth_one():
    from tradebot.portfolio import build_portfolio

    def no_price(symbol):
        raise AssertionError(f"asked for the price of {symbol}")

    assert build_portfolio([_held("USDC", 50, crypto=True)], no_price).total_value == 50.0


def test_another_coin_is_not_worth_a_dollar():
    pf, _ = _valued({"binance": [_held("SOL", 2, crypto=True)]}, {"USD": 1.25}, SOL_USDT=150.0)
    assert pf.total_value == pytest.approx(240.0)  # 300 USD


def test_a_stablecoin_without_a_dollar_rate_is_named_not_counted():
    pf, _ = _valued({"binance": [_held("USDC", 10_000, crypto=True)]}, {})
    assert pf.holdings == [] and pf.total_value == 0
    assert "no EUR rate for USD" in pf.missing["USDC"]


def test_a_holding_without_a_price_is_named():
    pf, _ = _valued({"scalable": [_held("AAA", 1), _held("GONE", 5)]}, {"USD": 1.25}, AAA=100.0)
    assert pf.missing_note == "No price for GONE: left out of the total."


def test_a_holding_with_a_price_is_not_reported_missing():
    pf, _ = _valued({"scalable": [_held("AAA", 1)]}, {"USD": 1.25}, AAA=100.0)
    assert (pf.missing, pf.missing_note) == ({}, "")


@pytest.fixture
def two_brokers():
    """AAA at two brokers (10 and 30 shares) beside 10 BBB, all at 100 USD."""
    return _valued({"scalable": [_held("AAA", 10), _held("BBB", 10)], "traderepublic": [_held("AAA", 30)]},
                   {"USD": 1.25}, AAA=100.0, BBB=100.0)


def _noisy_closes():
    rng = np.random.default_rng(1)
    return {s: series(100 * np.cumprod(1 + rng.normal(0, 0.01, 60))) for s in ("AAA", "BBB")}


def test_the_allocation_adds_up_a_symbol_at_two_brokers(two_brokers):
    assert two_brokers[0].allocation().to_dict() == pytest.approx({"AAA": 0.8, "BBB": 0.2})


def test_each_brokers_row_keeps_its_own_weight(two_brokers):
    assert two_brokers[0].to_frame()["weight"].tolist() == pytest.approx([0.2, 0.2, 0.6])


def test_the_risk_weights_add_up_a_symbol_at_two_brokers(two_brokers):
    pf, rules = two_brokers
    out = pa.analyse(_noisy_closes().__getitem__, pf, [], rules=rules)
    assert out["risk"]["weight"].to_dict() == pytest.approx({"AAA": 0.8, "BBB": 0.2})


def test_rebalancing_sells_from_the_sum_of_both_brokers(two_brokers):
    pf, rules = two_brokers
    out = pa.analyse(_noisy_closes().__getitem__, pf, [], targets={"AAA": 0.5, "BBB": 0.5}, rules=rules)
    trades = out["rebalance"].set_index("symbol")["trade_value"].to_dict()
    assert trades == pytest.approx({"AAA": -1200.0, "BBB": 1200.0})  # 3200 and 800 EUR to 2000 each


def test_a_target_not_held_yet_is_bought_at_its_price_in_the_portfolio_currency():
    pf, rules = _valued({"scalable": [_held("AAA", 10)]}, {"USD": 1.25, "GBP": 0.8}, AAA=100.0)  # 800 EUR
    closes = {"AAA": series([100.0] * 60), "PNC": series([2000.0] * 60), "USX": series([50.0] * 60)}
    out = pa.analyse(closes.__getitem__, pf, [], targets={"AAA": 0.5, "PNC": 0.25, "USX": 0.25}, rules=rules)
    quantity = out["rebalance"].set_index("symbol")["quantity"]
    assert quantity["PNC"] == pytest.approx(200 / 25.0), "2000 pence are 25 EUR"
    assert quantity["USX"] == pytest.approx(200 / 40.0), "50 USD are 40 EUR"
    assert quantity["AAA"] == pytest.approx(-400 / 80.0), "a holding's price is in euros already"


def test_a_target_quoted_in_the_portfolio_currency_is_not_converted():
    from tradebot.portfolio_prices import PriceRules

    pf, _ = _valued({"scalable": [_held("AAA", 10)]}, {"USD": 1.25}, AAA=100.0)  # 800 EUR
    rules = PriceRules(currency_of=lambda s: "EUR", base="EUR")
    out = pa.analyse(lambda s: series([50.0] * 60), pf, [], targets={"AAA": 0.5, "EURO": 0.5}, rules=rules)
    assert out["rebalance"].set_index("symbol")["quantity"]["EURO"] == pytest.approx(8.0)


def test_a_target_whose_currency_has_no_rate_gets_no_share_count():
    pf, rules = _valued({"scalable": [_held("AAA", 10)]}, {"USD": 1.25}, AAA=100.0)
    closes = {"AAA": series([100.0] * 60), "PNC": series([2000.0] * 60)}
    out = pa.analyse(closes.__getitem__, pf, [], targets={"AAA": 0.5, "PNC": 0.5}, rules=rules)
    assert np.isnan(out["rebalance"].set_index("symbol")["quantity"]["PNC"])
