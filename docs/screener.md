# Screener

The **🔎 Screener** page looks through a list of symbols for those that meet your conditions: price and trend, volume,
and the figures of companies. It looks at the latest daily candle of each symbol (about 420 days of history are
loaded). The terminal twin is `tradebot screen`.

To run **one indicator** over a list or an index and filter on that indicator's own outputs and alerts, use the
[Scanner](scanner.md) instead.

## Using the page

The column at the left says where to look and what must be true, the matches are beside it. Drag the divider between
them, or double-click it for the usual width.

1. **Where to look**: a list of indices, watchlists and symbols. It starts with your watchlists.
   * Type into the field below the list and pick a suggestion, or press Enter. A list pasted with commas or line breaks
     becomes one entry each.
   * **Browse** opens the symbol dialog with your entries ticked.
   * An index or a watchlist is one entry. Its members are looked up when the screen runs, and a symbol that is in
     several entries is screened once.
   * The cross removes an entry, and so does Delete.
   * **Open in Screener** on the [Heat map](heatmap.md) puts its symbols here as one entry.
2. **What must be true**: every condition is a row of a column, a comparison and a value. All of them must be true.
   * The field below the rows starts a new one and suggests what comes next: `div`, Enter, Enter for *above*, `3`, Enter
     gives *Dividend yield above 3%*. A click into the empty field lists every column.
   * The value is a number or another column, for example *Price above 200-day average*. Shares are shown and typed in
     percent. Large numbers can be short: `10B`, `1.5M`.
   * Filters can also be typed or pasted as the command line takes them, several with `;` between them:
     `rsi < 35; close > sma200`. Written this way a share stays a share: `dividend_yield > 0.03` is 3%.
   * What is more than a column, a comparison and a value stays a row of text and is used as written, for example
     `close > sma50 * 1.02` or `rsi < 30 or rsi > 70`.
   * A condition that can't be used says so under its row, before anything is loaded.
3. **Presets** replace the conditions: oversold, overbought, uptrend, golden zone pullback, momentum leaders, large caps,
   high volatility, unusual volume, cheap and profitable, dividend payers, earnings within 14 days.
4. **Run screen** shows how far it is (`120 of 503`). **Stop** ends it and keeps the matches found so far.
5. The table shows the price, the day's change and the columns of your conditions. **Columns** adds others; the market
   cap and the figures of companies are loaded with the next run. **Double-click a row**, or press Enter, to open it in
   the [Chart](chart.md).

The line above the table says how many symbols match and how many had no data; point at it to see which. When the current
members of an index can't be loaded, the page uses an older or a short built-in list and says that the result may be
incomplete.

A first run over a large index takes a while, because the history of every symbol is loaded. It is
[kept](data.md#the-cache), so the next one is faster. When all conditions are simple rows, the figures of companies are
only loaded for symbols that meet the others.

## Columns

| Column | On the page | What it is |
|---|---|---|
| `close` | Price | The latest daily close |
| `change_1d` | Change, 1 day | Since the close before |
| `change_1m` | Change, 1 month | Over 21 trading days |
| `change_1y` | Change, 1 year | Over 252 trading days |
| `rsi` | RSI | Strength of 14 days, 0 to 100: low is oversold |
| `sma50` | 50-day average | Mean close of 50 days |
| `sma200` | 200-day average | Mean close of 200 days |
| `atr_pct` | Daily range (ATR) | Usual range of a day, share of the price |
| `avg_volume` | Average volume | Units traded a day, mean of 20 days |
| `volume_ratio` | Volume against average | The last day's volume over the average |
| `market_cap` | Market cap | Price times shares, in the currency traded in |
| `pe` | P/E | Price over the last year's earnings (stocks only) |
| `forward_pe` | Forward P/E | Price over the expected earnings (stocks only) |
| `ps` | P/S | Price over a year's sales (stocks only) |
| `profit_margin` | Profit margin | Profit per unit of sales (stocks only) |
| `operating_margin` | Operating margin | Profit of the business before interest and tax (stocks only) |
| `revenue_growth` | Revenue growth | Sales against a year ago (stocks only) |
| `earnings_growth` | Earnings growth | Profit against a year ago (stocks only) |
| `dividend_yield` | Dividend yield | Yearly payout, share of the price (stocks only) |
| `days_to_earnings` | Days to earnings | Until the next report (stocks only) |

`volume_ratio` and `avg_volume` are empty without volume data. A condition on an empty figure is not met (except *is not*). The columns for
stocks only are loaded when a condition uses one, or with `tradebot screen --fundamentals`; see
[Fundamentals and events](fundamentals.md).

Filters are evaluated with pandas' `query`, so any comparison and arithmetic on these columns works. From code,
`run_screen(..., extra={"stoch_k": ("stoch", {"period": 14}, "k")})` adds any indicator output as a column.

## Command line

```sh
tradebot screen -f "rsi < 35" -f "close > sma200"      # symbols default to all watchlists
tradebot screen AAPL MSFT NVDA -f "volume_ratio > 2" --sort change_1m
tradebot screen -w Crypto -f "change_1m > 0.1"         # one watchlist
```

`--sort COLUMN` sorts descending (default `change_1d`); `-f` is repeatable.
