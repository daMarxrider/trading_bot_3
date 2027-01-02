# Portfolio

The **💼 Portfolio** page shows what you hold at one or more brokers in these tabs: **Holdings** (total equity, gain,
allocation donuts by holding and by type: stocks, ETFs and funds, crypto; the holdings table), **Dividends** (income, dividends received and
the upcoming ex-dates) **Analytics** and **X-ray** (the companies inside your
funds). The terminal twins are `tradebot portfolio`, `tradebot dividends` and
`tradebot portfolio-analytics`.

## Using the page

1. Tick the **brokers** to include (one checkbox per registered broker). Those that are set up are ticked already. The
   page needs their credentials or holdings
   file, see [Brokers and live trading](live-trading.md#brokers) and [Settings](settings.md).
2. The portfolio loads by itself when the page is opened the first time; until then it shows what was loaded last.
   **Load portfolio** reads it again.
3. Read the key figures and the table. **Double-click a holding** to open it in the [Chart](chart.md), on the
   Holdings tab and in the Dividends tab's income table.

The portfolio's symbols also feed the symbol suggestions and the [News page](news.md).

## Figures

| Figure | Meaning |
|---|---|
| Total equity | Value of all holdings |
| Type | Stock, ETF or fund, or crypto: Yahoo's quote type, else the name (Acc/Dist, UCITS, ETF/ETC/ETN, a fund issuer such as iShares or Vanguard). The allocation by type and the holdings table use it |
| Cost basis, unrealised gain | What the holdings with an average cost cost you, and what they're worth more (▲) or less (▼) now |
| Total return since purchase | What the portfolio has made since the first purchase, as Scalable Capital's "since purchase" counts it: the unrealised gain (open), what sales realised after fees (sold), and the dividends after tax. Needs the dated transactions (`transactions_csv`); transfers and corporate actions move cost without realising anything |
| Current dividend yield | Forward annual dividend divided by the price |
| Annual (trailing) yield | Dividends paid in the last 12 months divided by the price |
| Yield on cost | Forward annual dividend divided by your average purchase price |
| Annual dividend income | Expected dividends over the next year |

## X-ray

The **X-ray** tab looks inside your ETFs. The switch at the top changes between two views:

* **Money flow**: your holdings on the left, the companies your money ends up in on the right. Point at a holding, a
  company or a ribbon to trace it; double-click a company to open its chart.
* **Overlap**: how much every two funds have in common, by the smaller weight of each shared company. Click a pair, or
  use the arrow keys, to list the companies.

Yahoo lists only each fund's largest holdings (usually ten), so every share is a **minimum**. The line at the top says
how much of your money can be followed; the rest is "Not visible". Stocks you hold directly count towards the same
company. Crypto and cash are left out.

The Android app has the same tab under Account → Portfolio. The part that can't be followed is called "Unknown" there, and a tap traces a holding or a company, or picks a pair of funds.

## Command line

```sh
tradebot portfolio --broker scalable --broker binance
tradebot positions --broker kucoin      # balances at one broker
```

Scalable Capital and Trade Republic have no trading API: their holdings come from a CSV
(`symbol,quantity,avg_cost`), set with `holdings_csv` under `[brokers.scalable]`.

The holdings file has no dates, which the [dividend history](#history-growth-and-projection) needs. A trades
file adds them: one row per buy or sale with an ISO date, the symbol as in the holdings file and the quantity,
negative for a sale. Set it with `trades_csv` (Trades CSV in Settings, Brokers) for either broker; on Android,
import it next to the broker on the Holdings tab. Other columns, such as a price, are ignored.

```csv
date,symbol,quantity,price
2021-03-02,KO,10,49.80
2022-06-15,KO,5,61.20
2024-01-10,KO,-15,59.90
```

Scalable's own transaction export (`transactions_csv`) already has the dates; a trades file there only adds
trades the export doesn't have, so don't list the same trade in both.

## Dividends

The **Dividends** tab has the dividend figures above, what you received this year against the same days of last year,
the dividends received per month (this year next to last, net with the tax on top) or per year, the ex-dividend dates
of the next 90 days with the expected payments (a dashed date is estimated), and income and received per holding.

The tab has three views. **Overview** is the above. **History** shows per year what the shares you held on each
ex-date were entitled to (outlined bars) next to what the broker paid (filled), with gross, tax and net in a table.
The shares held come from dated transactions: Scalable Capital's transaction export, a trades file (see
[Command line](#command-line)), and the stocks you bought and sold live through the app (the [journal](journal.md);
paper trades don't count).
**Growth & projection** lists each holding's dividend per share since its first payment with the average yearly
growth over 5, 10 and 15 years, and projects your dividends 1 to 30 years ahead (10 by default) with each growing at
its 5, 10 or 15-year average. The details are below.

`tradebot dividends` shows the same as three tables:

| Table | What it shows |
|---|---|
| Dividend income | Per holding: current yield, trailing yield, yield on cost, expected income per year, the next ex-dividend date and the payment expected then (shares × the amount per share) |
| Dividends received | What the broker paid, by `--by year` (default), `month` or `holding`: the number of payments, gross, tax and net. The export's `amount` of a distribution is the net paid out (tax is taken before it, and a reinvestment buys exactly that amount); gross is `amount` + tax, so the cash balance and this table count the same money |
| Upcoming | The ex-dividend dates of the next `--days` days (default 90), with the payment date when it's announced |

Received needs the broker's transactions. For Scalable Capital, export them in the web broker (Transactions,
Export CSV) and set the file as `transactions_csv` under `[brokers.scalable]`. The cash `Distribution` rows count;
reinvested distributions buy shares and aren't counted a second time. Tax is the export's `tax` column.

The next ex-dividend date is the one Yahoo Finance announces. Without one, it's estimated from the payment history
(the last ex-date plus the median gap between the last five) and marked `~`; a stock whose last dividend is more than
two such gaps old has stopped paying and shows none. The amount per share is the announced one, else the last paid.

With `--split`, `--by month` and `--by year` also list what each stock and ETF paid in every one of them.

```sh
tradebot dividends --by month
tradebot dividends --by month --split
tradebot dividends --broker scalable --days 365
```

### By month and by holding

The **History** page of the Dividends tab, on the desktop and on the phone, stacks a year's dividends by month, each
holding in its own colour, with a line at the same month of the year before. Below it is what each stock and ETF
paid: payments, gross, tax, net, its share of the year, and the change against the year before (in the running year
against the same days). Click or tap a month, or pick a holding (double-click its row, or tap it on the phone), to
see the single payments with shares and dividend per share. **All** shows the years side by side.

| Choice | What it counts |
|---|---|
| Net, Gross | What the broker booked, after or before tax, on the day it paid |
| Entitled | Yahoo's dividend per share times the shares you held the day before each ex-date, before tax, on the ex-date: also for a broker whose file has no dividends |

Hatched parts are still **expected** this year: the announced dividend, then one after each usual gap, on the payment
date if it is known. Net takes off the tax rate of the holding's last payment. The shares next to a booking come from
the ex-date whose amount fits it within 10 %; without one they stay empty. A payment without an exchange rate is named
below the table and not added in.

### History, growth and projection

| Option | What it shows |
|---|---|
| `--history` | Per year, the dividends you were **entitled to**: Yahoo's dividend per share times the shares you held the day before each ex-date, rebuilt from the dates of the transactions. Securities you sold count for the ex-dates while you held them. Next to it, what the broker actually paid (gross and net) |
| `--growth` | Each holding's dividend per share by year, as far back as Yahoo has it, and its average yearly growth (compound) over the last 5, 10 and 15 complete years; the portfolio's average weighted by income |
| `--project 10 --period 5` | The next 10 years of dividends from today's holdings, each growing at its own average of the last 5 (or 10, 15) years. A holding with less history grows at the portfolio's average |

The history needs dated transactions: Scalable's export, a trades file or the journal. Trade Republic's own
timeline waits for #4. Journal trades of a broker whose export or trades file is read count once. A sold
security is looked up by its ISIN on Yahoo (a euro listing first) and remembered in `isin_tickers.json` in the cache
folder; one that isn't found is named and counts only with what was received. A projection is arithmetic on past
growth, not a forecast: companies cut dividends.

```sh
tradebot dividends --history --growth
tradebot dividends --project 15 --period 10
```

## Analytics

Below the table, **Analyze** (and `tradebot portfolio-analytics`) adds four views. On the page they are worked out
by themselves when you open the tab with the portfolio loaded.

| View | What it shows |
|---|---|
| Performance | Value over time rebuilt from the [journal](journal.md)'s live and paper fills, with the **time-weighted return** (TWR, independent of when money went in, the figure to compare with a benchmark), the **money-weighted return** (MWR, the annualised internal rate of return of your deposits and withdrawals) and the same period of a **benchmark** (`SPY` by default; `URTH` for MSCI World, `BTC/USDT` for Bitcoin). Below it, **the same money in the benchmark**: every buy invested in the benchmark on its day and every sale taken out of it, valued daily, with its money-weighted return and how far you are ahead or behind, in money and in points a year. **Value** draws your portfolio against it in money, **Return** the time-weighted lines; the period (1M, 3M, YTD, 1Y, All) restarts both on its first day with the value then as the first deposit. The figures stand beside the chart; a line under it opens the notes on how positions were priced |
| Correlation | Correlation matrix of the daily returns of the current holdings (last year, days on which all of them trade) |
| Risk | Per holding: weight, annualised volatility and **share of risk**, the part of the portfolio's variance it causes. A share well above the weight marks a volatile or highly correlated holding |
| Rebalancing | Fill in a **target allocation** (`AAPL=40, MSFT=40, BTC/USDT=20`, percent, any scale) to see what to buy or sell to get back to it. Typing or the search icon offers your holdings first and leaves the caret behind `AAPL=` for the number. Sells fund the buys, so the amounts net to zero. A holding without a target is sold |

The history only knows orders recorded in the journal (bots run with the journal on); holdings bought elsewhere appear in
correlation, risk and rebalancing but not in the performance curve. A buy counts as money paid in (plus fee), a sell as
money taken out. Crypto holdings are named `BTC/USDT`, stocks by ticker, in the targets too. Rebalancing is a
suggestion only: nothing is ordered.

### From Scalable's transaction export (#309)

With `transactions_csv` set under `[brokers.scalable]` (or the export imported on the phone), the performance is
rebuilt from the whole account instead of the journal:

- **Cash is part of the value.** Money from a sale that stays on the account, deposits, distributions and interest
  count, less fees and taxes, so selling into cash leaves the value unchanged and the end balance matches the
  broker's cash. The holdings table and the allocation show a **Cash** line.
- **Only deposits and withdrawals are flows.** *Paid in* is deposits less withdrawals; the time-weighted return, the
  money-weighted return, the profit and the same money in the benchmark all use them.
- **Custody transfers and corporate actions** change the quantities without cash: a transfer out and back in leaves
  the position as it was, a share-class conversion or spin-off moves shares at no cost.
- **Every price is checked.** A position without a usable close on a day (a thin listing with one day of chart, a
  security Yahoo does not know) is valued at its last trade price, never at zero, and named under the performance;
  prices are converted into the portfolio currency with the day's rate; a stale last close, a gap, a history that starts after the first
  trade or a fill far from that day's close are listed too. The ISIN lookup picks the listing by its price history, not
  by having a quote.
- **The portfolio currency** (Settings → Portfolio prices, `[portfolio] currency = "USD"`; euros by default; on the
  phone under Settings → Portfolio currency) is what every amount on the Portfolio page is shown in: holdings, cost,
  cash, wallets, dividends, the analysis and the benchmark. A price is converted from its quote's currency (a pair from
  its quote asset), a cost and a fill from the currency the broker books in, each at its own day's rate. An amount
  without a rate keeps its own currency and is named, never guessed. The chart keeps each market's own currency, and
  dividend growth rates are computed in the listing's currency.
- **Price crypto ETPs by the coin itself** (Settings, `[portfolio] etps_by_coin = true`, `--etps-by-coin`; off by
  default) values a physically backed crypto product at the coin's price times the coin per share, derived from both
  prices as a trailing median that follows the fee's slow decay, for the days the product itself does not trade. A
  product that does not name exactly one coin keeps its own price, and the page says so.

```sh
tradebot portfolio-analytics --broker scalable --benchmark URTH
tradebot portfolio-analytics --target "AAPL=50,MSFT=30,BTC/USDT=20" --tolerance 1
```

`--tolerance` leaves holdings within that many percentage points of their target alone; `--mode` picks which journal
fills to use (default `real`: live and paper); `--period 1y` (or `1m`, `3m`, `ytd`, `all`) compares from that period's
first day. The benchmark is converted into the portfolio currency like the holdings, so any listing of it compares
like for like.


A provider's history can be rewritten behind a capital measure (a rights issue, a reduction) without a split on record, so the old closes sit a constant factor off the prices you traded at. Where the fills before and after a big step in the closes disagree by that step, the closes before it are scaled to your fills (the latest prices are the reference) and the page says so.
