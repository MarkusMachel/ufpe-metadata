package ufpe

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Keeps a minimum interval between requests to one API. */
class RateLimiter(interval: Duration, private val clock: TimeSource = TimeSource.Monotonic) {
    var interval = interval
        private set

    private val mutex = Mutex()
    private var last: TimeMark? = null

    suspend fun waitTurn() = mutex.withLock {
        last?.let { delay(interval - it.elapsedNow()) }
        last = clock.markNow()
    }

    fun slowDown() {
        interval = (interval * 2).coerceAtMost(1.minutes)
    }
}
