package com.example.antminerconnectiontest.data.repository

import com.example.antminerconnectiontest.data.analysis.DailyLogAnalyzer
import com.example.antminerconnectiontest.data.analysis.TarExtractor
import com.example.antminerconnectiontest.data.api.AntminerReadApiImpl
import com.example.antminerconnectiontest.data.api.MinerReadApi
import com.example.antminerconnectiontest.data.storage.DailyAnalysisStorageManager
import com.example.antminerconnectiontest.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MinerRepository(
    private val readApi: MinerReadApi = AntminerReadApiImpl(),
    private val analysisStorage: DailyAnalysisStorageManager? = null
) {
    private val _activeProfile = MutableStateFlow<MinerProfile?>(null)
    val activeProfile: StateFlow<MinerProfile?> = _activeProfile.asStateFlow()

    private val _dashboardData = MutableStateFlow<MinerDashboardData?>(null)
    val dashboardData: StateFlow<MinerDashboardData?> = _dashboardData.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    /**
     * Last refresh failure for the currently active profile, or null when the
     * last refresh succeeded (or none has run yet). This is what lets the UI
     * distinguish "still loading" from "the miner could not be reached" —
     * previously a failed first fetch left no trace at all.
     */
    private val _dashboardError = MutableStateFlow<String?>(null)
    val dashboardError: StateFlow<String?> = _dashboardError.asStateFlow()

    /**
     * The proven identity mismatch of the currently active profile
     * (v0.5.5), or null. Set only when the answering miner PROVED a
     * different pool worker (LiveIdentity MISMATCH) — never for an
     * unverified read — and cleared on a proven refresh, a profile
     * switch, or disconnect. This is what the UI offers the
     * tap-to-rename action from; the rename itself is never automatic.
     */
    private val _identityMismatch = MutableStateFlow<LiveIdentity.Mismatch?>(null)
    val identityMismatch: StateFlow<LiveIdentity.Mismatch?> = _identityMismatch.asStateFlow()

    private var pollingJob: Job? = null
    var onProfileAutoUpdated: ((MinerProfile) -> Unit)? = null

    // --- Refresh ownership ---------------------------------------------------
    // Refreshes are serialised through [refreshMutex], and every refresh is
    // stamped with the [refreshGeneration] that was current when it started.
    // Switching the active profile bumps the generation and cancels in-flight
    // refresh jobs, so a slow fetch for the previous miner can never publish
    // its data (or an auto-captured profile) over the newly selected miner.
    private val refreshMutex = Mutex()

    @Volatile
    private var refreshGeneration = 0L

    private val inFlightRefreshJobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    private fun cancelInFlightRefreshes() {
        inFlightRefreshJobs.forEach { it.cancel() }
    }

    /** True while [generation] still belongs to the currently active profile. */
    private fun isCurrentGeneration(generation: Long, profileId: String): Boolean {
        return refreshGeneration == generation && _activeProfile.value?.id == profileId
    }

    fun setActiveProfile(profile: MinerProfile) {
        val previousId = _activeProfile.value?.id
        refreshGeneration++
        cancelInFlightRefreshes()
        _activeProfile.value = profile
        if (previousId != profile.id) {
            // Different miner: drop the previous miner's data. Same-id updates
            // (rename, IP self-heal, auto-capture) keep the current data on
            // screen instead of blanking the dashboard until the next poll.
            _dashboardData.value = null
            _dashboardError.value = null
            _identityMismatch.value = null
        }
    }

    fun disconnect() {
        refreshGeneration++
        cancelInFlightRefreshes()
        stopPolling()
        _activeProfile.value = null
        _dashboardData.value = null
        _dashboardError.value = null
        _identityMismatch.value = null
    }

    /**
     * Starts the 15-second background polling cycle while the screen is visible.
     */
    fun startPolling(scope: CoroutineScope) {
        if (pollingJob?.isActive == true) return

        pollingJob = scope.launch {
            while (isActive) {
                if (_activeProfile.value != null && !_isRefreshing.value) {
                    // Child job per tick: cancelling an in-flight refresh on a
                    // profile switch must not kill the polling loop itself.
                    val tick = launch { refreshDashboardData() }
                    tick.join()
                }
                delay(15000L) // 15-second refresh interval
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    /**
     * Refreshes all monitoring endpoints concurrently.
     * Preserves last good data if an endpoint temporarily fails.
     *
     * Refreshes are serialised and ownership-checked: if the active profile
     * changes while a fetch is in flight, the stale result is dropped instead
     * of being published over the newly selected miner.
     */
    suspend fun refreshDashboardData(): Result<MinerDashboardData> = supervisorScope {
        val deferred = async(Dispatchers.IO) {
            refreshMutex.withLock { doRefreshDashboardData() }
        }
        inFlightRefreshJobs.add(deferred)
        try {
            deferred.await()
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive) {
                Result.failure(IllegalStateException("Refresh superseded by a miner switch"))
            } else {
                throw e
            }
        } finally {
            inFlightRefreshJobs.remove(deferred)
        }
    }

    private suspend fun doRefreshDashboardData(): Result<MinerDashboardData> = supervisorScope {
        val profile = _activeProfile.value
            ?: return@supervisorScope Result.failure(IllegalStateException("No active miner profile"))
        val generation = refreshGeneration

        _isRefreshing.value = true
        // Only reuse previous data that belongs to this same miner.
        val previousData = _dashboardData.value?.takeIf { it.profileId == profile.id }
        val partialErrors = mutableListOf<String>()

        try {
            // Concurrently fetch all six endpoints
            val summaryDeferred = async { runCatching { readApi.getSummary(profile) }.getOrElse { Result.failure(it) } }
            val statsDeferred = async { runCatching { readApi.getStats(profile) }.getOrElse { Result.failure(it) } }
            val warningsDeferred = async { runCatching { readApi.getWarnings(profile) }.getOrElse { Result.failure(it) } }
            val chartDeferred = async { runCatching { readApi.getChart(profile) }.getOrElse { Result.failure(it) } }
            val systemInfoDeferred = async { runCatching { readApi.getSystemInfo(profile) }.getOrElse { Result.failure(it) } }
            val poolsDeferred = async { runCatching { readApi.getPools(profile) }.getOrElse { Result.failure(it) } }

            val summaryRes = summaryDeferred.await()
            val statsRes = statsDeferred.await()
            val warningsRes = warningsDeferred.await()
            val chartRes = chartDeferred.await()
            val sysInfoRes = systemInfoDeferred.await()
            val poolsRes = poolsDeferred.await()

            // Record which endpoints failed so the UI can say what went wrong
            // instead of silently showing an all-blank dashboard.
            fun recordFailure(label: String, res: Result<*>) {
                if (res.isFailure) {
                    partialErrors.add("$label: ${res.exceptionOrNull()?.message ?: "request failed"}")
                }
            }
            recordFailure("Summary", summaryRes)
            recordFailure("Stats", statsRes)
            recordFailure("Pools", poolsRes)
            recordFailure("Warnings", warningsRes)
            recordFailure("Chart", chartRes)
            recordFailure("System info", sysInfoRes)

            // Identity gate (v0.5.3): a private IP is only an address
            // hint — at another site a DIFFERENT miner can answer at
            // this profile's address (private IPs repeat across sites)
            // with a different pool worker. When the profile knows its
            // worker, the freshly fetched pools must prove the answering
            // machine IS that worker before any of its summary / stats /
            // pools / chart is published as this profile's live data.
            // On a mismatch — or when identity cannot be proven from
            // fresh pools (a stale fallback must never vouch for the
            // endpoint) — publish an offline state for this profile
            // instead, so the merged fleet falls back to the machine's
            // remote snapshot.
            if (MinerMerge.normalizeWorkerName(profile.workerName).isNotBlank()) {
                val freshPools = poolsRes.getOrNull()
                val verdict = if (freshPools == null) {
                    LiveIdentity.Verdict(LiveIdentity.Decision.UNVERIFIED, null)
                } else {
                    LiveIdentity.decide(profile.workerName, freshPools)
                }
                if (!verdict.isProven) {
                    val reason = when (verdict.decision) {
                        LiveIdentity.Decision.MISMATCH ->
                            "Identity mismatch: the miner at ${profile.host} is " +
                                "${verdict.actualWorker}, not ${profile.workerName.trim()} — showing remote data instead"
                        else ->
                            "Identity not verified: could not read the pool worker of the miner at " +
                                "${profile.host} to confirm it is ${profile.workerName.trim()} — showing remote data instead"
                    }
                    if (!isCurrentGeneration(generation, profile.id)) {
                        return@supervisorScope Result.failure(
                            IllegalStateException("Refresh superseded by a miner switch")
                        )
                    }
                    // Expose the structured mismatch (v0.5.5) only for a
                    // PROVEN different worker, so the UI can offer the
                    // tap-to-rename action; an unverified read clears it.
                    _identityMismatch.value = if (
                        verdict.decision == LiveIdentity.Decision.MISMATCH &&
                        !verdict.actualWorker.isNullOrBlank()
                    ) {
                        LiveIdentity.Mismatch(
                            profileId = profile.id,
                            expectedWorker = profile.workerName.trim(),
                            actualWorker = verdict.actualWorker.orEmpty(),
                            host = profile.host
                        )
                    } else {
                        null
                    }
                    _dashboardData.value = MinerDashboardData(
                        profileId = profile.id,
                        isOnline = false,
                        partialErrors = listOf(reason)
                    )
                    _dashboardError.value = reason
                    return@supervisorScope Result.failure(Exception(reason))
                }
            }

            // Fall back to the previously fetched system info when available.
            val sysInfo = sysInfoRes.getOrNull() ?: previousData?.systemInfo

            val isAnySuccess = summaryRes.isSuccess || statsRes.isSuccess || poolsRes.isSuccess

            val summary = if (isAnySuccess) summaryRes.getOrNull() else null
            val stats = if (isAnySuccess) statsRes.getOrNull() else null
            val warnings = if (isAnySuccess) warningsRes.getOrElse { MinerWarnings(emptyList()) } else MinerWarnings(emptyList())
            val chart = if (isAnySuccess) chartRes.getOrElse { previousData?.chartData ?: MinerChartData() } else MinerChartData()
            val pools = if (isAnySuccess) poolsRes.getOrElse { previousData?.pools ?: emptyList() } else emptyList()

            val updatedData = MinerDashboardData(
                profileId = profile.id,
                systemInfo = if (isAnySuccess) (sysInfo ?: previousData?.systemInfo) else null,
                summary = summary,
                stats = stats,
                pools = pools,
                warnings = warnings,
                chartData = chart,
                lastUpdated = System.currentTimeMillis(),
                isOnline = isAnySuccess,
                partialErrors = partialErrors
            )

            if (!isCurrentGeneration(generation, profile.id)) {
                // The user switched miners while this fetch was in flight.
                // Drop the result: it must never overwrite the new miner's
                // screen or resurrect the old active profile.
                return@supervisorScope Result.failure(
                    IllegalStateException("Refresh superseded by a miner switch")
                )
            }

            // Clear mismatch only after proving this generation is still active.
            _identityMismatch.value = null
            _dashboardData.value = updatedData
            _dashboardError.value = if (isAnySuccess) {
                null
            } else {
                "Could not connect to miner at ${profile.host}"
            }

            if (isAnySuccess) {
                val firstPoolUser = LiveIdentity.poolWorker(pools)
                val mac = sysInfo?.mac
                if ((profile.workerName.isBlank() && !firstPoolUser.isNullOrBlank()) || (profile.macAddress.isBlank() && !mac.isNullOrBlank())) {
                    val updatedProfile = profile.copy(
                        workerName = if (profile.workerName.isNotBlank()) profile.workerName else (firstPoolUser ?: ""),
                        macAddress = if (profile.macAddress.isNotBlank()) profile.macAddress else (mac ?: "")
                    )
                    if (_activeProfile.compareAndSet(profile, updatedProfile)) {
                        onProfileAutoUpdated?.invoke(updatedProfile)
                    } else if (isCurrentGeneration(generation, profile.id)) {
                        onProfileAutoUpdated?.invoke(updatedProfile)
                    }
                }
                Result.success(updatedData)
            } else {
                Result.failure(Exception("Could not connect to miner at ${profile.host}"))
            }
        } catch (e: CancellationException) {
            // A profile switch cancels in-flight refreshes on purpose; that is
            // not a connection failure and must not touch the published state.
            throw e
        } catch (e: Exception) {
            if (isCurrentGeneration(generation, profile.id)) {
                val message = e.message ?: "Unknown connection error"
                _dashboardError.value = message
                _dashboardData.update { current ->
                    when {
                        current?.profileId == profile.id -> current.copy(
                            isOnline = false,
                            partialErrors = listOf(message)
                        )
                        // First load: publish an explicit offline snapshot so
                        // the UI can show an error state with Retry instead of
                        // sitting on a null that looks like a dead miner.
                        current == null -> MinerDashboardData(
                            profileId = profile.id,
                            isOnline = false,
                            partialErrors = listOf(message)
                        )
                        else -> current
                    }
                }
            }
            Result.failure(e)
        } finally {
            _isRefreshing.value = false
        }
    }

    suspend fun fetchCurrentLog(): Result<String> = withContext(Dispatchers.IO) {
        val profile = _activeProfile.value
            ?: return@withContext Result.failure(IllegalStateException("No active miner profile"))
        readApi.getCurrentLog(profile)
    }

    suspend fun fetchHistoryLog(): Result<String> = withContext(Dispatchers.IO) {
        val profile = _activeProfile.value
            ?: return@withContext Result.failure(IllegalStateException("No active miner profile"))
        readApi.getHistoryLog(profile)
    }

    suspend fun getAvailableLogDates(): Result<List<String>> = withContext(Dispatchers.IO) {
        val profile = _activeProfile.value
            ?: return@withContext Result.failure(IllegalStateException("No active miner profile"))
        readApi.getAvailableLogDates(profile)
    }

    fun getStoredDailyAnalyses(minerId: String): List<DailyMinerAnalysis> {
        return analysisStorage?.getAllAnalyses(minerId) ?: emptyList()
    }

    fun getDailyAnalysis(minerId: String, date: String): DailyMinerAnalysis? {
        return analysisStorage?.getAnalysis(minerId, date)
    }

    /**
     * Executes the internal temporary acquisition, extraction, analysis, and persistence pipeline.
     */
    suspend fun analyzeLogDates(
        selectedRawDateIds: List<String>,
        cacheDir: File,
        onProgress: (phase: String, progress: Float) -> Unit = { _, _ -> }
    ): Result<List<DailyMinerAnalysis>> = withContext(Dispatchers.IO) {
        val profile = _activeProfile.value
            ?: return@withContext Result.failure(IllegalStateException("No active miner profile"))

        if (selectedRawDateIds.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("No dates selected for analysis"))
        }

        val tempSessionDir = File(cacheDir, "analysis_temp_${System.currentTimeMillis()}")
        tempSessionDir.mkdirs()

        var tarFile: File? = null
        val extractedDir = File(tempSessionDir, "extracted")

        try {
            // Phase 1: Request archive creation on miner
            onProgress("Requesting log archive from miner...", 0.15f)
            val backupResult = readApi.createLogBackup(profile, selectedRawDateIds)
            val archiveName = backupResult.getOrElse { err ->
                return@withContext Result.failure(err)
            }

            // Phase 2: Stream download the archive to temporary storage
            onProgress("Downloading log archive...", 0.35f)
            if (archiveName.isBlank() || archiveName.contains('/') || archiveName.contains('\\') || archiveName.contains("..")) {
                return@withContext Result.failure(SecurityException("Invalid log archive filename"))
            }
            val candidateFile = File(tempSessionDir, archiveName)
            if (!candidateFile.canonicalPath.startsWith(tempSessionDir.canonicalPath + File.separator)) {
                return@withContext Result.failure(SecurityException("Invalid log archive path"))
            }
            tarFile = candidateFile
            val downloadResult = readApi.downloadLogArchive(
                profile = profile,
                archiveName = archiveName,
                destinationFile = tarFile,
                onProgress = { bytesRead, totalBytes ->
                    val frac = if (totalBytes > 0) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0.5f
                    val mappedProgress = 0.35f + (frac * 0.35f) // 0.35 to 0.70
                    val mbRead = String.format(java.util.Locale.US, "%.1f", bytesRead / (1024.0 * 1024.0))
                    val mbTotal = if (totalBytes > 0) String.format(java.util.Locale.US, "%.1f", totalBytes / (1024.0 * 1024.0)) + " MB" else ""
                    onProgress("Downloading archive ($mbRead MB / $mbTotal)...", mappedProgress)
                }
            )

            downloadResult.getOrElse { err ->
                return@withContext Result.failure(err)
            }

            // Phase 3: Extract archive in temporary folder
            onProgress("Extracting log files...", 0.75f)
            extractedDir.mkdirs()
            TarExtractor.extractTar(tarFile, extractedDir)

            // Phase 4: Analyze files per calendar date
            onProgress("Analyzing log data and metrics...", 0.88f)
            val analyses = DailyLogAnalyzer.analyzeExtractedData(
                extractedRoot = extractedDir,
                minerId = profile.id,
                targetRawDateIds = selectedRawDateIds
            )

            // Phase 5: Persist compact daily records
            onProgress("Saving analysis results...", 0.96f)
            analysisStorage?.saveAnalyses(profile.id, analyses)

            onProgress("Analysis complete!", 1.0f)
            Result.success(analyses)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            // Phase 6: ALWAYS cleanup temporary extracted files and downloaded TAR
            try {
                tarFile?.delete()
                extractedDir.deleteRecursively()
                tempSessionDir.deleteRecursively()
            } catch (cleanupEx: Exception) {
                cleanupEx.printStackTrace()
            }
        }
    }
}
