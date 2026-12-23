package com.example.antminerconnectiontest.domain.diagnosis

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.antminerconnectiontest.MainActivity
import com.example.antminerconnectiontest.data.api.MinerReadApi
import com.example.antminerconnectiontest.domain.model.LiveIdentity
import com.example.antminerconnectiontest.domain.model.MinerDashboardData
import com.example.antminerconnectiontest.domain.model.MinerMerge
import com.example.antminerconnectiontest.domain.model.MinerProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DiagnosisGuardUiState(
    val isActive: Boolean = false,
    val statusText: String = "Guard paused — not on miner Wi-Fi",
    val activeEvents: List<DiagnosisEvent> = emptyList(),
    val history: List<DiagnosisEvent> = emptyList(),
    val popupEvent: DiagnosisEvent? = null,
    val lastLogPollMs: Long? = null
)

/**
 * Main-app coordinator wrapping the pure `:relay-core` [DiagnosisEngine] and
 * [CurrentLogParser]. Reuses the existing 15 s dashboard telemetry loop (no
 * second telemetry poller) and polls `/cgi-bin/log.cgi` every ~60 s — or
 * immediately when telemetry raises/escalates an anomaly — ONLY while on Wi-Fi
 * and ONLY for a miner whose worker identity is proven by [LiveIdentity].
 */
class MinerDiagnosisCoordinator(
    private val context: Context?,
    private val readApi: MinerReadApi
) {
    companion object {
        const val CHANNEL_HIGH = "antminer_diagnosis_critical"
        const val CHANNEL_NORMAL = "antminer_diagnosis_info"
        const val LOG_POLL_INTERVAL_MS = 60_000L
        private const val NOTIFICATION_BASE_ID = 4100
    }

    private val engine = DiagnosisEngine()
    private val logPollMutex = Mutex()
    private val lastLogPollByWorker = HashMap<String, Long>()

    private val _state = MutableStateFlow(DiagnosisGuardUiState())
    val state: StateFlow<DiagnosisGuardUiState> = _state.asStateFlow()

    init {
        ensureNotificationChannels()
    }

    /** Called when phone leaves Wi-Fi or has no proven local miner. */
    fun markPaused(reason: String = "Guard paused — not on miner Wi-Fi", workerName: String = "") {
        val key = MinerMerge.normalizeWorkerName(workerName)
        _state.value = DiagnosisGuardUiState(
            isActive = false,
            statusText = reason,
            activeEvents = if (key.isNotBlank()) engine.activeEventsFor(key) else emptyList(),
            history = if (key.isNotBlank()) engine.historyFor(key) else emptyList(),
            popupEvent = _state.value.popupEvent?.takeIf { key.isBlank() || it.workerKey == key },
            lastLogPollMs = if (key.isNotBlank()) lastLogPollByWorker[key] else null
        )
    }

    /** Feeds the existing 15 s dashboard telemetry sample into the diagnosis engine. */
    suspend fun onTelemetry(
        profile: MinerProfile,
        data: MinerDashboardData,
        isWifiConnected: Boolean,
        identityMismatch: LiveIdentity.Mismatch?
    ) {
        if (!isWifiConnected) {
            markPaused("Guard paused — not on miner Wi-Fi", profile.workerName)
            return
        }
        if (identityMismatch != null) {
            markPaused("Guard paused — identity mismatch at ${profile.host}")
            return
        }

        val verdict = LiveIdentity.decide(profile.workerName, data.pools)
        if (!verdict.isProven) {
            markPaused("Guard paused — miner identity not verified")
            return
        }

        val worker = verdict.actualWorker?.trim().takeUnless { it.isNullOrBlank() } ?: profile.workerName.trim()
        val key = MinerMerge.normalizeWorkerName(worker)
        val now = data.lastUpdated.takeIf { it > 0L } ?: System.currentTimeMillis()

        val sample = MinerTelemetrySample(
            timestampMs = now,
            isOnline = data.isOnline,
            summary = data.summary,
            stats = data.stats,
            pools = data.pools,
            warnings = data.warnings
        )

        // 1. Evaluate telemetry immediately (reuses existing 15 s poll)
        val transitions = engine.evaluate(profile.workerName, verdict, sample)
        handleTransitions(transitions)

        // 2. Poll current log every ~60 s, or immediately if telemetry just raised/escalated an anomaly
        val hasAnomaly = transitions.any {
            it is DiagnosisTransition.Raised || it is DiagnosisTransition.Escalated
        }
        val lastLog = lastLogPollByWorker[key] ?: 0L
        if (data.isOnline && (hasAnomaly || now - lastLog >= LOG_POLL_INTERVAL_MS)) {
            pollCurrentLog(profile, worker, verdict, sample, now)
        }

        publishState(worker, isActive = true)
    }

    private suspend fun pollCurrentLog(
        profile: MinerProfile,
        worker: String,
        verdict: LiveIdentity.Verdict,
        sample: MinerTelemetrySample,
        nowMs: Long
    ) = logPollMutex.withLock {
        val key = MinerMerge.normalizeWorkerName(worker)
        lastLogPollByWorker[key] = nowMs
        val rawLog = readApi.getCurrentLog(profile).getOrNull() ?: return@withLock
        val parsed = CurrentLogParser.parseIncremental(rawLog, engine.logCursorFor(worker))
        engine.updateLogCursor(worker, parsed.nextCursor)
        if (!parsed.skippedUnchanged && parsed.newEvents.isNotEmpty()) {
            val logTransitions = engine.evaluate(
                expectedWorker = profile.workerName,
                identityVerdict = verdict,
                sample = sample,
                logEvents = parsed.newEvents
            )
            handleTransitions(logTransitions)
        }
    }

    fun acknowledge(eventId: String) {
        val current = _state.value
        val worker = current.activeEvents.firstOrNull { it.id == eventId }?.workerDisplay
            ?: current.popupEvent?.takeIf { it.id == eventId }?.workerDisplay
            ?: current.history.firstOrNull { it.id == eventId }?.workerDisplay
            ?: return
        engine.acknowledge(worker, eventId)
        _state.value = current.copy(
            activeEvents = engine.activeEventsFor(worker),
            history = engine.historyFor(worker),
            popupEvent = current.popupEvent?.takeUnless { it.id == eventId }
        )
    }

    fun dismissPopup() {
        _state.value = _state.value.copy(popupEvent = null)
    }

    fun syncVisibleWorker(workerName: String, isWifiConnected: Boolean) {
        if (!isWifiConnected) {
            markPaused("Guard paused — not on miner Wi-Fi", workerName)
        } else {
            publishState(workerName, isActive = workerName.isNotBlank())
        }
    }

    private fun publishState(workerName: String, isActive: Boolean) {
        val key = MinerMerge.normalizeWorkerName(workerName)
        val active = if (key.isNotBlank()) engine.activeEventsFor(key) else emptyList()
        val history = if (key.isNotBlank()) engine.historyFor(key) else emptyList()
        val lastEvent = history.firstOrNull()
        val status = when {
            !isActive -> "Guard paused — not on miner Wi-Fi"
            active.isNotEmpty() -> "Guard active · ${active.size} active issue${if (active.size == 1) "" else "s"}"
            lastEvent != null -> "Guard active · last: ${lastEvent.cause.label}"
            else -> "Guard active on Wi-Fi"
        }
        _state.value = _state.value.copy(
            isActive = isActive,
            statusText = status,
            activeEvents = active,
            history = history,
            lastLogPollMs = if (key.isNotBlank()) lastLogPollByWorker[key] else null
        )
    }

    private fun handleTransitions(transitions: List<DiagnosisTransition>) {
        for (t in transitions) {
            when (t) {
                is DiagnosisTransition.Raised,
                is DiagnosisTransition.Escalated -> {
                    _state.value = _state.value.copy(popupEvent = t.event)
                    postNotification(t.event, recovered = false)
                }
                is DiagnosisTransition.Recovered -> {
                    postNotification(t.event, recovered = true)
                }
            }
        }
    }

    private fun ensureNotificationChannels() {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
            val high = NotificationChannel(
                CHANNEL_HIGH,
                "Miner Critical Diagnosis Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Immediate alerts for heating, fan failure, and chip issues"
            }
            val normal = NotificationChannel(
                CHANNEL_NORMAL,
                "Miner Diagnosis Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Pool, power/restart, sensor, and recovery notices"
            }
            manager.createNotificationChannel(high)
            manager.createNotificationChannel(normal)
        }
    }

    private fun postNotification(event: DiagnosisEvent, recovered: Boolean) {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                ctx,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val isHighPriority = !recovered && event.cause in setOf(
            DiagnosisCause.HEATING,
            DiagnosisCause.FAN_FAILURE,
            DiagnosisCause.CHIP_ISSUE
        )
        val channelId = if (isHighPriority) CHANNEL_HIGH else CHANNEL_NORMAL
        val title = if (recovered) {
            "Recovered: ${event.workerDisplay} (${event.cause.label})"
        } else {
            "${event.workerDisplay}: ${event.title}"
        }
        val body = if (recovered) {
            "Condition cleared past safety margin."
        } else {
            "${event.summary} ${event.suggestedAction}"
        }

        val intent = Intent(ctx, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            ctx,
            event.id.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (isHighPriority) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val notifId = NOTIFICATION_BASE_ID + ((event.workerKey + event.cause.name).hashCode() and 0x0FFF)
        try {
            NotificationManagerCompat.from(ctx).notify(notifId, notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and notify.
        }
    }
}
