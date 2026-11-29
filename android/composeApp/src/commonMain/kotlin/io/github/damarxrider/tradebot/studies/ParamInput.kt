// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.ParamSpec

/** A parameter field's text read as the indicator's value, or why it can't be. */
sealed interface ParamCheck {
    data class Valid(val value: Double) : ParamCheck
    data class Invalid(val message: String) : ParamCheck
}

/** "2 to 400": what the form shows under a field. A share reads as a fraction; 40 for 40 % is accepted too. */
fun rangeText(spec: ParamSpec): String = "${formatParam(spec, spec.low)} to ${formatParam(spec, spec.high)}"

/**
 * Reads [text] for [spec] as the form takes it: a number (comma or point as decimal mark), a whole number where
 * the indicator wants one, a share as 0.5 or 50, and inside the range the registry offers. The desktop lets rules
 * go outside that range; the phone's form keeps to it so a slip of the thumb can't ask for an SMA 40000.
 */
fun checkParam(spec: ParamSpec, text: String): ParamCheck {
    val cleaned = text.trim().replace(',', '.')
    if (cleaned.isEmpty()) return ParamCheck.Invalid("Enter a number")
    val number = cleaned.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return ParamCheck.Invalid("Not a number")
    if (spec.integer && number != number.toLong().toDouble()) return ParamCheck.Invalid("Must be a whole number")
    val value = try {
        spec.resolve(number)
    } catch (e: IllegalArgumentException) {
        return ParamCheck.Invalid("Must be ${rangeText(spec)}")
    }
    if (value < spec.low || value > spec.high) return ParamCheck.Invalid("Must be ${rangeText(spec)}")
    return ParamCheck.Valid(value)
}

/** The text a field starts with for [value]. */
fun paramText(spec: ParamSpec, value: Double): String = formatParam(spec, value)

/** Every field of [indicator] checked; [Form.params] is null while one is invalid. */
fun checkForm(indicator: Indicator, texts: Map<String, String>): Form {
    val checks = indicator.params.associate { it.name to checkParam(it, texts[it.name].orEmpty()) }
    val errors = checks.mapNotNull { (name, c) -> (c as? ParamCheck.Invalid)?.let { name to it.message } }.toMap()
    val params = if (errors.isEmpty()) checks.mapValues { (it.value as ParamCheck.Valid).value } else null
    return Form(params, errors)
}

class Form(val params: Map<String, Double>?, val errors: Map<String, String>)

/** "period" → "Period", "vol_period" → "Vol period". */
fun paramLabel(spec: ParamSpec): String = spec.name.replace('_', ' ').replaceFirstChar { it.uppercase() }
