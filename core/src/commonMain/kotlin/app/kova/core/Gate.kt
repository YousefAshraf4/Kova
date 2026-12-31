package app.kova.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Pauses work and lets it go on. Belongs to the coroutine that does the work, so a preview still runs
 * while the queue is paused.
 */
class Gate : AbstractCoroutineContextElement(Gate) {
    companion object Key : CoroutineContext.Key<Gate>

    private val state = MutableStateFlow(false)
    val paused: StateFlow<Boolean> get() = state
    private var since: TimeMark? = null
    private var breaks = Duration.ZERO

    /** All breaks so far, together with the one that is going on. */
    val rested: Duration get() = breaks + (since?.elapsedNow() ?: Duration.ZERO)

    fun pause() { if (!state.value) { since = TimeSource.Monotonic.markNow(); state.value = true } }
    fun resume() { if (state.value) { breaks = rested; since = null; state.value = false } }

    /** Waits here while paused. */
    suspend fun pass() { state.first { !it } }
}

/** Seconds of work, without the breaks. */
fun clock(gate: Gate?): () -> Double {
    val start = TimeSource.Monotonic.markNow(); val before = gate?.rested ?: Duration.ZERO
    return { (start.elapsedNow() - ((gate?.rested ?: Duration.ZERO) - before)).inWholeMilliseconds / 1000.0 }
}
suspend fun clock() = clock(currentCoroutineContext()[Gate])
