// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.news

/** An RSS 2.0 feed the way CoinDesk and Google News write them: CDATA HTML, dc:date, a <source> element. */
val RSS_FIXTURE = """<?xml version="1.0" encoding="UTF-8"?>
<!-- a comment before the root -->
<rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:atom="http://www.w3.org/2005/Atom">
  <channel>
    <title>Crypto desk</title>
    <atom:link href="https://example.com/rss" rel="self" type="application/rss+xml"/>
    <item>
      <title><![CDATA[Bitcoin ETF inflows hit two-week high as price retakes $64K]]></title>
      <link>https://example.com/btc-etf?utm_source=rss</link>
      <description><![CDATA[<p>Spot <b>bitcoin</b> funds took in&nbsp;more money&hellip;</p>]]></description>
      <pubDate>Sat, 28 Nov 2026 10:15:00 +0000</pubDate>
    </item>
    <item>
      <title>Solana validator update ships with lower fees &amp; faster blocks</title>
      <link>https://example.com/sol-update</link>
      <description>Validators &lt;i&gt;upgraded&lt;/i&gt; overnight.</description>
      <dc:date>2026-11-28T08:00:00Z</dc:date>
      <source url="https://theblock.co">The Block</source>
    </item>
    <item>
      <title>No link here</title>
      <description>Skipped: an item needs a link.</description>
    </item>
    <item>
      <title>Script link</title>
      <link>javascript:alert(1)</link>
    </item>
    <item>
      <title>Odd date</title>
      <link>https://example.com/odd-date</link>
      <pubDate>sometime last week</pubDate>
    </item>
  </channel>
</rss>
"""

/** An Atom feed with namespaced elements, an alternate link next to others and an HTML summary. */
val ATOM_FIXTURE = """<?xml version="1.0" encoding="utf-8"?>
<feed xmlns="http://www.w3.org/2005/Atom">
  <title>Markets</title>
  <link href="https://example.org/" rel="alternate"/>
  <entry>
    <title type="html">NVIDIA suppliers rally after data-centre capex guidance</title>
    <link rel="replies" href="https://example.org/nvda/comments"/>
    <link rel="alternate" type="text/html" href="https://example.org/nvda"/>
    <id>tag:example.org,2026:1</id>
    <published>2026-11-28T09:30:00+01:00</published>
    <updated>2026-11-28T11:00:00Z</updated>
    <summary type="html">&lt;p&gt;Chip suppliers rose as ${'$'}NVDA and AVGO gained.&lt;/p&gt;</summary>
  </entry>
  <entry>
    <title>Fed minutes show officials split</title>
    <link href="https://example.org/fed"/>
    <updated>2026-11-27T22:00:00Z</updated>
  </entry>
</feed>
"""
