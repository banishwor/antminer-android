package com.example.antminerconnectiontest.domain.diagnosis

import com.example.antminerconnectiontest.domain.model.LiveIdentity
import com.example.antminerconnectiontest.domain.model.MinerMerge
import com.example.antminerconnectiontest.domain.model.MinerPool
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure, stateful early-warning diagnosis engine for stock Bitmain Antminers.
 *
 * Key invariants:
 *  - Zero Android dependencies (reusable by :relay-lite later).
 *  - Identity gate: diagnoses ONLY when [LiveIdentity.Verdict.isProven] is true.
 *    A stranger's miner at the same IP produces ZERO events and never pollutes
 *    a saved worker's baseline/history.
 *  - Unknown telemetry stays unknown; invalid sensor values (e.g. temp 255)
 *    are emitted as [DiagnosisCause.SENSOR_INVALID] and excluded from heating.
 *  - State-change only: emits one [DiagnosisTransition.Raised] when a condition
 *    starts, [DiagnosisTransition.Escalated] on WARNING -> CRITICAL, and one
 *    [DiagnosisTransition.Recovered] when it clears past hysteresis margins.
 *  - Conflicting independent causes emit [DiagnosisCause.UNCLEAR] listing all
 *    checked signals instead of silently guessing.
 */
class DiagnosisEngine(
    private val maxHistoryPerMiner: Int = 50
) {
    companion object {
        const val CHIP_WARN_C = 75
        const val CHIP_CRIT_C = 85
        const val CHIP_CLEAR_C = 72 // 3°C hysteresis

        const val PCB_WARN_C = 65
        const val PCB_CRIT_C = 70
        const val PCB_CLEAR_C = 62 // 3°C hysteresis

        const val RATE_OF_RISE_WARN_C_PER_MIN = 4.0
        const val RATE_OF_RISE_CRIT_C_PER_MIN = 8.0

        const val INVALID_TEMP_HIGH = 200 // catches 255 / sentinel values
        const val INVALID_TEMP_LOW = -40

        const val HASHRATE_DROP_RATIO = 0.80
        const val FAN_PEER_DROP_RATIO = 0.70

        private const val HISTORY_WINDOW_MS = 10 * 60 * 1000L
        private const val RECOVERY_COOLDOWN_MS = 45_000L
    }

    private data class TempPoint(val timestampMs: Long, val chipMax: Int?, val pcbMax: Int?)

    private data class Candidate(
        val cause: DiagnosisCause,
        val severity: DiagnosisSeverity,
        val confidence: DiagnosisConfidence,
        val title: String,
        val summary: String,
        val evidence: List<String>,
        val action: String
    )

    private class MinerState(val workerDisplay: String) {
        val tempHistory = ArrayDeque<TempPoint>()
        var lastUptimeSec: Long? = null
        var wasUnreachable: Boolean = false
        var lastTotalHwErrors: Long? = null
        var lastAcceptedShares: Long? = null
        var lastShareProgressMs: Long? = null
        var expectedAsicsPerChain: Int? = null
        var baselineFanMedianRpm: Int? = null
        var logCursor: LogCursor? = null

        val activeEvents = LinkedHashMap<DiagnosisCause, DiagnosisEvent>()
        val clearSinceMs = HashMap<DiagnosisCause, Long>()
        val history = ArrayDeque<DiagnosisEvent>()
        var seq = 0L
    }

    private val states = LinkedHashMap<String, MinerState>()

    /** Returns the incremental log cursor stored for a proven worker key, or null. */
    fun logCursorFor(workerName: String): LogCursor? {
        val key = MinerMerge.normalizeWorkerName(workerName)
        return states[key]?.logCursor
    }

    fun updateLogCursor(workerName: String, cursor: LogCursor) {
        val key = MinerMerge.normalizeWorkerName(workerName)
        if (key.isBlank()) return
        states.getOrPut(key) { MinerState(workerName.trim()) }.logCursor = cursor
    }

    fun activeEventsFor(workerName: String): List<DiagnosisEvent> {
        val key = MinerMerge.normalizeWorkerName(workerName)
        return states[key]?.activeEvents?.values?.toList().orEmpty()
    }

    fun historyFor(workerName: String): List<DiagnosisEvent> {
        val key = MinerMerge.normalizeWorkerName(workerName)
        return states[key]?.history?.toList().orEmpty()
    }

    /** Returns combined history across every tracked worker (most recent first). */
    fun allHistory(): List<DiagnosisEvent> =
        states.values.flatMap { it.history }.sortedByDescending { it.lastSeenMs }

    /** Seeds persisted history on startup without re-emitting alerts or active popups. */
    fun seedHistory(events: List<DiagnosisEvent>) {
        if (events.isEmpty()) return
        val grouped = events.groupBy { it.workerKey }
        for ((key, list) in grouped) {
            if (key.isBlank()) continue
            val sample = list.first()
            val state = states.getOrPut(key) { MinerState(sample.workerDisplay.ifBlank { key }) }
            val existingIds = state.history.map { it.id }.toSet()
            val merged = (state.history.toList() + list.filterNot { it.id in existingIds })
                .sortedByDescending { it.lastSeenMs }
                .take(maxHistoryPerMiner)
            state.history.clear()
            state.history.addAll(merged)
            // Advance seq beyond any persisted event ID suffix to avoid collisions.
            val maxSeq = merged.mapNotNull { it.id.substringAfterLast('_').toLongOrNull() }.maxOrNull() ?: 0L
            if (maxSeq > state.seq) state.seq = maxSeq
        }
    }

    fun acknowledge(workerName: String, eventId: String) {
        val key = MinerMerge.normalizeWorkerName(workerName)
        val state = states[key] ?: return
        state.activeEvents.entries.forEach { (cause, ev) ->
            if (ev.id == eventId) {
                state.activeEvents[cause] = ev.copy(acknowledged = true)
            }
        }
        val updatedHistory = state.history.map { if (it.id == eventId) it.copy(acknowledged = true) else it }
        state.history.clear()
        state.history.addAll(updatedHistory)
    }

    /**
     * Evaluates one telemetry sample (+ optional newly parsed log events) for
     * a miner. Returns ONLY state-change transitions (Raised / Escalated / Recovered).
     *
     * Refuses to run when [identityVerdict] is not proven.
     */
    fun evaluate(
        expectedWorker: String,
        identityVerdict: LiveIdentity.Verdict,
        sample: MinerTelemetrySample,
        logEvents: List<LogEvent> = emptyList(),
        expectedAsicsPerChain: Int? = null
    ): List<DiagnosisTransition> {
        if (!identityVerdict.isProven) return emptyList()
        val workerDisplay = identityVerdict.actualWorker?.trim().takeUnless { it.isNullOrBlank() }
            ?: expectedWorker.trim()
        val key = MinerMerge.normalizeWorkerName(workerDisplay)
        if (key.isBlank()) return emptyList()

        val state = states.getOrPut(key) { MinerState(workerDisplay) }
        if (expectedAsicsPerChain != null && expectedAsicsPerChain > 0) {
            state.expectedAsicsPerChain = expectedAsicsPerChain
        }

        val now = sample.timestampMs
        val candidates = mutableListOf<Candidate>()

        // 1. Sensor invalid check (never feed 255 / sentinel temps into heating)
        val stats = sample.stats
        val invalidTempEvidence = mutableListOf<String>()
        var validMaxChip: Int? = null
        var validMaxPcb: Int? = null

        if (stats != null) {
            val allChipTemps = mutableListOf<Int>()
            val allPcbTemps = mutableListOf<Int>()
            if (stats.maxChipTemp != 0) allChipTemps += stats.maxChipTemp
            if (stats.maxPcbTemp != 0) allPcbTemps += stats.maxPcbTemp
            stats.chains.forEach { ch ->
                if (ch.chipMaxTemp != 0) allChipTemps += ch.chipMaxTemp
                allChipTemps.addAll(ch.chipTemps.filter { it != 0 })
                if (ch.pcbMaxTemp != 0) allPcbTemps += ch.pcbMaxTemp
                allPcbTemps.addAll(ch.pcbTemps.filter { it != 0 })
            }

            allChipTemps.filter { isInvalidTemp(it) }.distinct().forEach {
                invalidTempEvidence += "Invalid chip temp reading: $it °C"
            }
            allPcbTemps.filter { isInvalidTemp(it) }.distinct().forEach {
                invalidTempEvidence += "Invalid PCB temp reading: $it °C"
            }

            validMaxChip = allChipTemps.filterNot { isInvalidTemp(it) }.maxOrNull()
            validMaxPcb = allPcbTemps.filterNot { isInvalidTemp(it) }.maxOrNull()
        }

        if (invalidTempEvidence.isNotEmpty()) {
            candidates += Candidate(
                cause = DiagnosisCause.SENSOR_INVALID,
                severity = DiagnosisSeverity.WARNING,
                confidence = DiagnosisConfidence.HIGH,
                title = "Invalid temperature sensor reading",
                summary = "One or more temperature sensors returned impossible values (ignored for overheat calculation).",
                evidence = invalidTempEvidence,
                action = "Inspect temperature sensor / hashboard cable and check control board logs."
            )
        }

        // Track valid temperature history for rate-of-rise detection
        if (sample.isOnline && (validMaxChip != null || validMaxPcb != null)) {
            state.tempHistory.addLast(TempPoint(now, validMaxChip, validMaxPcb))
            while (state.tempHistory.isNotEmpty() && now - state.tempHistory.first().timestampMs > HISTORY_WINDOW_MS) {
                state.tempHistory.removeFirst()
            }
        }

        val chipRisePerMin = computeMaxRisePerMin(state.tempHistory) { it.chipMax }
        val pcbRisePerMin = computeMaxRisePerMin(state.tempHistory) { it.pcbMax }

        // 2. Heating diagnosis
        evaluateHeating(validMaxChip, validMaxPcb, chipRisePerMin, pcbRisePerMin, logEvents)?.let(candidates::add)

        // 3. Fan failure diagnosis
        evaluateFans(sample, state, chipRisePerMin, pcbRisePerMin)?.let(candidates::add)

        // 4. Chip / hashboard diagnosis
        evaluateChips(sample, state, logEvents)?.let(candidates::add)

        // 5. Internet / pool diagnosis
        evaluatePool(sample, state, logEvents)?.let(candidates::add)

        // 6. Power / restart diagnosis
        evaluatePowerRestart(sample, state, logEvents)?.let(candidates::add)

        // Update baselines / last-seen markers after evaluating
        if (!sample.isOnline) {
            state.wasUnreachable = true
        } else {
            state.wasUnreachable = false
            sample.summary?.elapsedSeconds?.let { state.lastUptimeSec = it }
            stats?.let {
                state.lastTotalHwErrors = it.totalHwErrors
                val maxChainAsics = it.chains.maxOfOrNull { c -> c.asicCount } ?: 0
                if (state.expectedAsicsPerChain == null && maxChainAsics >= 10) {
                    state.expectedAsicsPerChain = maxChainAsics
                }
            }
        }

        // If 2+ independent major causes fire simultaneously with similar severity -> UNCLEAR
        val finalCandidates = resolveConflicts(candidates, sample)

        return applyTransitions(state, key, finalCandidates, now, validMaxChip, validMaxPcb)
    }

    private fun isInvalidTemp(temp: Int): Boolean = temp >= INVALID_TEMP_HIGH || temp < INVALID_TEMP_LOW

    private fun computeMaxRisePerMin(
        history: ArrayDeque<TempPoint>,
        selector: (TempPoint) -> Int?
    ): Double? {
        if (history.size < 2) return null
        val latest = history.last()
        val latestVal = selector(latest) ?: return null
        var maxRise: Double? = null
        for (i in history.size - 2 downTo 0) {
            val prev = history[i]
            val prevVal = selector(prev) ?: continue
            val dtSec = (latest.timestampMs - prev.timestampMs) / 1000.0
            if (dtSec < 15.0) continue // avoid amplifying single-sample jitter
            if (dtSec > 300.0) break
            val risePerMin = ((latestVal - prevVal) / dtSec) * 60.0
            if (maxRise == null || risePerMin > maxRise) {
                maxRise = risePerMin
            }
        }
        return maxRise
    }

    private fun evaluateHeating(
        chipMax: Int?,
        pcbMax: Int?,
        chipRise: Double?,
        pcbRise: Double?,
        logEvents: List<LogEvent>
    ): Candidate? {
        val evidence = mutableListOf<String>()
        var severity: DiagnosisSeverity? = null
        var confidence = DiagnosisConfidence.MEDIUM

        fun escalate(s: DiagnosisSeverity) {
            if (severity == null || s == DiagnosisSeverity.CRITICAL) severity = s
        }

        if (chipMax != null) {
            when {
                chipMax >= CHIP_CRIT_C -> {
                    escalate(DiagnosisSeverity.CRITICAL)
                    confidence = DiagnosisConfidence.HIGH
                    evidence += "Chip temp ${chipMax} °C (critical ≥ ${CHIP_CRIT_C} °C)"
                }
                chipMax >= CHIP_WARN_C -> {
                    escalate(DiagnosisSeverity.WARNING)
                    evidence += "Chip temp ${chipMax} °C (warning ≥ ${CHIP_WARN_C} °C)"
                }
            }
        }

        if (pcbMax != null) {
            when {
                pcbMax >= PCB_CRIT_C -> {
                    escalate(DiagnosisSeverity.CRITICAL)
                    confidence = DiagnosisConfidence.HIGH
                    evidence += "PCB temp ${pcbMax} °C (critical ≥ ${PCB_CRIT_C} °C)"
                }
                pcbMax >= PCB_WARN_C -> {
                    escalate(DiagnosisSeverity.WARNING)
                    evidence += "PCB temp ${pcbMax} °C (warning ≥ ${PCB_WARN_C} °C)"
                }
            }
        }

        val bestRise = listOfNotNull(chipRise, pcbRise).maxOrNull()
        if (bestRise != null) {
            when {
                bestRise >= RATE_OF_RISE_CRIT_C_PER_MIN -> {
                    escalate(DiagnosisSeverity.CRITICAL)
                    confidence = DiagnosisConfidence.HIGH
                    evidence += "Rapid temperature rise: +${fmt(bestRise)} °C/min (critical ≥ +${RATE_OF_RISE_CRIT_C_PER_MIN.toInt()} °C/min)"
                }
                bestRise >= RATE_OF_RISE_WARN_C_PER_MIN -> {
                    escalate(DiagnosisSeverity.WARNING)
                    evidence += "Temperature climbing: +${fmt(bestRise)} °C/min (warning ≥ +${RATE_OF_RISE_WARN_C_PER_MIN.toInt()} °C/min)"
                }
            }
        }

        val tempLogs = logEvents.filter {
            it.type == LogEventType.OVER_MAX_TEMP || it.type == LogEventType.VOLTAGE_STEP_DOWN
        }
        if (tempLogs.isNotEmpty()) {
            val hasOverMax = tempLogs.any { it.type == LogEventType.OVER_MAX_TEMP }
            escalate(if (hasOverMax) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING)
            confidence = DiagnosisConfidence.HIGH
            tempLogs.take(3).forEach { evidence += "Log: ${it.rawLine}" }
        }

        val finalSeverity = severity ?: return null
        val summary = if (finalSeverity == DiagnosisSeverity.CRITICAL) {
            "Critical overheating detected — risk of firmware thermal stop or board damage."
        } else {
            "Temperatures or rate-of-rise above normal operating range."
        }
        return Candidate(
            cause = DiagnosisCause.HEATING,
            severity = finalSeverity,
            confidence = confidence,
            title = if (finalSeverity == DiagnosisSeverity.CRITICAL) "Overheating — Critical" else "Heating Warning",
            summary = summary,
            evidence = evidence,
            action = "Check fans/airflow and ambient intake immediately."
        )
    }

    private fun evaluateFans(
        sample: MinerTelemetrySample,
        state: MinerState,
        chipRise: Double?,
        pcbRise: Double?
    ): Candidate? {
        val fans = sample.stats?.fans ?: return null
        if (fans.isEmpty()) return null

        val evidence = mutableListOf<String>()
        val stopped = fans.filter { it.rpm <= 0 }
        if (stopped.isNotEmpty()) {
            stopped.forEach { evidence += "Fan ${it.fanIndex} stopped (0 RPM)" }
            return Candidate(
                cause = DiagnosisCause.FAN_FAILURE,
                severity = DiagnosisSeverity.CRITICAL,
                confidence = DiagnosisConfidence.HIGH,
                title = "Fan failure — 0 RPM",
                summary = "${stopped.size} fan(s) stopped spinning. Overheating can follow within minutes.",
                evidence = evidence,
                action = "Check fans/airflow now and inspect fan connectors."
            )
        }

        val sortedRpms = fans.map { it.rpm }.sorted()
        val median = sortedRpms[sortedRpms.size / 2]
        if (state.baselineFanMedianRpm == null && median >= 2500) {
            state.baselineFanMedianRpm = median
        }
        val reference = maxOf(median, state.baselineFanMedianRpm ?: 0)
        val climbing = (chipRise ?: 0.0) >= RATE_OF_RISE_WARN_C_PER_MIN || (pcbRise ?: 0.0) >= RATE_OF_RISE_WARN_C_PER_MIN
        val dropped = fans.filter { reference > 0 && it.rpm < (reference * FAN_PEER_DROP_RATIO).roundToInt() }

        if (dropped.isNotEmpty() && climbing) {
            dropped.forEach {
                evidence += "Fan ${it.fanIndex}: ${it.rpm} RPM vs ~${reference} RPM peer/baseline"
            }
            return Candidate(
                cause = DiagnosisCause.FAN_FAILURE,
                severity = DiagnosisSeverity.WARNING,
                confidence = DiagnosisConfidence.MEDIUM,
                title = "Fan speed collapsed while temps climbing",
                summary = "Airflow appears restricted or a fan is failing while temperatures rise.",
                evidence = evidence,
                action = "Check fans/airflow and clear dust/obstructions."
            )
        }

        return null
    }

    private fun evaluateChips(
        sample: MinerTelemetrySample,
        state: MinerState,
        logEvents: List<LogEvent>
    ): Candidate? {
        val evidence = mutableListOf<String>()
        var severity: DiagnosisSeverity? = null
        var confidence = DiagnosisConfidence.MEDIUM
        var worstChain: Int? = null

        fun escalate(s: DiagnosisSeverity) {
            if (severity == null || s == DiagnosisSeverity.CRITICAL) severity = s
        }

        val chains = sample.stats?.chains.orEmpty()
        val expectedAsics = state.expectedAsicsPerChain
        val maxChainRate = chains.maxOfOrNull { it.realHashrateTh } ?: 0.0

        chains.forEach { ch ->
            if (expectedAsics != null && expectedAsics >= 10 && ch.asicCount < expectedAsics) {
                escalate(if (ch.asicCount == 0 || ch.asicCount < expectedAsics / 2) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING)
                confidence = DiagnosisConfidence.HIGH
                worstChain = worstChain ?: ch.chainIndex
                evidence += "Chain ${ch.chainIndex}: ASICs ${ch.asicCount}/$expectedAsics"
            }
            if (ch.asicStatusString.contains('x', ignoreCase = true)) {
                escalate(DiagnosisSeverity.WARNING)
                worstChain = worstChain ?: ch.chainIndex
                evidence += "Chain ${ch.chainIndex}: faulty ASIC status ('x' detected)"
            }
            if (maxChainRate > 0.0 && ch.realHashrateTh < maxChainRate * 0.65) {
                escalate(if (ch.realHashrateTh <= 0.0) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING)
                worstChain = worstChain ?: ch.chainIndex
                evidence += "Chain ${ch.chainIndex}: ${fmt(ch.realHashrateTh)} TH/s vs ${fmt(maxChainRate)} TH/s peer"
            }
        }

        val totalHw = sample.stats?.totalHwErrors
        val prevHw = state.lastTotalHwErrors
        if (totalHw != null && prevHw != null && totalHw - prevHw >= 50) {
            escalate(DiagnosisSeverity.WARNING)
            evidence += "HW errors rising (+${totalHw - prevHw} since last poll)"
        }

        val chipLogs = logEvents.filter {
            it.type == LogEventType.BAD_ASIC ||
                it.type == LogEventType.PLL_ERROR ||
                it.type == LogEventType.POWER_OFF_HASHBOARD ||
                (it.type == LogEventType.FIND_ASIC_COUNT && expectedAsics != null && (it.asicCount ?: Int.MAX_VALUE) < expectedAsics)
        }
        if (chipLogs.isNotEmpty()) {
            val criticalLog = chipLogs.any {
                it.type == LogEventType.POWER_OFF_HASHBOARD ||
                    (it.type == LogEventType.FIND_ASIC_COUNT && (it.asicCount ?: 0) < (expectedAsics ?: 77) / 2)
            }
            escalate(if (criticalLog) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING)
            confidence = DiagnosisConfidence.HIGH
            chipLogs.forEach {
                worstChain = worstChain ?: it.chainIndex
                evidence += "Log: ${it.rawLine}"
            }
        }

        val finalSeverity = severity ?: return null
        val chainLabel = worstChain?.let { " on chain $it" }.orEmpty()
        val dropPrefix = hashrateDropSummary(sample)
        val action = worstChain?.let { "Check chain $it ribbon cable and hashboard power." }
            ?: "Inspect hashboard ribbon cables and ASIC error logs."
        return Candidate(
            cause = DiagnosisCause.CHIP_ISSUE,
            severity = finalSeverity,
            confidence = confidence,
            title = "Chip / hashboard issue$chainLabel",
            summary = "${dropPrefix}Likely chip/hashboard fault$chainLabel.",
            evidence = evidence.take(6),
            action = action
        )
    }

    private fun evaluatePool(
        sample: MinerTelemetrySample,
        state: MinerState,
        logEvents: List<LogEvent>
    ): Candidate? {
        val evidence = mutableListOf<String>()
        val pools: List<MinerPool> = sample.pools
        val primary = pools.firstOrNull { it.priority == 0 } ?: pools.minByOrNull { it.priority }
        val poolDown = primary != null && !primary.status.equals("Alive", ignoreCase = true)
        if (poolDown && primary != null) {
            evidence += "Primary pool (${primary.url}) status: ${primary.status}"
        }

        val totalAccepted = pools.sumOf { it.acceptedShares }
        val prevAccepted = state.lastAcceptedShares
        var shareStalled = false
        if (sample.isOnline && pools.isNotEmpty()) {
            if (prevAccepted == null || totalAccepted > prevAccepted) {
                state.lastAcceptedShares = totalAccepted
                state.lastShareProgressMs = sample.timestampMs
            } else if (state.lastShareProgressMs != null && sample.timestampMs - state.lastShareProgressMs!! >= 3 * 60_000L) {
                shareStalled = true
                evidence += "Accepted shares stalled at $totalAccepted for ≥3 min"
            }
        }

        val poolLogs = logEvents.filter { it.type == LogEventType.POOL_DNS_OR_STRATUM }
        poolLogs.take(3).forEach { evidence += "Log: ${it.rawLine}" }

        if (!poolDown && !shareStalled && poolLogs.isEmpty()) return null

        val dropPrefix = hashrateDropSummary(sample)
        return Candidate(
            cause = DiagnosisCause.INTERNET_POOL,
            severity = DiagnosisSeverity.WARNING,
            confidence = if (poolDown || poolLogs.isNotEmpty()) DiagnosisConfidence.HIGH else DiagnosisConfidence.MEDIUM,
            title = "Internet / pool connection issue",
            summary = "${dropPrefix}Pool connection appears disrupted or waiting for work.",
            evidence = evidence,
            action = "Check site internet, router DNS, and pool stratum URL."
        )
    }

    private fun evaluatePowerRestart(
        sample: MinerTelemetrySample,
        state: MinerState,
        logEvents: List<LogEvent>
    ): Candidate? {
        val evidence = mutableListOf<String>()
        val uptime = sample.summary?.elapsedSeconds
        val prevUptime = state.lastUptimeSec
        val uptimeReset = sample.isOnline && uptime != null && prevUptime != null && uptime < prevUptime
        if (uptimeReset) {
            evidence += if (state.wasUnreachable) {
                "Miner was unreachable, then uptime reset (${prevUptime}s → ${uptime}s)"
            } else {
                "Uptime reset detected (${prevUptime}s → ${uptime}s)"
            }
        }

        val resetLogs = logEvents.filter {
            it.type == LogEventType.SESSION_RESET || it.type == LogEventType.CLOCK_JUMP
        }
        resetLogs.take(2).forEach { evidence += "Log: ${it.rawLine}" }

        if (!uptimeReset && resetLogs.isEmpty()) return null

        return Candidate(
            cause = DiagnosisCause.POWER_RESTART,
            severity = DiagnosisSeverity.WARNING,
            confidence = if (uptimeReset) DiagnosisConfidence.HIGH else DiagnosisConfidence.MEDIUM,
            title = "Power interruption or miner restart",
            summary = "The miner restarted or began a new log session.",
            evidence = evidence,
            action = "Check PSU cables, breaker, and site power stability."
        )
    }

    private fun resolveConflicts(
        candidates: List<Candidate>,
        sample: MinerTelemetrySample
    ): List<Candidate> {
        // Keep SENSOR_INVALID alongside real findings since it is a sensor flag.
        val hardwareAndEnv = candidates.filter { it.cause != DiagnosisCause.SENSOR_INVALID }
        val nonPower = hardwareAndEnv.filter { it.cause != DiagnosisCause.POWER_RESTART }
        // Only treat as UNCLEAR when 2+ competing non-power causes collide with no clear critical winner.
        val criticals = nonPower.filter { it.severity == DiagnosisSeverity.CRITICAL }
        if (nonPower.size >= 2 && criticals.size != 1) {
            val combinedEvidence = nonPower.flatMap { c ->
                c.evidence.map { "[${c.cause.label}] $it" }
            }.take(8)
            val causesList = nonPower.joinToString(", ") { it.cause.label }
            val result = mutableListOf<Candidate>()
            candidates.firstOrNull { it.cause == DiagnosisCause.SENSOR_INVALID }?.let(result::add)
            result += Candidate(
                cause = DiagnosisCause.UNCLEAR,
                severity = if (criticals.isNotEmpty()) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING,
                confidence = DiagnosisConfidence.LOW,
                title = "Cause unclear (conflicting signals)",
                summary = "${hashrateDropSummary(sample)}Multiple conflicting signals detected: $causesList.",
                evidence = combinedEvidence,
                action = "Inspect miner dashboard and logs directly before taking action."
            )
            return result
        }
        return candidates
    }

    private fun applyTransitions(
        state: MinerState,
        workerKey: String,
        candidates: List<Candidate>,
        nowMs: Long,
        validMaxChip: Int?,
        validMaxPcb: Int?
    ): List<DiagnosisTransition> {
        val transitions = mutableListOf<DiagnosisTransition>()
        val byCause = candidates.associateBy { it.cause }

        // Raise / escalate new or worsening causes
        for (c in candidates) {
            val existing = state.activeEvents[c.cause]
            state.clearSinceMs.remove(c.cause)
            if (existing == null) {
                val event = DiagnosisEvent(
                    id = "${workerKey}_${c.cause.name}_${++state.seq}",
                    workerKey = workerKey,
                    workerDisplay = state.workerDisplay,
                    cause = c.cause,
                    severity = c.severity,
                    confidence = c.confidence,
                    title = c.title,
                    summary = c.summary,
                    evidenceLines = c.evidence,
                    suggestedAction = c.action,
                    firstSeenMs = nowMs,
                    lastSeenMs = nowMs
                )
                state.activeEvents[c.cause] = event
                pushHistory(state, event)
                transitions += DiagnosisTransition.Raised(event)
            } else if (existing.severity == DiagnosisSeverity.WARNING && c.severity == DiagnosisSeverity.CRITICAL) {
                val escalated = existing.copy(
                    severity = DiagnosisSeverity.CRITICAL,
                    confidence = c.confidence,
                    title = c.title,
                    summary = c.summary,
                    evidenceLines = c.evidence,
                    suggestedAction = c.action,
                    lastSeenMs = nowMs,
                    acknowledged = false
                )
                state.activeEvents[c.cause] = escalated
                replaceHistory(state, escalated)
                transitions += DiagnosisTransition.Escalated(escalated)
            } else {
                // Same active state — update lastSeen silently, do NOT emit duplicate alert.
                state.activeEvents[c.cause] = existing.copy(lastSeenMs = nowMs)
            }
        }

        // Recover cleared causes (with hysteresis & cooldown)
        val toRecover = mutableListOf<DiagnosisCause>()
        for ((cause, existing) in state.activeEvents) {
            if (cause in byCause) continue
            // Heating hysteresis: only start recovery countdown once temps drop below clear thresholds.
            if (cause == DiagnosisCause.HEATING) {
                val chipStillWarm = validMaxChip != null && validMaxChip > CHIP_CLEAR_C
                val pcbStillWarm = validMaxPcb != null && validMaxPcb > PCB_CLEAR_C
                if (chipStillWarm || pcbStillWarm) {
                    state.clearSinceMs.remove(cause)
                    continue
                }
            }
            val clearStart = state.clearSinceMs.getOrPut(cause) { nowMs }
            if (nowMs - clearStart >= RECOVERY_COOLDOWN_MS) {
                toRecover += cause
            }
        }

        for (cause in toRecover) {
            val active = state.activeEvents.remove(cause) ?: continue
            state.clearSinceMs.remove(cause)
            val recovered = active.copy(
                recovered = true,
                recoveredAtMs = nowMs,
                lastSeenMs = nowMs
            )
            replaceHistory(state, recovered)
            transitions += DiagnosisTransition.Recovered(recovered)
        }

        return transitions
    }

    private fun pushHistory(state: MinerState, event: DiagnosisEvent) {
        state.history.addFirst(event)
        while (state.history.size > maxHistoryPerMiner) {
            state.history.removeLast()
        }
    }

    private fun replaceHistory(state: MinerState, updated: DiagnosisEvent) {
        val list = state.history.map { if (it.id == updated.id) updated else it }
        state.history.clear()
        state.history.addAll(list)
    }

    private fun hashrateDropSummary(sample: MinerTelemetrySample): String {
        val summary = sample.summary ?: return ""
        val ideal = summary.hashrateIdeal
        if (ideal <= 0.0) return ""
        val current = summary.hashrate5s
        if (current / ideal < HASHRATE_DROP_RATIO) {
            val pct = ((1.0 - current / ideal) * 100.0).roundToInt().coerceIn(0, 100)
            return "Hashrate dropped $pct% — "
        }
        return ""
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.1f", value)
}
