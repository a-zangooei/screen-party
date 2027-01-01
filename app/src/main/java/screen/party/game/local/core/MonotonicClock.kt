package screen.party.game.local.core

import android.os.SystemClock

/**
 * Injectable monotonic time source so game engines and network watchdogs
 * never depend on wall-clock time and are deterministically testable on the JVM.
 */
interface MonotonicClock {
    fun nowMs(): Long
}

class AndroidMonotonicClock : MonotonicClock {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()
}

class JvmMonotonicClock : MonotonicClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

class FakeMonotonicClock(private var currentMs: Long = 10_000L) : MonotonicClock {
    override fun nowMs(): Long = currentMs

    fun advanceBy(deltaMs: Long) {
        require(deltaMs >= 0L) { "Monotonic clock cannot move backwards" }
        currentMs += deltaMs
    }

    fun set(timeMs: Long) {
        currentMs = timeMs
    }
}
