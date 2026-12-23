// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals

/** The volatility model must count the candles a year really has (desktop tests/test_sizing.py). */
class SizingYearTest {
    private fun assertHitsTarget(time: DoubleArray) {
        val years = (time.last() - time.first()) / SECONDS_PER_YEAR
        val perCandle = 0.05 / sqrt(time.size / years) // 5% volatility a year
        var log = 0.0
        val close = DoubleArray(time.size) { log += if (it % 2 == 1) perCandle else -perCandle; 100 * exp(log) }
        val o = Ohlc(close, close, close, close, time = time)
        val size = sizeMultiplier(
            SizingModel.Vol, o, DoubleArray(time.size) { 1.0 }, mapOf("target_vol" to 0.02, "window" to 20.0),
        )
        for (t in 30 until size.size) assertEquals(0.4, size[t], 0.004, "candle $t")
    }

    private val weekdays = (0 until 2100).filter { it % 7 < 5 }.map { 1_577_664_000.0 + it * 86_400.0 } // from a Monday

    @Test
    fun dailyStockCandles() = assertHitsTarget(weekdays.toDoubleArray())

    @Test
    fun hourlyStockCandles() =
        assertHitsTarget(weekdays.take(300).flatMap { d -> (14..20).map { d + it * 3600.0 } }.toDoubleArray())

    @Test
    fun dailyCryptoCandles() = assertHitsTarget(DoubleArray(1500) { 1_577_664_000.0 + it * 86_400.0 })
}
