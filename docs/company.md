# Company

One company, fund or coin on one page: at the top a picture of its money, below it six plain questions with their
answers. Click a question (or press Enter on it) for the figures behind the answer.

The page shows the chart's symbol. **Search** opens another one; it stays until the chart's symbol changes. In the
chart's sidebar, **Fundamentals** has an **Open in Company** button. **Open chart** goes back the other way, and **Add
alert** saves a [price alert](alerts.md).

## What it shows

| | At the top | The six questions |
|---|---|---|
| Company | where a year's sales went: costs, tax, profit, and what became of the profit | Is it expensive? Is it growing? Does it earn well? Could debt become a problem? What does it pay you? What do analysts expect? |
| Fund (ETF) | what is inside: stocks, bonds and cash, then sectors or ratings | What is in it? What does it cost? How has it done? How far can it fall? What does it pay you? How big is it? |
| Coin | how many coins there are, and how many can still come | How big is it? How has it done? How far can it fall? Can more coins be made? Is it easy to sell? What does it pay you? |

Ratios, indices, futures and currencies have no page.

## Reading the money flow

* The height of a bar is its amount. Point at one to follow its money; the tooltip has the year before. The buttons at
  the right switch between the business years the source has, four or five.
* **After delivery** is what is left of sales after the direct cost of the product (the gross profit).
* **Other income** comes from outside the business, such as interest or shares in other companies. **From reserves**
  means more was paid to the shareholders than the year's profit.
* A company that made a loss, and a bank or insurer, goes from sales (or income) to all its costs at once.

## Where the figures come from

Yahoo Finance, kept for an hour in the [cache folder](data.md#the-cache) (`company/<symbol>.json`). When it can't be
reached, the last figures are shown with a note at the bottom. What the source doesn't have is left out or called
"Not known", never shown as 0. A few things to know:

* Accounts are in the company's own currency, the price in the listing's. Where the two differ, the past price/earnings
  ratios are left out, as there are no past exchange rates.
* Yahoo sometimes lists another, worthless coin under a well-known ticker. A coin is only shown when its price is close
  to the one on the exchanges.
* Of a fund, Yahoo lists only the largest holdings.

Nothing here is investment advice.
