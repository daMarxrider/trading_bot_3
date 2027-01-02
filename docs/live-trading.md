# Brokers and live trading

> Live mode places real orders with real money. tradebot is provided as is, without warranty, and nothing here is
> financial advice ([Disclaimer and licence](legal.md)). Run a strategy as a dry run, and on a testnet (`--sandbox`),
> before you use `--live`.

## One execution model

A strategy returns a target position per candle. The backtester, the optimizer and the live bot all use the same model:
the position decided at candle *t*'s close earns candle *t+1*'s return. On each **closed** candle the bot evaluates the
strategy and buys or sells to match its target. A target above 0.5 buys (up to `--stake`, the maximum quote-currency
value per entry); once in, a lower target sells that share of the holding (a combo's stepped take-profits scale out) and
a target of 0 sells everything.

One difference from the backtest: the bot acts at the close. A combo's intrabar stop, which the backtest fills inside a
candle, is sold by the bot at that candle's close.

The bot only acts on candles that are up to date, in every mode. When the data source doesn't answer, or the newest closed
candle is older than it can be, the step fails with an `error` notification and nothing is bought or sold, until fresh
candles arrive. A new candle may come up to 15 minutes late (one candle on shorter timeframes), so on `1m` a coin that
hardly trades can fail often. Stock markets close for nights, weekends and holidays, which no source announces: for stocks
a source that fails is noticed at once, but one that keeps answering with old prices only after five days.

## Brokers

Every broker has the same `get_ticker`, `get_klines`, `place_order`, `cancel_order` and `get_balance` methods plus an
execution mode:

* `live`: orders go to the venue's API. The crypto venues use ccxt: **Binance, KuCoin, Pionex**.
* `semi_auto`: there is no trading API (**Scalable Capital**, **Trade Republic**). Orders become order intents for you to
  execute by hand, and holdings are read from a CSV (`symbol,quantity,avg_cost`).
* `read_only`: tracking only.
* `paper`: a simulated account, see below.

`tradebot list brokers` shows what your installation has. Credentials go under `[brokers.<name>]` in `config.toml` (or
[Settings](settings.md), stored in plain text), or in the environment as `TRADEBOT_<BROKER>_<KEY>`, for example
`TRADEBOT_BINANCE_SECRET`; the environment wins. When the app saves `config.toml`,
it keeps the file readable by your user only. Use API keys **without withdrawal rights**.

```toml
[brokers.binance]
api_key = "..."
secret = "..."

[brokers.kucoin]
api_key = "..."
secret = "..."
password = "..."            # KuCoin API passphrase

[brokers.scalable]
holdings_csv = "~/finance/scalable.csv"   # columns: symbol,quantity,avg_cost
```

Trade Republic login needs the optional `pytr` package; Scalable Capital's official CLI `sc` is a separate tool (see
[Getting started](getting-started.md#install)). Adding a broker: [Extending](extending.md#brokers).

## Running a bot

```sh
tradebot bot run ETH/USDT sma_cross --broker binance --tf 1h --stake 50                  # dry run: nothing is sent
tradebot bot run ETH/USDT sma_cross --broker binance --tf 1h --stake 50 --sandbox        # exchange testnet
tradebot bot run ETH/USDT sma_cross --broker binance --tf 1h --stake 50 --live          # real orders
tradebot bot run ETH/USDT sma_cross --tf 1h --stake 50 --paper                           # simulated account
tradebot bot run ETH/USDT sma_cross --once                                               # evaluate one candle and exit
```

The first `--live` run shows the risk notice and asks you to accept it; your answer is saved as
`live_risk_accepted = "<date>"` in `config.toml`, so it asks only once. Parameters, `--members`, `--entry`/`--exit` and
`--fills` work as in `backtest`. To run several bots at once, with shared limits and a set that starts again after a reboot, see
[Bots: several at once](bots.md).

With `--live` the bot remembers its position. After every step, and before every order, it saves what it holds to the
`bot_run` folder next to the other [app files](reference.md), one file per broker and symbol, and the next `bot run --live`
on that symbol picks it up, also with another strategy. So a restart after the kill switch or a crash doesn't buy again,
and only one `bot run --live` can trade a symbol at a time. Coins it finds on its first start are left alone, with a
warning. If nobody knows whether an order went through, the bot halts and doesn't start again until you have looked at the
account and told it what it holds:

```sh
tradebot bot checked ETH/USDT --position 0.02 --entry 3150   # 0: it holds nothing; with --broker and --sandbox as in the run
```

Use the same command after you sold the bot's coins by hand or its futures position was liquidated. The bot
[notices that itself](bots.md#start-after-a-reboot) at the next candle and notifies you, but never corrects its position.

`bot run --live` and a live bot of a [bot set](bots.md) don't know of each other: don't let both trade the same coin.

A daily candle closes at 00:00 UTC, for stocks too: the exchanges in America and Europe have closed by then, so the bot
acts on the day that just ended, a few hours after the closing bell. During the trading day it still goes by the day
before.

Between two closes the bot watches the price over a websocket (polling when there is none; `--no-stream` turns it
off). With a combo that fills intrabar (`--fills intrabar`) it sells as soon as the candle reaches a stop or a
take-profit, as the backtest does, instead of at the close; risk limits are checked on every price too, so
`--close-on-halt` sells right away. Decisions to enter still happen at the close. See
[Streaming prices](streaming.md).

An order that isn't filled after 30 seconds is cancelled, and the bot looks it up a few times over the next ten seconds to
learn how much of it filled. Only when that stays open does it halt until you have checked the account. With a position, a
failed step or a refused sale is tried again within seconds ([Bots](bots.md#from-the-terminal)).

## Paper trading

`--paper` (or `--broker paper`) trades a simulated account: orders fill at the last price of the real data source minus
the proportional fee (0.1 % by default). Cash, positions and the order history are saved after every order to
`paper_account.json` in the app's config folder, written atomically, so a restart resumes with the same holdings.

```sh
tradebot paper show                 # equity, P&L, positions and the latest orders (--orders N)
tradebot paper reset --balance 5000 # start over (-y: don't ask)
```

```toml
[brokers.paper]
starting_balance = 10000
currency = "USDT"
fee = 0.001
```

The app's [Bots page](bots.md#in-the-app-the-bots-page) runs dry-run and paper bots and shows their positions and P&L.

## Futures and perpetuals

Amounts are coins everywhere: in the stake, the limits, the saved position and the journal. Exchanges count futures in
contracts, for example 0.001 BTC each, and the bot converts. It rounds down to whole contracts, so a stake below one
contract is refused, and a scale-out sells a little less than asked or, below one contract, nothing.

The bots trade linear contracts only (settled in the quote currency, `BTC/USDT:USDT`), on Binance and KuCoin. On other
exchanges a contract must be exactly one coin, as it isn't verified how they count. Inverse contracts
(`BTC/USD:BTC`) and options are refused.

A single bot on a contract goes long only. Before it sells, it looks up the position on the account and never sells more
than that, so it doesn't open a short after you closed the position by hand or it was liquidated. The sale is also marked
reduce-only, so the exchange refuses or cuts it when the position went away in that moment. The bot then sends one
notification and sells nothing more until you tell it what it holds.

Older versions counted contracts as coins. A position they saved is converted when the bot starts.

## Risk guards and the kill switch

All limits are optional and off at 0. Money is in the quote currency; drawdown is measured in percent of the stake on
realised plus open profit, from its peak since the start.

| Option | Effect |
|---|---|
| `--max-daily-loss` | Halt entries for the rest of the UTC day after losing this much |
| `--max-drawdown` | Halt entries when equity falls this many % of the stake below its peak (until `bot resume` or a restart) |
| `--max-exposure` | Reject entries that would push the position above this value |
| `--max-order` | Reject orders above this value |
| `--price-band` | Reject entries when the exchange price is this many % off the last close |
| `--cooldown-losses`, `--cooldown-minutes` | Pause entries (60 minutes by default) after this many losing trades in a row |
| `--close-on-halt` | Sell the open position when a limit halts the bot |

A loss halt (daily loss, drawdown) stops new entries. A position that is open then stays under the strategy: its exit
signal, stop and take-profits still sell, or all of it is sold at once with `--close-on-halt`.

**Nothing at all is sent**, also no exit and no stop, in three cases:

* the outcome of an earlier order is unknown: a second order could sell or buy twice, so you check the account first;
* the kill switch is on (with `--close-on-halt` the position is sold first): you decide what happens to it;
* the prices are broken (not a number), until they are valid again.

**Kill switch**: `tradebot bot kill` (or the **Kill switch** button in the app's status bar) stops every running `bot run` at its
next check; `tradebot bot resume` turns it off again, but a bot that already halted needs a restart. It is a file named
`KILL` in the config folder, so the CLI, the GUI and bots in other processes share it. Every trigger is logged and sent
to the `risk` notification channel.

## Notifications

Bot trades (`trade`), failed bot steps and sales that don't go through (`error`), risk-guard stops (`risk`) and scanner
hits (`scanner`, with `tradebot scan --notify`) can be pushed to Telegram, a Discord webhook, a generic JSON webhook, email or the desktop
(`notify-send` on Linux, `osascript` on macOS, else the app's tray). Configure them under
[Settings](settings.md#notifications) or by hand, one table per channel; `events` filters the kinds (default: all), and
`enabled = false` mutes a channel:

```toml
[notify.phone]
type = "telegram"
token = "$TELEGRAM_TOKEN"   # "$NAME" or "env:NAME" reads the environment, keeping the secret out of the file
chat_id = "12345678"
events = ["trade", "error"]

[notify.mail]
type = "email"              # also: discord (url), webhook (url), desktop
host = "smtp.example.com"
port = 587                  # 465: SSL, otherwise STARTTLS
user = "me@example.com"
password = "$SMTP_PASSWORD"
to = "me@example.com"
```

Sends run in the background with a 10 s timeout; a failure is only logged (never with the secrets) and can't stop a bot.
`tradebot notify test` or the test button sends to every enabled channel. Code raises an event with
`tradebot.notify.notify("risk", title, text)` and adds a channel type with `@notify.channel(...)`.

## Journal

Every order a bot places or simulates is stored in the [journal](journal.md); `--no-journal` switches that off.

## Pairs

`tradebot bot pair-run LEG_A LEG_B` trades the gap of two assets, long one and short the other: see
[Pairs trading](pairs-trading.md#live), including how it remembers an open pair across restarts.

## Position sizing

`bot run --sizing MODEL` buys `stake` times the size the sizing model gives: see
[Market regimes and position sizing](regimes-and-sizing.md#position-sizing).
