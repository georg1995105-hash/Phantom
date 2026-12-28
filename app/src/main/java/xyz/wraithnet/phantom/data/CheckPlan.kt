package xyz.wraithnet.phantom.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Only fixed public HTTPS 204 endpoints. No subscriber-supplied URLs or identifiers. */
internal enum class CheckTarget(val label: String, val url: String) {
    GOOGLE("Google", "https://www.gstatic.com/generate_204"),
    CLOUDFLARE("Cloudflare", "https://cp.cloudflare.com/generate_204")
}

internal enum class CheckPath { PROFILE, DIRECT }
internal data class CheckStep(val target: CheckTarget, val path: CheckPath)
internal data class CheckReading(val step: CheckStep, val millis: Long?)

internal class CheckInterrupted : Exception()

internal object CheckPlan {
    const val TIMEOUT_MS = 4000

    fun steps(profile: Boolean, direct: Boolean): List<CheckStep> = buildList {
        for (target in CheckTarget.entries) {
            if (profile) add(CheckStep(target, CheckPath.PROFILE))
            if (direct) add(CheckStep(target, CheckPath.DIRECT))
        }
    }

    /** Never substitute a different path after failure. One outstanding call per screen. */
    suspend fun run(
        steps: List<CheckStep>,
        valid: () -> Boolean,
        progress: suspend (CheckStep, List<CheckReading>) -> Unit,
        request: suspend (CheckStep) -> Long?
    ): List<CheckReading> {
        val readings = mutableListOf<CheckReading>()
        for (step in steps) {
            currentCoroutineContext().ensureActive()
            if (!valid()) throw CheckInterrupted()
            progress(step, readings.toList())
            currentCoroutineContext().ensureActive()
            if (!valid()) throw CheckInterrupted()
            val elapsed = try {
                withTimeoutOrNull(TIMEOUT_MS.toLong()) { request(step) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                null
            }
            currentCoroutineContext().ensureActive()
            if (!valid()) throw CheckInterrupted()
            readings += CheckReading(step, elapsed?.takeIf { it > 0 })
        }
        return readings
    }
}
