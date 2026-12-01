package xyz.wraithnet.phantom.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.wraithnet.phantom.data.ConnectivityProbePlan

/** A blocked control host must not delay an independent, successful HTTPS check. */
internal object ConnectivityProbeRace {
    suspend fun check(
        steps: List<ConnectivityProbePlan.Step>,
        probe: suspend (ConnectivityProbePlan.Step) -> Long,
    ): List<Result<Long>> = coroutineScope {
        require(steps.size <= 2)
        val results = Channel<Result<Long>>(steps.size.coerceAtLeast(1))
        val jobs = steps.mapIndexed { index, step ->
            launch {
                // A fast primary avoids the second request entirely. Preserve
                // the provider-observer retry delay on the later single checks.
                delay(step.pauseBeforeMs + index * 200L)
                val result = try { Result.success(probe(step)) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Exception) { Result.failure(error) }
                results.send(result)
            }
        }
        val observed = mutableListOf<Result<Long>>()
        try {
            for (i in steps.indices) {
                val result = results.receive()
                observed += result
                if ((result.getOrNull() ?: -1L) > 0) break
            }
            observed
        } finally {
            jobs.forEach { it.cancel() }
            results.cancel()
        }
    }
}
