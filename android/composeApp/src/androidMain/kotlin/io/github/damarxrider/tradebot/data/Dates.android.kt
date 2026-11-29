// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import java.time.ZoneId
import java.time.ZonedDateTime

actual fun zonedMillis(day: Day, hour: Int, minute: Int, zone: String): Long =
    ZonedDateTime.of(day.year, day.month, day.day, hour, minute, 0, 0, ZoneId.of(zone)).toInstant().toEpochMilli()
