# Bots: several at once

> Live mode places real orders with real money. tradebot is provided as is, without warranty, and nothing here is
> financial advice ([Disclaimer and licence](legal.md)). Run every bot as a dry run, then on the paper account, before
> you give it `mode = "live"`.

`tradebot bot run` runs one strategy on one symbol. A **bot set** runs several of them at once, with limits they share,
and is saved in a file so the same set starts again after a reboot. Each bot trades exactly like `bot run`
([One execution model](live-trading.md#one-execution-model)).

## The bot set: `bots.toml`

The set lives in `bots.toml` next to `config.toml` (`~/.config/tradebot/bots.toml` on Linux; `TRADEBOT_BOTS` points
elsewhere). `tradebot bots add`, `tradebot bots limits` and the app's **Bots** page write it; you can also edit it by
hand (the app rewrites it whole, so comments in it are not kept).

```toml
[limits]                      # shared by the bots of one mode in one process; missing or 0: off
max_total_exposure = 1500     # all open positions together, after an entry (quote currency)
max_open_positions = 3        # bots holding a position at the same time
max_daily_loss = 80           # realised + open loss of them all in one UTC day: they halt until tomorrow
close_on_halt = false         # also sell the open positions when that daily limit halts them

[[bots]]
name = "eth-trend"
symbol = "ETH/USDT"
algorithm = "sma_cross"
timeframe = "1h"
stake = 200                   # max quote-currency value of one entry
params = { fast = 10, slow = 30 }
risk = { max_drawdown = 10 }  # this bot's own limits: the options of `bot run`

[[bots]]
name = "btc-swing"
symbol = "BTC/USDT"
algorithm = "macd_cross"
timeframe = "4h"
stake = 500
mode = "paper"
```

| Key | Default | Meaning |
|---|---|---|
| `name`, `symbol`, `algorithm` | required | A unique name ([with its own state file](#start-after-a-reboot)), what to trade and the strategy (`tradebot list`) |
| `broker` | `binance` | Where the candles come from and, in live mode, where the orders go |
| `timeframe`, `stake` | `1h`, `100` | As `--tf` and `--stake` of `bot run` |
| `mode` | `dry` | `dry` (nothing is sent), `paper` (the [paper account](live-trading.md#paper-trading)) or `live` |
| `params`, `members`, `entry`, `exit`, `fills`, `sizing` | | As `-p`, `--members`, `--entry`, `--exit`, `--fills`, `--sizing` |
| `sandbox` | `false` | The exchange testnet (ccxt brokers) |
| `enabled` | `true` | Started by `bots run` and the app's **Start all** |
| `risk` | | `max_daily_loss`, `max_drawdown`, `max_exposure`, `max_order_value`, `price_band`, `cooldown_losses`, `cooldown_minutes`, `close_on_halt` ([Risk guards](live-trading.md#risk-guards-and-the-kill-switch)) |

Two paper or live bots may not trade the same asset on the same account at once (they would sell each other's coins):
starting the second one fails with a message. This also covers bots that another process of the same config folder runs (not
`bot run --live`). The testnet is an account of its own. A bot that holds a position always starts, as it has to be able to
sell, and before the others; while it holds the coin, the entries of any other bot on it are rejected. Dry-run bots don't share
anything and may overlap.

A live bot, also one of `bot run --live`, opens no position in a contract (`BTC/USDT:USDT`) that an open
[pair](pairs-trading.md#live) of `bot pair-run --live` holds on the same account, as the exchange adds both up to one position:
without a position it doesn't start, and while it runs its entries are rejected, each with a message that names the pair. A bot
that holds a position starts and can sell.

## Shared limits

The per-bot limits still apply; the `[limits]` table adds limits for all bots together. **Each mode is measured by
itself**: live bots among live bots, paper among paper, dry-run among dry-run, and live bots on a testnet (`sandbox`)
among themselves. So made-up profits never hide a real loss, and a loss on paper never halts a live bot. Each mode gets
the full limits. A bot that changes its mode leaves the day's result in the old one.

* **max_total_exposure** rejects an entry when the value of these bots' open positions plus the new one would exceed it.
* **max_open_positions** rejects an entry while that many bots already hold a position.
* **max_daily_loss** halts the bots of a mode for the rest of the UTC day once all of them together have lost that much since
  midnight, realised plus open. Open positions still follow their strategy's exits; with `close_on_halt` each bot sells its
  position at its next price or, without streaming, at its next close. Only today counts:
  a bot that starts doesn't bring its older profit or loss, one that stops leaves its result of the day in the total,
  and restarting the app or `bots run` keeps what was lost today.
* **An order of unknown outcome counts at its worst** until you have [checked](#start-after-a-reboot) it: a buy as
  filled, a sale as not, in both the exposure and the number of positions, also while its bot is stopped. If a state file
  of an older version doesn't say how much was ordered, no live bot buys under `max_total_exposure` until then.
* **One currency:** `max_total_exposure` and `max_daily_loss` add up amounts of money and convert nothing. While one of
  them is on, a bot without a position doesn't start when the enabled and running bots of its mode have different quote currencies (say
  `ETH/USDT` and `ETH/BTC`); the message names them. US dollars and dollar stablecoins (USDT, USDC, FDUSD, …) count as one
  currency. A stock without a suffix (`AAPL`) counts as USD, one from a euro exchange (`SAP.DE`) as EUR. Of other stocks
  the currency is only known if the portfolio has looked it up; if not, they can't be mixed with another symbol under
  these two limits. `max_open_positions` works with any mix.
  **A bot that holds a position still starts**, but only sells: its exits, stop, take-profits and own limits work, and its
  entries are rejected until the currencies match again. You get one notification at its start. If you switch a limit on
  while bots with different currencies run, they go on in the same way, also with one notification. Meanwhile **the shared
  daily loss halts and sells nothing**, as its sum would mean nothing; only the bots' own limits do. A halt from earlier that day stays. No restart is needed afterwards. The same
  happens when the result of a futures bot from an older version can't be converted from contracts.
* The [kill switch](live-trading.md#risk-guards-and-the-kill-switch) stops every bot, as before.

A rejected entry shows up in the bot's events as `rejected: …`, a halt as `halted: …`, and both are sent to the `risk`
[notification](live-trading.md#notifications) channel.

## From the terminal

```sh
tradebot bots add eth-trend ETH/USDT sma_cross --tf 1h --stake 200 -p fast=10 -p slow=30 --max-drawdown 10
tradebot bots add btc-swing BTC/USDT macd_cross --tf 4h --stake 500 --mode paper
tradebot bots limits --max-total-exposure 1500 --max-open-positions 3 --max-daily-loss 80
tradebot bots list                 # state, position, P&L and the last event of each bot
tradebot bots run                  # every enabled bot, until Ctrl+C
tradebot bots run eth-trend --once # one bot, one candle
tradebot bots run --live           # also the bots with mode = "live" (asks for the risk notice once)
tradebot bots stop eth-trend       # or --all: the process that runs it stops it within a second
tradebot bots disable btc-swing    # leave it out of `bots run`; `enable` takes it back
tradebot bots rename eth-trend eth-slow   # with its saved position
tradebot bots remove btc-swing
```

`bots run` evaluates every bot right away and then just after each of its candles closes; one scheduler steps all bots
in turn. Bots with `mode = "live"` are skipped unless you pass `--live`.

Between the closes the bots watch the price, as `bot run` does ([Streaming prices](streaming.md)): a combo with
`fills = "intrabar"` sells when the candle reaches its stop or take-profit, and the loss limits are checked on every
price, the shared one too. Entries still wait for the close. Bots on the same broker, symbol and timeframe share one
connection. When the websocket fails the bot polls the prices every few seconds, and without any source of prices it
acts at the closes only; it never stops for that. `--no-stream` turns the watching off, and `--once` does without it.

When the step at a close fails while the bot holds a position (no answer from the data source, for example), or a sale is
refused or fills only partly, the bot doesn't wait for the next candle: it tries again after 5 seconds, then 10, 20 and so
on, at most 5 minutes apart. Its known stop stays on meanwhile. Such a try can only sell, never buy, and an order whose
outcome is unknown is never tried again. A bot without a position waits for the next candle, so it never enters late.

Daily candles close at 00:00 UTC, for stocks too: by then the exchanges in America and Europe have closed (half days
included), and the bot acts on the day that just ended. A day in Asia or Australia ends earlier in UTC, so a bot there
acts at the same time, which is around the next opening. Weekly candles work the same way on Monday at 00:00 UTC.

### Start after a reboot

`bots run` is what you start at boot. On Linux, a systemd user unit:

```ini
# ~/.config/systemd/user/tradebot-bots.service
[Unit]
Description=tradebot bots
After=network-online.target

[Service]
ExecStart=%h/.local/bin/tradebot bots run
Restart=on-failure
RestartSec=60

[Install]
WantedBy=default.target
```

```sh
systemctl --user enable --now tradebot-bots
loginctl enable-linger "$USER"   # keep it running while you are logged out
```

Add `--live` to `ExecStart` only for live bots you have tested. On Windows use the Task Scheduler ("At startup"), on
macOS a launchd agent, or cron's `@reboot` anywhere it exists.

A bot resumes where it stopped: after every step it saves its position, entry price, P&L and the last 30 events to
`bots/<name>.json` in the config folder, and loads them at the next start, as long as its symbol, mode, broker and
`sandbox` are the same. On another account it starts without the position and says so in its events, so it never sells
coins it didn't buy there. A **live** bot whose saved position comes from a version that didn't record the account does
not start: the message says which two fields to add to the file (the bot bought it there) or to delete the file.

Every bot needs its own state file, so two names may not differ only in case or in characters other than letters, digits,
`_`, `.` and `-` ("my bot" and "my_bot" are both `my_bot.json`). Adding such a name is refused. If `bots.toml` already has
two, it still loads and the other bots run; of the two, only the one the saved state belongs to starts, and neither
without one. Rename the other bot, and check what it bought if it ran before.

A bot that got out by a stop, a take-profit or a halt doesn't buy again in the same candle, also after a restart
([Streaming prices](streaming.md#the-bot-inside-the-candle)).

Two processes never run the same bot: the one that runs it holds a lock (`bots/<name>.lock`), which the system releases
when the process ends, also after a crash. The file itself stays; you can ignore it. Don't share the config folder between
two computers, as not every network drive passes locks on.

Stopping a bot (also with Ctrl+C or `systemctl stop`) while it works on a candle lets it finish without a new order; an
order already sent is waited for and saved. Check the broker's positions after a crash all the same.

Each live order is written to that file, and the file to the disk, before it is sent, so a power cut doesn't make the bot
forget it (on Windows, and on some network drives, the system can't promise that). If the file can't be written (a full disk), the order isn't
sent, a sale included, and the bot reports an error. If the file is damaged, a live bot refuses to start: check the
account, then repair the file, or delete it if the bot holds nothing. Dry-run and paper bots
start over instead and keep the damaged file as `<name>.json.damaged` (`.damaged-2`, …); as long as one is there, a live bot
of that name doesn't start.

A live bot that doesn't start although it holds a position, has an unchecked order or left a state nobody can read sends an
`error` [notification](live-trading.md#notifications): its position has no exit until you solve it. If the service tries
again every minute, the same message comes once a day. What the bot lost today counts toward the shared daily limit all the
same; what its position loses while it doesn't run does not.

A live bot waits until its order has filled and books what was really filled. Unless the exchange clearly refused an
order (not enough funds, an order too small), a failure leaves open whether it was placed. The bot then halts instead of
ordering again, and after a crash in that moment it refuses to start. Look at the account, stop the bot and tell it what
it holds, then start it again:

```bash
tradebot bots checked eth-trend --position 0.02 --entry 3150   # 0: it holds nothing
```

The same command helps when you sold a bot's coins by hand or its futures position was liquidated. A live bot with a
position compares it with the account when it starts and at every candle. When the account has less, it looks again
after growing pauses. Until every look for 5 minutes agrees, nothing changes: an exchange in maintenance can answer
"nothing" for a while, and a sale that finds nothing is tried again. Then the bot sends one `error` notification, `Not
on the account`. The list shows the bot as `error` with what the account had. It doesn't change its position by itself,
so its profit still counts toward the limits, and it buys nothing until you tell it what it holds. What is left keeps
its stop and its exits, and the bot sells no more than that. This stays so when the account has the whole amount again:
the coins may be yours, or another bot's. If the exchange's answers were wrong and the position was there all along, run
`checked` with the full amount, or its stop stays off.

Coins that are locked in an order count as there, and so does a fee taken in the coin (up to 1 % of the purchase). If you hold
more of the coin than the bot bought, it can only notice when less than its share is left. An account that doesn't answer is
no loss: the exits go on, and the bot asks again after a growing pause. Until you have run `checked`, such a bot doesn't
start beside another one on the same coin, as its exit would sell the other's coins.

While a live position is saved, the bot doesn't start in dry-run or paper mode, on another symbol or broker: that would
overwrite it. Add a new bot with its own name for that, or close the position and run `checked` with `--position 0`.

### Renaming a bot

Rename a bot in the app, or with `tradebot bots rename OLD NEW`: its saved state (position, unchecked order, today's result,
a damaged file) moves to the new name. That is refused while the bot runs in another process or works on a candle, and when
the new name has a saved state that still counts.

If you change the name in `bots.toml` by hand, the state stays under the old one. A live bot then doesn't start while a live
position or an unchecked order on the same account and symbol belongs to no bot of the set, as it could buy a second time:

```bash
tradebot bots rename eth-trend eth-slow        # the same bot under a new name: it gets its state back
tradebot bots checked eth-trend --position 0   # the old bot is gone for good: its coins are sold, or yours to keep
```

A bot that holds a position of its own starts all the same, so that it can sell, and you get a notification.

## In the app: the Bots page

**Account › Bots** is the dashboard of the set.

* The row at the top: bots running, open positions, their value (exposure), the P&L of the running bots (realised plus
  open, with ▲/▼) and the shared limits, or the reason they halted.
* The table: one row per bot with its mode, state (running, stopped, halted, error, or *other process* when
  `tradebot bots run` runs it), position, entry and last price, P&L and the last event. Hover a row for the details,
  double-click it to start or stop it.
* **Start**, **Stop**, **Start all**, **Stop all** act on the selected bot or on the whole set. **Stop** also works for
  a bot another process runs.
* **Events** lists the last events of the selected bot (or of all bots): buy, sell, hold, rejected entries and halts.
* **Bot** edits the selected bot or, after **New bot**, a new one; **Save bot** writes `bots.toml`. The Parameters field
  lists the chosen strategy's parameters with their defaults (click into the empty field, type, or press ↓). Editing a running bot
  stops it, start it again afterwards. Combo rules, members and sizing are kept as they are in the file.
* **Shared limits** sets the `[limits]` table, and **Start the enabled bots when the app opens** starts the set with the
  app.

The app's bots watch the prices between the closes too, so they trade as the same set does in the terminal.

The app runs **dry-run and paper bots only**: neither sends a real order, and the status bar chip says so
(`DRY-RUN BOTS · NO REAL ORDERS`, `PAPER BOTS · NO REAL ORDERS`). Live bots run in a terminal with
`tradebot bots run --live`; the page shows them, with their state and P&L, and can stop them. Closing the app stops the
bots it runs; they resume when you start them again. Every order of a paper bot goes to the [journal](journal.md).
