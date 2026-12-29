package com.talosross.summaryyou.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Asked in turn when the chosen Gemini model is busy, over its limit or withdrawn. */
internal val geminiFallbacks = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.6-flash")

private val PASSING = Regex(
    """Status code: (404|429|500|502|503|504)|UNAVAILABLE|RESOURCE_EXHAUSTED|timeout|timed out""",
    RegexOption.IGNORE_CASE
)

/** Whether another model, or a later try, may succeed where this one failed. */
internal fun isPassing(error: Throwable): Boolean = generateSequence(error) { it.cause }
    .take(5)
    .any { PASSING.containsMatchIn(it.message.orEmpty()) }

/**
 * Runs [ask] with each model in turn, then all of them once more after [pause] milliseconds.
 * Any other error, such as a wrong key, is reported at once.
 */
internal suspend fun <T> withModelFallback(
    models: List<String?>,
    pause: Long = 15_000,
    ask: suspend (String?) -> T
): T {
    var last: Exception? = null
    repeat(2) { round ->
        if (round > 0) delay(pause)
        for (model in models) {
            try {
                return ask(model)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isPassing(e)) throw e
                last = e
            }
        }
    }
    throw last ?: IllegalStateException("No model to ask")
}
