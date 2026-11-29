// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.news

import kotlin.math.sqrt

/**
 * News sentiment (desktop #167, src/tradebot/sentiment.py): a score per headline from a small word list for
 * financial headlines (no model, no key, offline). Every known word adds its weight, a negation flips the next three
 * words, an intensifier strengthens the next one; the sum is squashed into -1..+1. Within [NEUTRAL] of 0 is
 * neutral. A rough guide to the tone of the news, not a forecast.
 */
object Sentiment {
    const val NEUTRAL = 0.15
    private const val NORMALISE = 4.0

    private val POSITIVE = mapOf(
        1 to "gain gains gained rise rises rose up higher climb climbs rally rallies rallied advance advances recover " +
            "recovers recovery rebound rebounds rebounded beat beats upgrade upgraded upgrades grow grows growth strong " +
            "stronger strength boost boosts boosted positive profit profits profitable optimism optimistic " +
            "approve approved approval wins win won expands expansion partnership launch launches record inflow inflows " +
            "accumulate accumulation support supports easing eases",
        2 to "surge surges surged soar soars soared jump jumps jumped breakout outperform outperforms breakthrough " +
            "adoption bull bullish upbeat milestone",
        3 to "skyrocket skyrockets skyrocketed boom booms booming blowout",
    )
    private val NEGATIVE = mapOf(
        1 to "fall falls fell down lower drop drops dropped decline declines declined slide slides slid slip slips " +
            "slipped weak weaker weakness cut cuts cutting miss misses missed downgrade downgraded downgrades loss " +
            "losses lose loses lost fear fears worry worries worried concern concerns risk risks warn warns warning " +
            "warned sell-off selloff outflow outflows delay delays delayed probe lawsuit sues sued fine fined ban bans " +
            "banned halt halts halted bearish pessimism pessimistic layoffs recession inflation slump slumps",
        2 to "plunge plunges plunged tumble tumbles tumbled sink sinks sank crash crashes crashed fraud hack hacked " +
            "exploit exploited investigation default defaults bankrupt liquidation liquidations liquidated " +
            "scandal collapses collapsed crisis",
        3 to "collapse bankruptcy catastrophe disaster ponzi insolvent insolvency",
    )

    /** Word → weight; a later list wins a word on both, as the desktop's dict updates do. */
    val LEXICON: Map<String, Int> = buildMap {
        POSITIVE.forEach { (w, words) -> words.split(' ').forEach { put(it, w) } }
        NEGATIVE.forEach { (w, words) -> words.split(' ').forEach { put(it, -w) } }
    }
    private val NEGATIONS = ("not no never without n't fails fail failed unable cannot cant won't wont isn't isnt " +
        "didn't didnt doesn't doesnt hasn't hasnt").split(' ').toSet()
    private val INTENSIFIERS = mapOf(
        "sharply" to 1.5, "sharp" to 1.5, "heavily" to 1.5, "massive" to 1.5, "huge" to 1.5, "major" to 1.3,
        "significantly" to 1.4, "significant" to 1.3, "record" to 1.4, "biggest" to 1.3, "slightly" to 0.6,
        "modestly" to 0.6, "modest" to 0.6, "slight" to 0.6,
    )
    private val WORD = Regex("[a-z][a-z'-]*", RegexOption.IGNORE_CASE)

    /** Sentiment of [text] from -1 (very negative) to +1 (very positive); 0 when no known word is in it. */
    fun scoreText(text: String): Double {
        var total = 0.0
        var negate = 0
        var boost = 1.0
        for (m in WORD.findAll(text)) {
            val word = m.value.lowercase()
            if (word in NEGATIONS) {
                negate = 3 // a negation reaches the next three words
                continue
            }
            INTENSIFIERS[word]?.let {
                boost = it
                continue
            }
            val weight = LEXICON[word]
            if (weight != null) {
                total += weight * boost * (if (negate > 0) -0.8 else 1.0)
                boost = 1.0
            }
            negate = maxOf(0, negate - 1)
        }
        return if (total != 0.0) total / sqrt(total * total + NORMALISE) else 0.0
    }

    /** A headline counts most, its summary adds some. */
    fun scoreItem(title: String, summary: String): Double {
        val head = scoreText(title)
        val s = if (summary.isNotEmpty()) scoreText(summary) else 0.0
        return if (s != 0.0) 0.75 * head + 0.25 * s else head
    }

    fun label(score: Double): String = if (score > NEUTRAL) "positive" else if (score < -NEUTRAL) "negative" else "neutral"

    /** The triangle that goes with a score (colour is never the only cue). */
    fun arrow(score: Double): String = if (score > NEUTRAL) "▲" else if (score < -NEUTRAL) "▼" else "–"

    /** Mean score per hour (epoch ms of the hour's start, UTC) of (published ms, score) pairs, oldest first. */
    fun hourly(scored: List<Pair<Long, Double>>): List<Pair<Long, Double>> =
        scored.groupBy { (t, _) -> t - t.mod(3_600_000L) }.map { (h, v) -> h to v.map { it.second }.average() }.sortedBy { it.first }
}
