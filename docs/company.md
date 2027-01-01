# Company

One company, fund or coin on one page: at the top a picture of its money, below it plain questions with their
answers. Click a question (or press Enter on it) for the figures behind the answer, and for many of a fund's and a
coin's also their history over one year, five years or all there is.

The page and the [chart](chart.md) always show the same symbol. **Search** opens another one, and the chart then has it
too, as it does when the Start page or the chart's **Fundamentals** panel (**Open in Company**) opens one here. The chart
loads it the next time it is shown. With several [panels](chart.md#panels-desktop) only the active one changes, and the
others when they follow its symbol. **Open chart** goes to the chart, and **Add alert** saves a [price alert](alerts.md).

## What it shows

| | At the top | The questions |
|---|---|---|
| Company | where a year's sales went: costs, tax, profit, and what became of the profit | Is it expensive? Is it growing? Does it earn well? Could debt become a problem? What does it pay you? What do analysts expect? |
| Fund (ETF) | what is inside: stocks, bonds and cash, then sectors or ratings | **What you buy:** its holdings, how expensive its companies are, what a rise of interest rates does to a bond fund, its size. **What it costs you:** the fee, its price against the value of what it holds, the gap between buying and selling. **How it moves:** returns, the largest fall, daily swings, what it moves with, payments |
| Coin | how many coins there are, and how many can still come | **The coin:** its size, its limit, the companies that hold it. **Its network:** active wallets, transactions, transfers, money moved, fees, whether holders are in profit, coins on exchanges. **Its market:** returns, the largest fall, daily swings, what it moves with, trading volume, what traders bet on |

A question the sources have nothing for is left out for funds and coins.

The Android app has the same page under Markets → Company, with the money as bars under each other. Tap a question for
its figures; **Open in Company** is in the chart's sheet under Info.

Ratios, indices, futures and currencies have no page. With one of them on the chart, the page keeps what it showed
before, and the chart keeps its own.

## Reading the money flow

* The height of a bar is its amount. Point at one to follow its money; the tooltip has the year before. The buttons at
  the right switch between the business years the sources have: up to eleven for a company that reports to the American
  stock exchange authority (SEC), four or five for others.
* **After delivery** is what is left of sales after the direct cost of the product (the gross profit).
* **Other income** comes from outside the business, such as interest or shares in other companies. **From reserves**
  means more was paid to the shareholders than the year's profit.
* A company that made a loss, and a bank or insurer, goes from sales (or income) to all its costs at once.

## A coin's network

* **Traded on exchanges** is added up over the exchanges. What moves **on the chain** is a figure of its own and never
  mixed with it.
* The chain is always the coin's own. Ether traded as a token on Solana doesn't count for Ether, and a wrapped coin
  (WBTC, WETH) shows the network of the coin itself.
* Wallets, transactions and transfers are known for about 140 coins, most since their first day; Solana is not among
  them. The dollars moved on the chain are known for Bitcoin only. Other chains show what is traded in their apps.
* A wallet is an address, not a person: one person can have many, and an exchange has one for thousands.
* All of it is shown as averages of a week. The last weeks can still be corrected by the source.

## Where the figures come from

Yahoo Finance, which has a company's last four or five business years, kept for an hour in the [cache folder](data.md#the-cache) (`company/<symbol>.json`). When it can't be
reached, the last figures are shown with a note at the bottom. What the source doesn't have is left out or called
"Not known", never shown as 0. A coin's network comes from Coin Metrics, DefiLlama and blockchain.info,
its funding from Binance, the mood of the market from alternative.me and the companies that hold it from CoinGecko, all
without a key and kept for half a day. They take a few seconds longer, so the page is shown without them first. A few
things to know:

* The years before Yahoo's come from the reports to the SEC, kept for a week. American companies are there, and those
  from elsewhere that are also listed in the US (SAP, Novo Nordisk, Toyota). A figure is only used when it agrees with
  Yahoo's in the years both have. For the others the answer says that earlier years are not known.
* Accounts are in the company's own currency, the price in the listing's. Where the two differ, the past price/earnings
  ratios are left out, as there are no past exchange rates.
* Yahoo sometimes lists another, worthless coin under a well-known ticker. A coin is only shown when its price is close
  to the one on the exchanges.
* Of a fund, Yahoo lists only the largest holdings. How much money flows in and out of a fund is not in any free source.
* A fund's price is compared with the value of what it holds only for funds listed in the US: elsewhere the source
  doesn't name the currency of that value.

Nothing here is investment advice.
