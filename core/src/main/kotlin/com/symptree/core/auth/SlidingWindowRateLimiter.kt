package com.symptree.core.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * At most [limit] events per key in any [window] (issue #35). Held in memory: it
 * resets when `core` restarts and is not shared between replicas, which is the
 * size of deployment `core` has today.
 *
 * [tryAcquire] counts an event and answers whether it is within the limit; an
 * event over the limit is not counted, so a caller that keeps knocking is let in
 * again once the window has moved past its earlier events.
 *
 * Each key's check-and-count runs inside the map's own per-key `compute`, and
 * so does the removal of a key whose events have all left the window, so no
 * event is ever counted on a queue the map no longer holds. Keys are swept at
 * most once a window, so a call costs the same however many keys are live.
 */
class SlidingWindowRateLimiter(
    private val limit: Int,
    private val window: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val events = ConcurrentHashMap<String, ArrayDeque<Instant>>()
    private val lastSweep = AtomicReference(Instant.EPOCH)

    /** `null` when the event is allowed, else how long until the key may try again. */
    fun tryAcquire(key: String): Duration? {
        val now = clock.instant()
        val horizon = now.minus(window)
        var wait: Duration? = null
        events.compute(key) { _, existing ->
            val queue = existing ?: ArrayDeque()
            while (queue.isNotEmpty() && !queue.peekFirst().isAfter(horizon)) queue.pollFirst()
            if (queue.size >= limit) {
                wait = Duration.between(horizon, queue.peekFirst()).coerceAtLeast(Duration.ofSeconds(1))
            } else {
                queue.addLast(now)
            }
            queue
        }
        sweepIfDue(now, horizon)
        return wait
    }

    /** Drop every key whose events have all left the window, at most once per window. */
    private fun sweepIfDue(now: Instant, horizon: Instant) {
        val last = lastSweep.get()
        if (last.isAfter(horizon) || !lastSweep.compareAndSet(last, now)) return
        for (key in events.keys) {
            events.computeIfPresent(key) { _, queue ->
                if (queue.isEmpty() || !queue.peekLast().isAfter(horizon)) null else queue
            }
        }
    }
}
