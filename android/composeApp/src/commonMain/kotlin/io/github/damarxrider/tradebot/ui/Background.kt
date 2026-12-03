// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * The loads that outlive the page that asked for them (#331): they run in the app's scope, so switching tabs doesn't
 * abort a portfolio, an analysis or a new period of the calendar; the page finds the result, or the load still running,
 * when it comes back. One load per [key]: asking again with the same inputs while it runs joins it, other inputs
 * replace it.
 */
class BackgroundLoads(val scope: CoroutineScope) {
    private class Load(val inputs: List<Any?>, val job: Job)

    private val loads = mutableMapOf<String, Load>()
    private val busy = mutableStateMapOf<String, Boolean>()

    /** Whether the load of [key] is still running (Compose state). */
    fun running(key: String): Boolean = busy[key] == true

    fun start(key: String, inputs: List<Any?>, block: suspend () -> Unit): Job {
        val old = loads[key]
        if (old != null && old.job.isActive && old.inputs == inputs) return old.job
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                old?.job?.cancelAndJoin() // its clean-up ends before the new load sets its own flags
                block()
            } finally {
                if (loads[key]?.job === job) busy[key] = false
            }
        }
        loads[key] = Load(inputs, job)
        busy[key] = true
        job.start()
        return job
    }
}

/** The app's loads; a preview or test without it loads in the page, as before. */
val LocalBackground = staticCompositionLocalOf<BackgroundLoads?> { null }

/** Like `LaunchedEffect(inputs)`, but leaving the page doesn't cancel the load (see [BackgroundLoads]). */
@Composable
fun BackgroundLoad(key: String, vararg inputs: Any?, block: suspend () -> Unit) {
    val loads = LocalBackground.current
    LaunchedEffect(key, *inputs) {
        if (loads == null) block() else loads.start(key, inputs.toList(), block)
    }
}

/** For what the user starts (a run, a search, a refresh) and expects to go on when they look elsewhere. */
@Composable
fun rememberAppScope(): CoroutineScope = LocalBackground.current?.scope ?: rememberCoroutineScope()

/** Whether the app's load of [key] runs right now. */
@Composable
fun backgroundRunning(key: String): Boolean = LocalBackground.current?.running(key) == true
