package screen.party.game.local.network.server

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Host-authoritative NTP/SNTP-style clock-offset and RTT estimator per player.
 *
 * Security & fairness properties:
 * - Only host-issued probes (matched by one-time probeId + echoed serverSentAtMs) are accepted.
 * - Keeps a sliding window of recent samples and selects the minimum-RTT sample to resist
 *   transient Wi-Fi spikes and queuing jitter.
 * - Client event timestamps are NEVER blindly trusted: missing, uncalibrated, future,
 *   implausibly old, or pre-signal timestamps fall back cleanly to host receive time.
 *
 * Limitation: Over ordinary consumer Wi-Fi, asymmetric uplink/downlink latency, RF contention,
 * and device touch/display pipeline jitter cannot be eliminated completely. This provides a
 * bounded, tamper-resistant best-effort approximation while keeping the host strictly authoritative.
 */
class ClockSyncTracker(
    private val maxSamples: Int = MAX_SAMPLES,
    private val maxPendingProbesPerPlayer: Int = MAX_PENDING_PROBES_PER_PLAYER,
    private val maxProbeRttMs: Long = MAX_PROBE_RTT_MS,
    private val futureToleranceMs: Long = FUTURE_TOLERANCE_MS,
    private val maxTimestampAgeMs: Long = MAX_TIMESTAMP_AGE_MS,
    private val jitterMarginMs: Long = JITTER_MARGIN_MS,
    private val sampleMaxAgeMs: Long = SAMPLE_MAX_AGE_MS
) {
    companion object {
        const val MAX_SAMPLES: Int = 8
        const val MAX_PENDING_PROBES_PER_PLAYER: Int = 4
        const val MAX_PROBE_RTT_MS: Long = 400L
        const val FUTURE_TOLERANCE_MS: Long = 20L
        const val MAX_TIMESTAMP_AGE_MS: Long = 250L
        const val JITTER_MARGIN_MS: Long = 35L
        const val SAMPLE_MAX_AGE_MS: Long = 30_000L
    }

    data class SyncSample(
        val probeId: Long,
        val rttMs: Long,
        val offsetMs: Long,
        val recordedAtHostMs: Long
    )

    data class SyncEstimate(
        val offsetMs: Long,
        val minRttMs: Long,
        val uncertaintyMs: Long,
        val sampleCount: Int
    )

    data class TimestampValidationResult(
        val effectiveTimeMs: Long,
        val usedFallback: Boolean,
        val reason: String,
        val uncertaintyMs: Long,
        val estimatedOffsetMs: Long?
    )

    private val probeIdCounter = AtomicLong(0L)
    private val pendingProbesByPlayer = ConcurrentHashMap<String, LinkedHashMap<Long, Long>>()
    private val samplesByPlayer = ConcurrentHashMap<String, ArrayDeque<SyncSample>>()
    private val lock = Any()

    fun issueProbe(playerId: String, hostSentAtMs: Long): Long {
        val probeId = probeIdCounter.incrementAndGet()
        synchronized(lock) {
            val map = pendingProbesByPlayer.getOrPut(playerId) { LinkedHashMap() }
            map[probeId] = hostSentAtMs
            while (map.size > maxPendingProbesPerPlayer) {
                val oldestKey = map.entries.firstOrNull()?.key ?: break
                map.remove(oldestKey)
            }
        }
        return probeId
    }

    fun recordProbeReply(
        playerId: String,
        probeId: Long,
        echoedServerSentAtMs: Long,
        clientTimeMs: Long,
        hostReceivedAtMs: Long
    ): SyncEstimate? {
        if (clientTimeMs <= 0L) return null
        val pendingSentAtMs = synchronized(lock) {
            val map = pendingProbesByPlayer[playerId] ?: return null
            val sent = map.remove(probeId) ?: return null
            if (sent != echoedServerSentAtMs) return null
            sent
        }

        val rttMs = hostReceivedAtMs - pendingSentAtMs
        if (rttMs < 0L || rttMs > maxProbeRttMs) {
            return estimateFor(playerId, hostReceivedAtMs)
        }

        // Assuming symmetric half-RTT: hostTime ≈ clientTime + offsetMs
        val offsetMs = (pendingSentAtMs + (rttMs / 2L)) - clientTimeMs
        val sample = SyncSample(
            probeId = probeId,
            rttMs = rttMs,
            offsetMs = offsetMs,
            recordedAtHostMs = hostReceivedAtMs
        )

        synchronized(lock) {
            val deque = samplesByPlayer.getOrPut(playerId) { ArrayDeque() }
            pruneExpiredLocked(deque, hostReceivedAtMs)
            deque.addLast(sample)
            while (deque.size > maxSamples) {
                deque.removeFirst()
            }
            return computeEstimateLocked(deque)
        }
    }

    fun estimateFor(playerId: String, nowHostMs: Long): SyncEstimate? = synchronized(lock) {
        val deque = samplesByPlayer[playerId] ?: return null
        pruneExpiredLocked(deque, nowHostMs)
        computeEstimateLocked(deque)
    }

    fun validateEventTimestamp(
        playerId: String,
        clientSentAtMs: Long,
        receiveNowMs: Long,
        minValidEventTimeMs: Long? = null
    ): TimestampValidationResult {
        if (clientSentAtMs <= 0L) {
            return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "missing_client_timestamp",
                uncertaintyMs = 0L,
                estimatedOffsetMs = null
            )
        }

        val estimate = estimateFor(playerId, receiveNowMs)
            ?: return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "no_sync_estimate",
                uncertaintyMs = 0L,
                estimatedOffsetMs = null
            )

        val estimatedHostTimeMs = runCatching {
            Math.addExact(clientSentAtMs, estimate.offsetMs)
        }.getOrElse {
            return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "timestamp_overflow",
                uncertaintyMs = estimate.uncertaintyMs,
                estimatedOffsetMs = estimate.offsetMs
            )
        }

        if (estimatedHostTimeMs > receiveNowMs + futureToleranceMs) {
            return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "future_timestamp",
                uncertaintyMs = estimate.uncertaintyMs,
                estimatedOffsetMs = estimate.offsetMs
            )
        }

        val maxAllowedLagMs = (estimate.minRttMs + jitterMarginMs)
            .coerceIn(estimate.uncertaintyMs + jitterMarginMs, maxTimestampAgeMs)
        if (estimatedHostTimeMs < receiveNowMs - maxAllowedLagMs) {
            return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "stale_timestamp",
                uncertaintyMs = estimate.uncertaintyMs,
                estimatedOffsetMs = estimate.offsetMs
            )
        }

        if (minValidEventTimeMs != null && minValidEventTimeMs > 0L && estimatedHostTimeMs < minValidEventTimeMs) {
            return TimestampValidationResult(
                effectiveTimeMs = receiveNowMs,
                usedFallback = true,
                reason = "before_signal",
                uncertaintyMs = estimate.uncertaintyMs,
                estimatedOffsetMs = estimate.offsetMs
            )
        }

        val effective = estimatedHostTimeMs.coerceAtMost(receiveNowMs)
        return TimestampValidationResult(
            effectiveTimeMs = effective,
            usedFallback = false,
            reason = "validated_offset",
            uncertaintyMs = estimate.uncertaintyMs,
            estimatedOffsetMs = estimate.offsetMs
        )
    }

    fun removePlayer(playerId: String) {
        synchronized(lock) {
            pendingProbesByPlayer.remove(playerId)
            samplesByPlayer.remove(playerId)
        }
    }

    fun clear() {
        synchronized(lock) {
            pendingProbesByPlayer.clear()
            samplesByPlayer.clear()
        }
    }

    private fun pruneExpiredLocked(deque: ArrayDeque<SyncSample>, nowHostMs: Long) {
        while (deque.isNotEmpty()) {
            val head = deque.peekFirst() ?: break
            if (nowHostMs - head.recordedAtHostMs > sampleMaxAgeMs) {
                deque.removeFirst()
            } else {
                break
            }
        }
    }

    private fun computeEstimateLocked(deque: ArrayDeque<SyncSample>): SyncEstimate? {
        if (deque.isEmpty()) return null
        // Minimum-RTT sample minimizes asymmetric queuing error; prefer newest on RTT tie.
        var best: SyncSample? = null
        for (sample in deque) {
            if (best == null || sample.rttMs < best.rttMs ||
                (sample.rttMs == best.rttMs && sample.recordedAtHostMs >= best.recordedAtHostMs)
            ) {
                best = sample
            }
        }
        val selected = best ?: return null
        return SyncEstimate(
            offsetMs = selected.offsetMs,
            minRttMs = selected.rttMs,
            uncertaintyMs = selected.rttMs / 2L,
            sampleCount = deque.size
        )
    }
}
