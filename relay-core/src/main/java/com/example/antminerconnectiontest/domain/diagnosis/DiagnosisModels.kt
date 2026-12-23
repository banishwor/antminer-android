package com.example.antminerconnectiontest.domain.diagnosis

import com.example.antminerconnectiontest.domain.model.MinerPool
import com.example.antminerconnectiontest.domain.model.MinerStats
import com.example.antminerconnectiontest.domain.model.MinerSummary
import com.example.antminerconnectiontest.domain.model.MinerWarnings

/**
 * Pure diagnosis data models for stock Bitmain Antminer early-warning alerts.
 * Zero Android dependencies so :relay-lite can reuse this layer in a later phase.
 */
enum class DiagnosisCause(val label: String) {
    HEATING("Heating"),
    FAN_FAILURE("Fan Failure"),
    CHIP_ISSUE("Chip Issue"),
    INTERNET_POOL("Internet / Pool"),
    POWER_RESTART("Power / Restart"),
    SENSOR_INVALID("Invalid Sensor Reading"),
    UNCLEAR("Cause Unclear")
}

enum class DiagnosisSeverity {
    WARNING,
    CRITICAL
}

enum class DiagnosisConfidence {
    HIGH,
    MEDIUM,
    LOW
}

/** One active or historical diagnosis event for a proven miner worker. */
data class DiagnosisEvent(
    val id: String,
    val workerKey: String,
    val workerDisplay: String,
    val cause: DiagnosisCause,
    val severity: DiagnosisSeverity,
    val confidence: DiagnosisConfidence,
    val title: String,
    val summary: String,
    val evidenceLines: List<String>,
    val suggestedAction: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val recovered: Boolean = false,
    val recoveredAtMs: Long? = null,
    val acknowledged: Boolean = false
)

/** One telemetry snapshot reused from the existing 15 s dashboard/poller loop. */
data class MinerTelemetrySample(
    val timestampMs: Long,
    val isOnline: Boolean,
    val summary: MinerSummary? = null,
    val stats: MinerStats? = null,
    val pools: List<MinerPool> = emptyList(),
    val warnings: MinerWarnings = MinerWarnings(emptyList())
)

enum class LogEventType {
    OVER_MAX_TEMP,
    VOLTAGE_STEP_DOWN,
    BAD_ASIC,
    FIND_ASIC_COUNT,
    PLL_ERROR,
    POWER_OFF_HASHBOARD,
    POOL_DNS_OR_STRATUM,
    SESSION_RESET,
    CLOCK_JUMP
}

/** Structured event extracted from a stock Bitmain `/cgi-bin/log.cgi` line. */
data class LogEvent(
    val type: LogEventType,
    val timestampText: String = "",
    val rawLine: String,
    val chainIndex: Int? = null,
    val asicCount: Int? = null,
    val pcbTemp: Int? = null,
    val maxPcbTemp: Int? = null,
    val chipTemp: Int? = null,
    val maxChipTemp: Int? = null
)

/** Incremental cursor for polling `/cgi-bin/log.cgi` without re-parsing unchanged logs. */
data class LogCursor(
    val lastHash: String = "",
    val lastLineCount: Int = 0,
    val lastFirstLine: String = "",
    val lastYear: Int? = null,
    val lastTimestampText: String = ""
)

data class LogParseResult(
    val skippedUnchanged: Boolean,
    val sessionResetDetected: Boolean,
    val clockJumpDetected: Boolean,
    val newEvents: List<LogEvent>,
    val nextCursor: LogCursor,
    val parsedLineCount: Int
)

/** State-change output emitted by [DiagnosisEngine] (never repeats an unchanged active state). */
sealed interface DiagnosisTransition {
    val event: DiagnosisEvent

    data class Raised(override val event: DiagnosisEvent) : DiagnosisTransition
    data class Escalated(override val event: DiagnosisEvent) : DiagnosisTransition
    data class Recovered(override val event: DiagnosisEvent) : DiagnosisTransition
}
