# Pairs trading

Two assets that usually move together (same sector, same index, two share classes) sometimes drift apart. Pairs
trading bets that the gap closes again: go **long the cheap one and short the expensive one** at the same time. The
result barely depends on where the market goes, only on the gap. The [Pairs page](pairs.md) and the commands
`pair`, `pair-backtest`, `pair-scan` and `bot pair-run` implement it.

## The numbers

* **Hedge ratio (β)**: how much of B offsets A. Fitted on log prices, either with a rolling regression (`--method
  rolling`, over `--window` candles) or a Kalman filter (`--method kalman`).
* **z-score of the gap**: where the log spread is now, in standard deviations from its mean. Beyond ±2, the pair is
  stretched.
* **Half-life**: how many candles a gap needs to close halfway, from an AR(1) fit. A spread that doesn't come back
  has none, and is no pair.
* **Cointegration (Engle-Granger)**: regress A on B, then test whether the leftover gap wanders off forever or comes
  back. The p-value is approximate (interpolated between critical values).
* **Broken-pair warning**: flags a pair whose relationship seems to have changed.

## The trading rule

On each closed candle, the position depends on the z-score of the gap:

* open when the gap is `--entry` standard deviations wide (default 2): long A and short B if the gap is negative,
  the reverse if positive;
* close when it is back inside `--exit` (default 0.5);
* give up beyond `--stop` (default 4).

The capital of a trade is split by the hedge ratio at entry (`w_a = 1 / (1 + |β|)`, `w_b = β / (1 + |β|)`) and the
weights stay fixed until the exit. Same execution model as everywhere in tradebot: a signal from the candle closing at
*t* is filled at that close and earns the next candle's return. Costs: the fee on every change of either leg, and
`--borrow` (yearly, default 0.02 for stocks, use 0 for crypto) on the short leg for every candle it is held.

## The chance that a gap closes

A z-score of 2 means something different for a pair whose gaps close in three candles and one that takes thirty.
`pair` shows, and `--min-probability` filters on, **how likely a trade opened now reaches the exit band before the
stop within `--horizon` candles** (default 30).

* The gap's z-score is modelled as mean-reverting (an Ornstein–Uhlenbeck process): pulled back to 0 at a speed
  `κ = ln 2 / half-life`, with a long-run spread of 1. The speed comes from the last `2 × --window` z-scores (a
  speed needs more candles than a z-score), corrected for the small-sample bias of that fit; the candle itself never
  enters its own estimate.
* By the Feynman–Kac formula, the chance solves the backward equation of that process with the exit band and the
  stop as barriers. The speed and the horizon only enter as `κ × horizon`, so the equation is solved once per exit
  and stop into a table and every candle is a lookup. Without a time limit it has a closed form, which the tests
  check the table against, as well as a Monte Carlo simulation.
* `--min-probability 0.6`: open only when the chance is at least 60 %. Trades that are already open are not
  affected. The live bot logs every entry the filter kept it out of, with the chance it saw. 0 (the default)
  switches the filter off.

While the speed is unknown (fewer than `3 × --window + 2` candles, or no reversion seen in the last `2 × --window`) the
filter doesn't open. The chance is only as good as the model: a pair that breaks apart still looks mean-reverting
until the window has caught up, so keep the stop, and let `pair-backtest` (or a walk-forward test) show whether the
filter helps a pair.

## Finding pairs

`pair-scan` tests every combination of the symbols you give it. Testing hundreds of pairs finds some that look
cointegrated by chance, so it works in two steps:

1. Pairs are **picked on the first part** of the history (`--split`, default 60 %) with a pre-filter on return
   correlation (`--min-correlation`, default 0.7) and optionally the same sector (`--same-sector`).
2. They are **confirmed on the rest**, with a correction for how many pairs were tested: `fdr` (Benjamini-Hochberg,
   the default), `bonferroni` (stricter) or `none`.

`--backend gpu` batches the tests on a CUDA/ROCm GPU; `auto` picks it when there is one.

## Live

`tradebot bot pair-run LEG_A LEG_B` runs the rule live (dry run unless `--live`). The short leg is an ordinary SELL,
so the broker needs margin or futures for it: pass symbols that broker can short, for example perpetual contracts
`BTC/USDT:USDT`. A spot account rejects the sale; the bot then undoes the leg already placed and stops trading that
step.

**Remembering the open pair.** With `--live` the bot writes the open pair (side, amount in each leg) to a JSON file,
atomically, and picks it up after a restart (`$TRADEBOT_PAIR_STATE_DIR`, default the `pair_bots` folder of the config
folder; one file per broker and legs). Every trade is written ahead: recorded as *pending* before the first order and after
each fill, cleared only when the trade finished. A restart that finds a pending trade (a crash mid-trade, a failed undo)
refuses to trade until you have checked the account and run `tradebot bot pair-state LEG_A LEG_B --keep` or `--forget`.
On start the saved pair is also checked against the broker's positions where the broker can report them. A partly filled
first leg shrinks the second to keep the hedge; a partly filled close is finished at the next candle. Anything whose
outcome the bot can't know (a timeout placing an order, a failed undo) halts the bot with the pending trade kept.

**Closing.** Before a close the bot reads the positions from the account. A leg that is gone or reversed (closed by hand,
liquidated) gets no order, a contract that shrank is closed as far as it is still there, and the other leg is closed too, because
alone it is an open bet and no pair. You get an `error` notification with both amounts. The loss is saved at once: when the other leg can't be closed
yet, the bot tries again after a pause, whatever the signal says, also after a restart. Closing orders on contracts are
*reduce-only*, so the exchange itself refuses one that would open the opposite position. When the account can't be read,
the bot asks again for some seconds, then sends no order and notifies you. Some positions can't be checked: brokers that don't
report them, and a short leg on a spot market. There the bot trusts its saved pair, so stop it before you close such a
pair by hand, and run `pair-state --forget` afterwards.

On a spot market the fee is often taken from the coins bought, so the account holds slightly less than the order. A spot leg
is then sold up to the free balance when at most 1 % is missing, in a close and when the bot undoes a first leg. When more is
missing (locked in another order, sold or moved), the bot closes neither leg, sends an `error` notification with the amounts
once per candle and keeps the pair until the coins are free, or until you stop it, close the pair by hand and run
`pair-state --forget`.

A close that was decided is saved before anything is sent. If it fails (the account can't be read, coins are locked, an order
is rejected), the bot doesn't wait for the next candle: it tries again after 15 seconds, then after pauses that double up to
15 minutes, and at every candle, until the pair is closed, whatever the signal says by then, also after a restart and without
fresh prices. The same goes for an open pair whose account couldn't be read, also at a start. Between two candles the bot only
looks at the account and closes, it never opens. Each kind of failure is notified once per candle, not at every try. When the
outcome of an order is unknown, nothing is tried again: the bot halts until you have checked. `--once` makes one try only. With the kill switch on it only finishes a close that has already changed a leg.

A rest can be too small for any order of the exchange, for example after a partly filled close. When the exchange refuses the
order for that reason and its published limits confirm it, the bot sends one `error` notification with the amount, stops
counting the rest and treats the leg as closed. The rest stays on your account. An order that fails for any other reason is
still tried again.

**Checking the account.** While a pair is open, a `--live` bot reads both positions at every candle, before it looks at the
prices, so the check also runs when the data source is down. When a leg is missing, or a contract is smaller than the pair
bought, it looks a second time a few seconds later, and a third time ten seconds after that. An empty or incomplete
answer counts as unreadable, not as zero. If the loss is confirmed, the bot notifies you and closes the rest right away,
without waiting for a signal. An account that can't be read gets no order, only a notification. When part of the coins of a
spot leg is gone, the bot notifies you and sends nothing. While the kill switch is on, it only notifies: the lone leg stays
open until you close it.

At a start, a saved pair that doesn't match the account is refused. That also sends a notification, because a leg may still
be open.

**Two bots with one contract.** An exchange adds up all orders in a contract to one position, so long in one pair and short in
another cancel out. The bot therefore opens no pair on a contract that another saved pair of the same broker (testnet apart)
holds: the start is refused, and a bot that already runs notifies you and opens nothing. Pairs from older versions that
already share a contract keep running and can close. The bot then takes the account's position minus what the other pairs have
saved as its own. What the account holds in the leg's direction is closed reduce-only. Only when the other positions really
offset the leg does the bot send an ordinary order, because the exchange would refuse a reduce-only one. It does so only while
the other bot runs and the account never contradicted its saved position, neither for this bot nor for the
other one itself. Otherwise that file may be stale, the leg may be
liquidated, and the order would open a new position. Then the bot sends nothing, notifies you once and keeps looking. There
are two ways out: compare the other bot's saved position with the account, correct it and start that bot, or close the pair by
hand and run `pair-state --forget`.

When the bot relies on such an offset, the account must also hold the sum of all saved pairs in that contract: 10 long and 16
short make 6 short. If it holds anything else, a position was closed or liquidated, and the bot can't tell whose it was. Then
it sends nothing for the pair, notifies you and keeps it saved, so the other legs stay open: stop these bots, close the pairs
by hand and run `pair-state --forget` for each. If you only closed one of two pairs by hand and it is still saved, run
`pair-state --forget` for that one, and the other can close again.

One case can't be noticed: two pairs with the same amount in opposite directions add up to 0, and so does a contract that is
gone. The first bot to close then opens a position in it, and the second one closes that when its own pair closes.

When the state file of another pair is damaged and its name contains the contract, no new pair is opened on it. An open pair
still closes as long as the account shows its whole position. If part of it is missing, the bot sends nothing and names the
file: check that pair at the broker, then fix the file or delete it.

The same goes for a contract that a live single-symbol bot holds (`bots run`, the app or `bot run --live`, also a stopped bot
that still has a position): no pair is opened on it. The other way round, a live single-symbol bot opens no position on a
contract of an open pair (pairs saved in the default folder or `$TRADEBOT_PAIR_STATE_DIR`). Two bots that open in the same moment
can miss each other, so still keep them apart. Your own trades in the contract are noticed only when a pair is opened:
a position against the direction of a leg stops the opening, because the exchange would offset both. Only a rest too small to be
sold is accepted; the order uses it up, and the pair counts what the account holds afterwards. Sharing coins on a spot market is allowed.

**One process per pair.** A `--live` bot locks its state file (a `.lock` file next to it) from the start until the process
ends, also in a crash. A second `--live` bot on the same broker and legs is refused, and so are `pair-state --keep` and
`--forget` while the bot runs: stop it first. `pair-state` without them only reads and always works. A dry run saves
nothing and needs no lock.

The order of the legs doesn't matter for the lock: `pair-run A B` also keeps out `pair-run B A`. The saved pair does belong to
one order. When the same pair is saved the other way round and is open or has an unfinished trade, the start is refused: go on
with the legs in that order, or close both at the broker and run `pair-state --forget` with the legs in that order.

**Kill switch.** The pair bot reads the [kill switch](live-trading.md#risk-guards-and-the-kill-switch) before each step, as
`bot run` does: it opens no pair and leaves an open one as it is, also when the exchange has liquidated one of its legs, until you switch it off and restart the bot.
A trade that already began is finished, including the rest of a partly filled close, so no leg is left alone.

See [Brokers and live trading](live-trading.md).
