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
import com.example.antminerconnectiontest.data.api.AntminerReadApiImpl
import com.example.antminerconnectiontest.data.api.MinerReadApi
import com.example.antminerconnectiontest.domain.model.LiveIdentity
import com.example.antminerconnectiontest.domain.model.MinerDashboardData
import com.example.antminerconnectiontest.domain.model.MinerMerge
import com.example.antminerconnectiontest.domain.model.MinerProfile
import com.example.antminerconnectiontest.domain.model.MinerWarnings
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
    val lastLogPollMs: Long? = null,
    val notificationsAllowed: Boolean = true,
    val guardedWorkers: List<String> = emptyList()
)

/**
 * Shared coordinator wrapping the pure `:relay-core` [DiagnosisEngine] and
 * [CurrentLogParser], used by BOTH [DashboardViewModel] (active miner's 15 s
 * stream) and [MinerDiagnosisService] (background foreground service guarding
 * ALL saved, identity-proven miners on the miner's Wi-Fi).
 *
 * Guarantees:
 *  - Only one DiagnosisEngine per process -> zero duplicate alerts or split-brain.
 *  - Persists recent event history (capped) via [DiagnosisHistoryStore].
 *  - Uses wall-clock `System.currentTimeMillis()` for log-poll scheduling.
 *  - Preserves the miner's visible history even during identity mismatch / pause.
 *  - Reports honest `notificationsAllowed` state so the UI never hides denied permission.
 */
class MinerDiagnosisCoordinator(
    private val context: Context?,
    private val readApi: MinerReadApi = AntminerReadApiImpl()
) {
    companion object {
        const val CHANNEL_HIGH = "antminer_diagnosis_critical"
        const val CHANNEL_NORMAL = "antminer_diagnosis_info"
        const val LOG_POLL_INTERVAL_MS = 60_000L
        private const val NOTIFICATION_BASE_ID = 4100

        @Volatile
        private var INSTANCE: MinerDiagnosisCoordinator? = null

        fun getInstance(context: Context): MinerDiagnosisCoordinator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: MinerDiagnosisCoordinator(context.applicationContext).also {
                    INSTANCE = it
                }
            }
        }
    }

    private val engine = DiagnosisEngine()
    private val engineLock = Any()
    private val logPollMutex = Mutex()
    private val lastLogPollByWorker = HashMap<String, Long>()
    private val guardedWorkers = LinkedHashSet<String>()
    private val historyStore: DiagnosisHistoryStore? = context?.let { DiagnosisHistoryStore(it) }

    @Volatile
    private var visibleWorkerKey: String = ""

    private val _state = MutableStateFlow(DiagnosisGuardUiState())
    val state: StateFlow<DiagnosisGuardUiState> = _state.asStateFlow()

    init {
        ensureNotificationChannels()
        historyStore?.loadAll()?.takeIf { it.isNotEmpty() }?.let { persisted ->
            synchronized(engineLock) {
                engine.seedHistory(persisted)
            }
        }
        refreshNotificationPermission()
    }

    fun isNotificationsAllowed(): Boolean {
        val ctx = context ?: return true
        val systemEnabled = try {
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        } catch (_: Exception) {
            true
        }
        if (!systemEnabled) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                ctx,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun refreshNotificationPermission() {
        val allowed = isNotificationsAllowed()
        _state.value = _state.value.copy(notificationsAllowed = allowed)
    }

    /** Called when phone leaves Wi-Fi or has no proven local miner. Always preserves [workerName]'s history. */
    fun markPaused(reason: String = "Guard paused — not on miner Wi-Fi", workerName: String = "") {
        val key = MinerMerge.normalizeWorkerName(workerName)
        if (key.isNotBlank()) visibleWorkerKey = key
        val effectiveKey = key.ifBlank { visibleWorkerKey }
        val active: List<DiagnosisEvent>
        val history: List<DiagnosisEvent>
        val lastLog: Long?
        synchronized(engineLock) {
            active = if (effectiveKey.isNotBlank()) engine.activeEventsFor(effectiveKey) else emptyList()
            history = if (effectiveKey.isNotBlank()) engine.historyFor(effectiveKey) else emptyList()
            lastLog = if (effectiveKey.isNotBlank()) lastLogPollByWorker[effectiveKey] else null
        }
        _state.value = DiagnosisGuardUiState(
            isActive = false,
            statusText = reason,
            activeEvents = active,
            history = history,
            popupEvent = _state.value.popupEvent?.takeIf { effectiveKey.isBlank() || it.workerKey == effectiveKey },
            lastLogPollMs = lastLog,
            notificationsAllowed = isNotificationsAllowed(),
            guardedWorkers = synchronized(engineLock) { guardedWorkers.toList() }
        )
    }

    /** Feeds the existing 15 s dashboard telemetry sample into the diagnosis engine. */
    suspend fun onTelemetry(
        profile: MinerProfile,
        data: MinerDashboardData,
        isWifiConnected: Boolean,
        identityMismatch: LiveIdentity.Mismatch?
    ) {
        val profileWorker = profile.workerName.trim()
        if (profileWorker.isNotBlank()) {
            visibleWorkerKey = MinerMerge.normalizeWorkerName(profileWorker)
        }
        if (!isWifiConnected) {
            markPaused("Guard paused — not on miner Wi-Fi", profileWorker)
            return
        }
        if (identityMismatch != null) {
            // Keep showing this saved miner's history even when the IP answered as a stranger.
            markPaused("Guard paused — identity mismatch at ${profile.host}", profileWorker)
            return
        }

        val verdict = LiveIdentity.decide(profile.workerName, data.pools)
        if (!verdict.isProven) {
            markPaused("Guard paused — miner identity not verified", profileWorker)
            return
        }

        val worker = verdict.actualWorker?.trim().takeUnless { it.isNullOrBlank() } ?: profileWorker
        val key = MinerMerge.normalizeWorkerName(worker)
        visibleWorkerKey = key
        val wallNowMs = System.currentTimeMillis()
        val sampleTimeMs = data.lastUpdated.takeIf { it > 0L } ?: wallNowMs

        val sample = MinerTelemetrySample(
            timestampMs = sampleTimeMs,
            isOnline = data.isOnline,
            summary = data.summary,
            stats = data.stats,
            pools = data.pools,
            warnings = data.warnings
        )

        val transitions = synchronized(engineLock) {
            guardedWorkers.add(worker)
            engine.evaluate(profile.workerName, verdict, sample)
        }
        handleTransitions(transitions)

        // Schedule log polling strictly on wall-clock time (never stale data.lastUpdated).
        val hasAnomaly = transitions.any {
            it is DiagnosisTransition.Raised || it is DiagnosisTransition.Escalated
        }
        val lastLog = synchronized(engineLock) { lastLogPollByWorker[key] ?: 0L }
        if (data.isOnline && (hasAnomaly || wallNowMs - lastLog >= LOG_POLL_INTERVAL_MS)) {
            pollCurrentLog(profile, worker, verdict, sample, wallNowMs)
        }

        publishState(worker, isActive = true)
    }

    /**
     * Background sweep called by [MinerDiagnosisService] every ~30 s while on
     * Wi-Fi: guards EVERY saved, identity-proven miner on the LAN, returning
     * a summary line for the persistent foreground notification.
     */
    suspend fun pollAllSavedProfiles(
        profiles: List<MinerProfile>,
        isWifiConnected: Boolean
    ): Pair<String, String> {
        if (!isWifiConnected) {
            markPaused("Guard paused — not on miner Wi-Fi")
            return "Miner Guard Paused" to "Not on miner Wi-Fi — monitoring paused"
        }
        if (profiles.isEmpty()) {
            markPaused("Guard paused — no saved miners")
            return "Miner Guard Standby" to "No saved miners to monitor"
        }

        val wallNowMs = System.currentTimeMillis()
        val activeNow = mutableListOf<String>()
        var totalActiveIssues = 0

        for (profile in profiles) {
            val summaryRes = readApi.getSummary(profile)
            val summary = summaryRes.getOrNull()
            val poolsRes = readApi.getPools(profile)
            val pools = poolsRes.getOrNull()

            if (summary == null || pools == null) {
                continue
            }

            val verdict = LiveIdentity.decide(profile.workerName, pools)
            if (!verdict.isProven) {
                continue
            }

            val worker = verdict.actualWorker?.trim().takeUnless { it.isNullOrBlank() } ?: profile.workerName.trim()
            val key = MinerMerge.normalizeWorkerName(worker)
            val stats = readApi.getStats(profile).getOrNull()
            val warnings = readApi.getWarnings(profile).getOrNull() ?: MinerWarnings(emptyList())

            val sample = MinerTelemetrySample(
                timestampMs = wallNowMs,
                isOnline = true,
                summary = summary,
                stats = stats,
                pools = pools,
                warnings = warnings
            )

            val transitions = synchronized(engineLock) {
                guardedWorkers.add(worker)
                engine.evaluate(profile.workerName, verdict, sample)
            }
            handleTransitions(transitions)

            val hasAnomaly = transitions.any {
                it is DiagnosisTransition.Raised || it is DiagnosisTransition.Escalated
            }
            val lastLog = synchronized(engineLock) { lastLogPollByWorker[key] ?: 0L }
            if (hasAnomaly || wallNowMs - lastLog >= LOG_POLL_INTERVAL_MS) {
                pollCurrentLog(profile, worker, verdict, sample, wallNowMs)
            }

            activeNow += worker
            totalActiveIssues += synchronized(engineLock) { engine.activeEventsFor(key).size }
        }

        val displayWorker = visibleWorkerKey.takeIf { it.isNotBlank() } ?: activeNow.firstOrNull().orEmpty()
        if (activeNow.isNotEmpty()) {
            publishState(displayWorker, isActive = true)
            val notifWarning = if (!isNotificationsAllowed()) " • Notifications off" else ""
            val title = if (totalActiveIssues > 0) {
                "Miner Guard: $totalActiveIssues active issue${if (totalActiveIssues == 1) "" else "s"}"
            } else {
                "Miner Guard Active (${activeNow.size})"
            }
            val body = "Monitoring: ${activeNow.joinToString(", ")}$notifWarning"
            return title to body
        }

        markPaused("Guard paused — no proven miner answering on Wi-Fi")
        return "Miner Guard Standby" to "No saved, identity-verified miner answered on Wi-Fi"
    }

    private suspend fun pollCurrentLog(
        profile: MinerProfile,
        worker: String,
        verdict: LiveIdentity.Verdict,
        sample: MinerTelemetrySample,
        wallNowMs: Long
    ) = logPollMutex.withLock {
        val key = MinerMerge.normalizeWorkerName(worker)
        synchronized(engineLock) { lastLogPollByWorker[key] = wallNowMs }
        val rawLog = readApi.getCurrentLog(profile).getOrNull() ?: return@withLock
        val prevCursor = synchronized(engineLock) { engine.logCursorFor(worker) }
        val parsed = CurrentLogParser.parseIncremental(rawLog, prevCursor)
        val logTransitions = synchronized(engineLock) {
            engine.updateLogCursor(worker, parsed.nextCursor)
            if (!parsed.skippedUnchanged && parsed.newEvents.isNotEmpty()) {
                engine.evaluate(
                    expectedWorker = profile.workerName,
                    identityVerdict = verdict,
                    sample = sample,
                    logEvents = parsed.newEvents
                )
            } else {
                emptyList()
            }
        }
        if (logTransitions.isNotEmpty()) {
            handleTransitions(logTransitions)
        }
    }

    fun acknowledge(eventId: String) {
        val current = _state.value
        val worker = current.activeEvents.firstOrNull { it.id == eventId }?.workerDisplay
            ?: current.popupEvent?.takeIf { it.id == eventId }?.workerDisplay
            ?: current.history.firstOrNull { it.id == eventId }?.workerDisplay
            ?: return
        val active: List<DiagnosisEvent>
        val history: List<DiagnosisEvent>
        val all: List<DiagnosisEvent>
        synchronized(engineLock) {
            engine.acknowledge(worker, eventId)
            active = engine.activeEventsFor(worker)
            history = engine.historyFor(worker)
            all = engine.allHistory()
        }
        historyStore?.saveAll(all)
        _state.value = current.copy(
            activeEvents = active,
            history = history,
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
            visibleWorkerKey = MinerMerge.normalizeWorkerName(workerName)
            publishState(workerName, isActive = workerName.isNotBlank())
        }
    }

    private fun publishState(workerName: String, isActive: Boolean) {
        val key = MinerMerge.normalizeWorkerName(workerName)
        val active: List<DiagnosisEvent>
        val history: List<DiagnosisEvent>
        val workers: List<String>
        val lastLog: Long?
        synchronized(engineLock) {
            active = if (key.isNotBlank()) engine.activeEventsFor(key) else emptyList()
            history = if (key.isNotBlank()) engine.historyFor(key) else emptyList()
            workers = guardedWorkers.toList()
            lastLog = if (key.isNotBlank()) lastLogPollByWorker[key] else null
        }
        val allowed = isNotificationsAllowed()
        val lastEvent = history.firstOrNull()
        val scopeLabel = if (workers.size > 1) "${workers.size} miners" else workerName.ifBlank { "miner" }
        val status = when {
            !isActive -> "Guard paused — not on miner Wi-Fi"
            !allowed -> "Guard active ($scopeLabel) · Notifications off"
            active.isNotEmpty() -> "Guard active ($scopeLabel) · ${active.size} active issue${if (active.size == 1) "" else "s"}"
            lastEvent != null -> "Guard active ($scopeLabel) · last: ${lastEvent.cause.label}"
            else -> "Guard active on Wi-Fi ($scopeLabel)"
        }
        _state.value = _state.value.copy(
            isActive = isActive,
            statusText = status,
            activeEvents = active,
            history = history,
            lastLogPollMs = lastLog,
            notificationsAllowed = allowed,
            guardedWorkers = workers
        )
    }

    private fun handleTransitions(transitions: List<DiagnosisTransition>) {
        if (transitions.isEmpty()) return
        val all = synchronized(engineLock) { engine.allHistory() }
        historyStore?.saveAll(all)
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
        if (!isNotificationsAllowed()) {
            _state.value = _state.value.copy(notificationsAllowed = false)
            return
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
            _state.value = _state.value.copy(notificationsAllowed = false)
        }
    }
}
