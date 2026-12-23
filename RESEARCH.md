# Research: strategies, indicators and signals

What we found in papers, what we built from it, and how it did when we tested it ourselves. Rejected ideas are listed
too, so nobody tests them again by accident. State: 23 December 2026. Not financial advice.

## In short

* **Nothing here is a proven money maker.** In the last five years no new strategy has a statistically significant edge
  over simply holding less of the same market.
* **Internal Bar Strength (buy weak closes) is the strongest find, but weaker than it looks.** It passes our main test on
  stock indices only because of the years before 2014, which the paper was built on. Since then the edge is a third as
  large (t = 2.1), does not pass, and rests partly on China. It needs fills *at the close* and costs of about 5 bp per
  side or less. On crypto, bonds and commodities it lost money.
* **The Donchian ensemble looks good on crypto** (Sharpe 1.26 against 0.80 for holding, less than half the drawdown), but
  it does not pass the correction for multiple tests, and the existing `sma_cross` did about as well.
* **Our own idea, `timed_trend`, beats the ensemble on stock indices** (Sharpe 0.54 against 0.29) and changes little
  elsewhere. Against simply holding less, it has shown nothing since 2014 (t = 0.3).

## What is in the app now

| Name | Kind | Does | Use it for |
|---|---|---|---|
| `ibs_reversion` | strategy | buys a close in the bottom fifth of the candle, sells a close in the top fifth | daily candles of stock indices, traded at the close |
| `donchian_ensemble` | strategy | average of nine breakout models (5 to 360 candles) | trend following without choosing one window |
| `timed_trend` | strategy | the ensemble, adding only on weak closes and reducing only on strong ones | the same, on stock indices |
| `ibs` | indicator | place of the close in the candle's range, 0 to 1; alerts `weak`, `strong` | entries, Scanner |
| `trend_tstat` | indicator | t-statistic of a line through the log price, and its R²; alerts `up`, `down` | trend filter |
| `ma_distance` | indicator | short average relative to the long one (21 and 200) | trend strength, ranking |
| `yang_zhang` | indicator | volatility per candle from open, high, low and close | a steadier volatility estimate |

The desktop app and the command line have all of these; the Android app does not yet.

The indicators work in combos, for example weak closes only in a clear uptrend (an example, not tested here):

```sh
tradebot backtest SPY combo --entry "ibs < 0.2 & trend_tstat.up" --exit "ibs > 0.8"
```

## How we tested

`scripts/strategy_study.py` prints our own numbers below (for the same download of the prices):

```sh
PYTHONPATH=src python scripts/strategy_study.py --cache DIR            # the study
PYTHONPATH=src python scripts/strategy_study.py --cache DIR --checks   # trying to break the results
```

* **Fixed before the first run:** the 7 rules, markets, costs, parameters and how to judge. Nothing was fitted. The
  parameters come from the sources or are common variants of them. The checks further down were added after seeing the
  first results.
* **Markets:** 10 stock index ETFs, 7 other ETFs (gold, silver, bonds, commodities, oil, dollar), 7 cryptocurrencies.
  Daily candles from Yahoo Finance, dividends included. Each group is one equally weighted portfolio.
* **Costs:** 5 bp per side for ETFs, 15 bp for crypto. Idle cash earns nothing. Orders fill at the close of the candle
  that gives the signal, as in the app's backtests.
* **Judgement:** alpha against holding the same group. This asks whether a strategy beats holding *less* of the market,
  which any strategy that is often in cash otherwise seems to do. One-sided tests with Newey-West
  t-statistics, and Holm's correction for the 21 tests (7 rules on 3 groups).

## Results

Whole period, after costs. "Holm p" below 0.05 passes. "Turnover" is how often the capital is traded per year.

**Stock indices** (August 1997 to December 2026)

| Strategy | CAGR | Sharpe | Max drawdown | Turnover | Alpha | t | Holm p |
|---|---|---|---|---|---|---|---|
| buy & hold | 7.0% | 0.43 | 59% | | | | |
| `ibs_reversion` | 13.3% | 1.03 | 22% | 59 | 8.9% | 6.3 | **< 0.001** |
| hold except after strong closes (IBS > 0.8) | 10.2% | 0.65 | 35% | 103 | 4.5% | 3.4 | **0.007** |
| `timed_trend` | 3.9% | 0.54 | 16% | 9 | 1.8% | 2.1 | 0.33 |
| trend t-statistic > 2 | 5.4% | 0.50 | 28% | 1 | 2.4% | 1.7 | 0.66 |
| momentum over 1, 3 and 12 months | 3.7% | 0.40 | 33% | 14 | 0.9% | 0.8 | 1 |
| turn of the month | 3.0% | 0.39 | 26% | 24 | 1.8% | 1.3 | 1 |
| `donchian_ensemble` | 1.9% | 0.29 | 26% | 11 | -0.1% | -0.1 | 1 |

The two that pass owe it to the time before the research was published. The same strategies, split:

| Strategy | Alpha before 2014 (t) | Alpha since 2014 (t) |
|---|---|---|
| `ibs_reversion` | 12.7% (6.6) | 4.2% (2.1); without China (FXI) 3.1% (1.5) |
| hold except after strong closes | 9.0% (5.0) | -1.1% (-0.6); without any costs 4.0% (2.0) |
| `timed_trend` | 2.9% (2.3) | 0.3% (0.3) |

Even "since 2014" is not unseen data for us: we had read Quantpedia's test of the same idea on mostly the same ETFs up to
2026 before choosing it.

**Bonds, metals, commodities, dollar** (April 2006 to December 2026)

| Strategy | CAGR | Sharpe | Max drawdown | Alpha | t | Holm p |
|---|---|---|---|---|---|---|
| buy & hold | 4.9% | 0.47 | 37% | | | |
| `timed_trend` | 3.4% | 0.60 | 11% | 1.6% | 1.8 | 0.55 |
| `donchian_ensemble` | 3.3% | 0.59 | 10% | 1.5% | 1.7 | 0.66 |
| momentum over 1, 3 and 12 months | 3.6% | 0.50 | 18% | 1.0% | 1.0 | 1 |
| trend t-statistic > 2 | 3.4% | 0.46 | 27% | 1.0% | 0.8 | 1 |
| turn of the month | 0.7% | 0.16 | 19% | -0.3% | -0.3 | 1 |
| `ibs_reversion` | -1.1% | -0.11 | 50% | -3.3% | -3.1 | 1 |
| hold except after strong closes | -1.9% | -0.14 | 62% | -5.6% | -6.0 | 1 |

**Crypto** (November 2018 to December 2026)

| Strategy | CAGR | Sharpe | Max drawdown | Alpha | t | Holm p |
|---|---|---|---|---|---|---|
| buy & hold | 37.1% | 0.80 | 80% | | | |
| `donchian_ensemble` | 42.1% | 1.26 | 36% | 21.3% | 2.6 | 0.08 |
| `timed_trend` | 40.9% | 1.23 | 37% | 19.8% | 2.6 | 0.08 |
| `sma_cross` (already in the app) | 56.0% | 1.19 | 52% | 27.0% | 2.5 | not tested |
| momentum over 1, 3 and 12 months | 43.8% | 1.05 | 53% | 16.4% | 1.9 | 0.50 |
| turn of the month | 21.7% | 0.83 | 51% | 14.6% | 1.6 | 0.67 |
| trend t-statistic > 2 | 28.2% | 0.77 | 57% | 7.7% | 0.7 | 1 |
| hold except after strong closes | 9.7% | 0.46 | 87% | -17.7% | -2.3 | 1 |
| `ibs_reversion` | -4.6% | 0.13 | 75% | -23.6% | -2.5 | 1 |

**The last five years** are much weaker on stock indices and crypto: `ibs_reversion` on stock indices t = 0.6, both ensembles on crypto
t = 0.9 and 0.5, and holding except after strong closes *lost* to holding (t = -2.5).

### Trying to break `ibs_reversion`

Stock indices since 2014, the year after the paper came out:

| Costs per side | Filled at the close: Sharpe (t) | Filled at the next open: Sharpe (t) |
|---|---|---|
| 0 bp | 1.08 (3.4) | 0.63 (1.5) |
| 5 bp | 0.81 (2.1) | 0.36 (-0.3) |
| 10 bp | 0.53 (0.7) | 0.09 (-2.0) |
| 20 bp | -0.02 (-2.2) | -0.45 (-5.7) |

* **Execution decides.** The signal needs the closing price, so a live order has to go in moments before the close, on a
  price that is almost final. An order after the close misses the edge.
* **One market matters a lot.** All ten markets have a positive alpha, but only China (FXI, t = 3.9) stands out alone; the
  next are EEM (1.80) and EWG (1.55).
* **The parameters are not a lucky pick.** All 12 settings we tried, ours included, have a positive alpha; t ranges from 0.1 to 3.0.
  Lower entries (0.1) did best. We keep 0.2, because changing it now would be fitting.
* The old years are probably flattered: closing prices of thinly traded ETFs in the 1990s were often stale. We did not
  test this.

### Trying to break the ensembles

* On crypto the next open is practically the previous close, so that check says nothing there. On stock indices `timed_trend`
  falls to 0.45, still above the plain ensemble's 0.38 at the same fill.
* `timed_trend` with a split of 0.3 or 0.7 instead of 0.5: Sharpe 0.54 on stock indices both times.
* Half or double channel lengths on crypto: Sharpe 1.19 and 1.22. On stock indices the fast version is useless (0.09).

## The sources

"Read" says how much of a source we could read; where it is only the abstract, the rule comes from there or from
secondary descriptions.

**Internal Bar Strength.** Pagonidis (2013), [The IBS Effect](https://www.naaim.org/wp-content/uploads/2014/04/00V_Alexander_Pagonidis_The-IBS-Effect-Mean-Reversion-in-Equity-ETFs-1.pdf);
Quantpedia (December 2026), [13 years later](https://quantpedia.com/buy-the-panic-skip-the-euphoria-the-internal-bar-strength-effect-thirteen-years-later-2013-2026/)
and [calendar and trend filters](https://quantpedia.com/the-internal-bar-strength-effect-revisited-ii-calendar-and-trend-robustness-of-the-ibs-after-2013/).
Read: both Quantpedia articles in full, the paper only through them.
IBS = (close - low) / (high - low). Quantpedia finds that buying below 0.1 for one day still works after 2013 (Sharpe 1.11
against 0.54 for holding), while shorting strong closes does not, so our strategy is not built for shorting. Their
numbers have no costs. We hold until a strong close instead of for exactly one day, and use 0.2 and 0.8
instead of 0.1 and 0.9. That is a common variant, not the paper's rule. Their finding that skipping strong closes beats holding
holds in our data since 2014 without costs, but not with 5 bp per side.

**Donchian ensemble.** Zarattini, Pagani & Barbon (2025), [Catching Crypto Trends](https://papers.ssrn.com/sol3/papers.cfm?abstract_id=5209907).
Read: the rules and the Bitcoin results. Nine models (5, 10, 20, 30, 60, 90, 150, 250, 360 days): in at the highest close
of the window, out at a close on or below a stop that follows the channel's middle upwards. The paper reports a Sharpe of
1.58 on Bitcoin before costs (its Table 1), with positions sized by volatility (25% a year, up to 2x); in the app, add `--sizing vol` (which
never goes above 1x). One simplification: the paper never lowers the stop, ours is simply the middle of the previous candle's
channel. Over all nine models and all 24 markets the two
disagreed on 15 of 1,208,385 candles, all in the 5-day model.

**Trend significance.** Baltas & Kosowski (2015/2020), [Demystifying Time-Series Momentum](https://papers.ssrn.com/sol3/papers.cfm?abstract_id=2140091).
Read: a [detailed summary](https://ideas.finetiqsystems.com/en/papers/demystifying-time-series-momentum/), which the
figures here come from, not the paper. Being in the market only when the trend's t-statistic is beyond 2 cut turnover by two thirds at
about the same Sharpe (0.99 against 1.04). We see the same: under one round trip a year and no better return. It ships as
an indicator, because `trend_tstat.up` in a combo is already the whole strategy. The paper does not say how many
Newey-West lags it uses; we use the common rule 4(n/100)^(2/9).

**Yang-Zhang volatility.** Same paper: volatility from open, high, low and close cuts turnover by 8% to 13% at the same
Sharpe. So it saves trades and does not add return.

**Moving average distance.** Avramov, Kaplanski & Subrahmanyam (2021), [Moving average distance as a predictor of equity returns](https://onlinelibrary.wiley.com/doi/10.1002/rfe.1118).
Read: the abstract. Stocks whose 21-day average is far above their 200-day average did better *than other stocks*. That is
a ranking across many stocks, so we ship the indicator and did not test it as a strategy for a single market.

**Momentum over several horizons.** Hurst, Ooi & Pedersen, [A Century of Evidence on Trend-Following Investing](https://papers.ssrn.com/sol3/papers.cfm?abstract_id=2993026).
Read: the description of the method. 1, 3 and 12 months, equally weighted. Their evidence is a portfolio of 67 futures
markets, long and short; long-only on a few ETFs it showed nothing. Huang, Li, Wang & Zhou (2020), *Time series momentum:
is it there?*, doubt the effect for single markets too. **Rejected.**

**Turn of the month.** McConnell & Xu (2008); Kayacetin (2026), [Infrequent rebalancing, risk deferral, and equity returns](https://ideas.repec.org/a/eee/intfin/v109y2026ics1042443126000259.html).
Read: the abstracts. The last trading day and the first three of the next month: 10 bp a day against 0 on other days, in 30
countries. In our ETFs since 2009 the alpha after costs was 0.3% a year (t = 0.1). **Rejected.**

## Looked at and left out

| Idea | Why |
|---|---|
| Trended Momentum ([Cai, Li & Keasey](https://papers.ssrn.com/sol3/papers.cfm?abstract_id=4740445)) | picks winners among thousands of stocks by how straight their trend is; `trend_tstat.r2` is that measure, but testing it needs a universe including delisted stocks |
| Overnight against daytime returns ([Lou, Polk & Skouras 2019](https://www.sciencedirect.com/science/article/pii/S0304405X19300650)) | also across stocks, and needs two trades a day |
| Volatility-managed portfolios | the app has volatility sizing; [later work](https://www.sciencedirect.com/science/article/abs/pii/S1386418123000551) finds that the gain on equity factors has disappeared |
| Machine learning on hourly Bitcoin ([2026 study](https://papers.ssrn.com/sol3/papers.cfm?abstract_id=6795938)) | only seen in search results; would need its own project |

## What these tests cannot tell

* The cryptocurrencies are ones that are still large today. Coins that died are missing, which flatters every crypto
  number, including holding.
* The crypto period is eight years with two big bull markets. That is little evidence.
* The ETFs within a group move together, so ten markets are far fewer than ten independent tests.
* The Donchian paper came out in 2025, so there is only about a year of data its authors could not have seen (t = 0.0 on
  crypto).
* Real spreads near the close, taxes and order sizes are not modelled. For taxes, `ibs_reversion` is the worst case: it
  trades about 59 times its capital per year.

## Next ideas

1. Paper-trade `ibs_reversion` and `timed_trend` on stock indices from now on: the only truly unseen data.
2. A ranking backtest across many stocks for `ma_distance` and `trend_tstat.r2`, once there is price data that includes
   delisted stocks.
3. Volatility sizing counts 365 days a year for daily stock candles instead of 252
   (`algorithms/sizing.py`, `periods_per_year`), so it overstates their volatility by about 20% and buys too little.
   Found while reading the code; not changed here.
