# Streaming prices

Candles come from REST requests: the chart fetches them on **Load**, the bot once per candle close. Streaming adds
the prices in between, for the chart's **Live** button and for the bots (`tradebot bot run`, `tradebot bots run` and the
app's [Bots page](bots.md)).

## Where the prices come from

| Symbol | Stream | Fallback |
|---|---|---|
| Crypto (`BTC/USDT`) | The exchange's websocket through ccxt pro (bundled with ccxt): the candle stream where the exchange has one, else the ticker on top of one REST snapshot of the candle | Polling the exchange's candles |
| Stocks and ETFs (`AAPL`, `SAP.DE`) | Yahoo Finance's price stream (also before and after trading hours, where it has prices; bots leave those out) | Polling Yahoo's candles |

The bot streams from its broker's exchange (Binance for `--broker binance`, the testnet with `--sandbox`); the
chart and the paper broker from the first exchange of the data sources, Binance by default. Polling asks for the
newest candles every 5 seconds, straight from the source and past the cache.

## Reconnects and fallback

A dropped connection is reopened after 1 second, then 2, 4 and so on (at most 30 seconds). After three failed
attempts in a row the stream polls instead and tries the websocket again five minutes later. A connection that
delivered prices before it dropped starts the count over. The chart's Live button shows a warning icon while it
polls or reconnects; `bot run` and `bots run` print every change (`price stream: polling (websocket failed: ...)`).
Several bots of a set on the same broker, symbol and timeframe share one connection.

A websocket can also stay connected and send nothing. After a minute of silence the stream asks for the newest candle now
and then. When the price moves there twice in a row and the websocket stays silent, the stream polls
(`price stream: polling (the websocket sends nothing)`) until the websocket speaks again, and opens it anew after 5
minutes, then 10 and so on, at most an hour apart. In a quiet market or on a closed exchange nothing moves in either, so
nothing changes.

The chart also shows the prices of shares and ETFs from before and after the trading hours. Bots don't see them, neither as
the price nor in the high and low of their candle: few trades make them, and the closed candles don't have them, so a stop
must not go off on one.

A bot ignores a price that comes from a candle too old to be the current one: on 1h candles one that closed more than 75
minutes ago. Stocks get five days more, for weekends and holidays.

## The bot inside the candle

Without streaming, the bot acts at the candle close, so a combo's intrabar stop that the backtest fills inside a
candle is sold at that candle's close. With streaming (the default; `--no-stream` turns it off):

* **Stops and take-profits** of a combo with `--fills intrabar` are sold as soon as the forming candle's low reaches
  the stop or its high a take-profit. The levels are the ones the backtest fills against: worked out at each close
  from the candles so far (entry price, highest close for trailing stops, ATR). Take-profits that scale out sell
  their share; the rest of the position keeps its stop.
* **Risk limits** (daily loss, drawdown, the kill switch) are checked on every price with the open profit at that
  price; with `--close-on-halt` a halt sells at once. The shared daily limit of a [bot set](bots.md#shared-limits) works
  the same way.
* **Entries**, the exit rule and `max_hold` still act at the close, as in the backtest. A limit entry (`limit_pct`,
  `limit_atr`) is bought at the close of the candle it would have filled on.

After a stop, a take-profit or a halt has sold everything, the bot doesn't buy again at the close of that candle, as in the
backtest. The next entry is possible when the candle after it has closed, also when the strategy still wants in. Bots of a
set and `bot run --live` remember that across a restart, and which take-profits they have sold. A dry-run or paper
`bot run` keeps no state, so after a restart it may buy again.

Only prices from after the entry count. A bot that buys while a candle is running ignores how low or high that candle was
before, until it makes a new low or high.

A sale that fails inside the candle (the exchange refuses it, the coins are locked in another order, nothing fills) sends
one `error` [notification](live-trading.md#notifications). The bot tries again after 2 seconds, then 4, 8 and so on, at
most a minute apart, and at every close. You hear of it again when the reason changes, or when it fails after a sale that
worked. A different reason to sell, such as a loss limit while a stop is failing, doesn't wait for that pause.

The bot sells at market, so the fill is the price when the level was seen, which can be worse than the level itself
in a fast market (the backtest fills at the level, or at the open after a gap). Combos with `--fills close` behave as
before: their levels are checked on the close.

## In code

```python
from tradebot.data.stream import open_stream

stream = open_stream("BTC/USDT", "1m")            # or broker=..., engine=..., exchange_id="kraken"
stream.on_tick(lambda t: print(t.price, t.candle))  # runs on the stream's thread
stream.on_state(lambda state, note: print(state, note))
stream.start()
...
stream.stop()
```

`MarketStream` takes any client with ccxt pro's `watch_ohlcv` / `watch_ticker` interface and a poll function, so a
new source is a small adapter (see `YahooStreamClient` in `tradebot/data/stream.py`).
