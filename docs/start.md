# Start

The page tradebot opens with: what the markets are doing, and what matters to you today. A click on anything opens the
page behind it. Settings → Appearance → Opening chooses another first page: the chart, or the page that was open last.

## What it shows

* **The map** has eleven stock markets with their change on the day. The dot in a label is filled while that exchange is
  open. A click opens the index in the chart.
* **Under the map**: gold, oil, the euro in dollars, the interest rate of ten-year US government bonds, Bitcoin and
  Ether, with the last weeks as a line. The change of the interest rate is in points: from 5.00% to 5.03% is +0.03.
* **Your portfolio** is the value the Portfolio page last loaded, and its change on the day. The change leaves out
  exchange rates, and is only shown when nearly all of the holdings have a price.
* **World sectors**: each field is about as large as the market value of the sector's largest companies worldwide. A click
  shows them on the [Heat map](heatmap.md) page.
* **Moved most**: three up and three down. Stocks are US-listed companies worth over 10 billion dollars, ETFs come from
  a list of twenty large funds of every kind, and coins from the hundred largest, as traded on Binance.
* **Watchlist**: the first five symbols of the list shown in the chart's sidebar.
* **Coming up**: economic dates of medium and high impact over the next two weeks, and the results of the companies you
  hold or watch.
* **Headlines** from the [news](news.md) sources that are switched on.

A part there is nothing for is left out.

## On the phone

The Android app has the same page as the first place of its navigation bar: the map shows Europe, Africa, Asia and
Australia or both Americas, following the tabs under it (the whole world on a tablet), and the lists of the tabs have every market, the largest coins,
gold, oil and rates. Below come your portfolio, what moved most, your watchlist, the next dates and the headlines. Its
coins under "Moved most" come from the twenty largest. **World sectors** shows what the [Heat map](heatmap.md) page last
loaded, with its time, and is left out until that page was opened once: opening the app downloads nothing for it. A tap
opens that sector there. Settings → First page chooses what the app opens with.

## Good to know

* Every figure is from its market's last trading day. On a weekend or a holiday that isn't the same day everywhere;
  the tooltip has the date.
* A coin's day begins at midnight UTC, as in the chart's daily candles. The Android app counts the last 24 hours, as on its
  other pages.
* Prices are renewed every two minutes while the page is on screen, dates and headlines every 15 minutes. The last
  figures are kept in the [cache folder](data.md#the-cache) (`start.json`), so the page has something to show at once
  and without a network; it then says how old they are.
* Prices come from Yahoo Finance and Binance, without a key, and can be delayed.
