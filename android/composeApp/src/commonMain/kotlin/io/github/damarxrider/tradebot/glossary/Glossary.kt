// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.glossary

/*
 * Plain-language explanations of the trading and optimizer terms (desktop #70, src/tradebot/glossary.py): one place
 * for the texts, so the phone's KPI tiles, chips and its Glossary screen say what the desktop's tooltips say.
 */
object Glossary {
    private val tables = listOf(TERMS, METRICS, OBJECTIVES, METHODS, AGGREGATES, STRATEGIES)

    /** The explanation for a term's key (desktop `explain`), or null. */
    fun explain(key: String): String? = tables.firstNotNullOfOrNull { it[key] }

    /** Labels the app shows, mapped to the glossary's keys where they differ. */
    private val ALIASES = mapOf(
        "return" to "total_return", "total return" to "total_return", "max drawdown" to "max_drawdown", "drawdown" to "max_drawdown",
        "vs buy & hold (xirr)" to "vs buy & hold", "vs b&h" to "vs buy & hold", "trades" to "trades", "win rate" to "win_rate",
        "profit factor" to "profit_factor", "per trade" to "expectancy", "expectancy" to "expectancy", "avg win" to "avg_win",
        "avg loss" to "avg_loss", "time in market" to "exposure", "exposure" to "exposure", "cagr" to "cagr", "sortino" to "sortino",
        "sharpe" to "sharpe", "calmar" to "calmar", "xirr" to "xirr", "monte carlo" to "monte_carlo", "walk-forward" to "walk-forward",
        "genetic" to "ga", "particle swarm" to "pso", "in-sample" to "in-sample", "out-of-sample" to "out-of-sample",
        "longest losing streak" to "longest_losing_streak", "time under water" to "time_under_water", "avg holding" to "avg_holding_days",
    )

    /** The explanation for a label as shown ("Max drawdown", "Win rate"), or null. */
    fun explainLabel(label: String): String? {
        val l = label.trim().lowercase()
        return ALIASES[l]?.let { explain(it) } ?: explain(l) ?: explain(l.replace(' ', '_')) ?: explain(l.substringBefore(" (").replace(' ', '_'))
    }

    private val ABBREVIATIONS = mapOf("xirr" to "XIRR", "cagr" to "CAGR", "ga" to "Genetic algorithm", "pso" to "Particle swarm", "dca" to "DCA", "sma" to "SMA", "macd" to "MACD", "rsi" to "RSI", "wf" to "Walk-forward", "evo" to "Evolve", "mvrv" to "MVRV")

    /** "max_drawdown" -> "Max drawdown", "xirr" -> "XIRR". */
    fun title(key: String): String {
        ABBREVIATIONS[key]?.let { return it }
        val words = key.replace('_', ' ').split(' ').filter { it.isNotEmpty() }.map { w -> ABBREVIATIONS[w] ?: w }
        return words.joinToString(" ").replaceFirstChar { it.uppercase() }
    }

    /** Every term once (by text), sorted by title, for the Glossary screen. */
    val entries: List<Pair<String, String>> by lazy {
        tables.flatMap { it.entries }.distinctBy { it.value }.map { title(it.key) to it.value }.sortedBy { it.first.lowercase() }
    }
}
