package com.example.antminerconnectiontest.data.repository

import com.example.antminerconnectiontest.data.storage.MinerStorageManager
import com.example.antminerconnectiontest.domain.model.MinerMerge
import com.example.antminerconnectiontest.domain.model.MinerProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Manages multiple saved miner profiles and persists them securely.
 */
class MinerProfileManager(
    private val storageManager: MinerStorageManager? = null
) {

    private val _savedProfiles = MutableStateFlow<List<MinerProfile>>(emptyList())
    val savedProfiles: StateFlow<List<MinerProfile>> = _savedProfiles.asStateFlow()

    private val _activeProfileId = MutableStateFlow<String?>(null)
    val activeProfileId: StateFlow<String?> = _activeProfileId.asStateFlow()

    init {
        // Restore profiles from persistent storage
        if (storageManager != null) {
            val loaded = storageManager.loadSavedProfiles()
            _savedProfiles.value = loaded
            val lastActiveId = storageManager.getLastActiveProfileId()
            if (lastActiveId != null && loaded.any { it.id == lastActiveId }) {
                _activeProfileId.value = lastActiveId
            } else {
                _activeProfileId.value = loaded.firstOrNull()?.id
            }
        }
    }

    fun saveOrUpdateProfile(
        profile: MinerProfile,
        setActive: Boolean = true,
        preserveExistingPassword: Boolean = true
    ) {
        val incomingWorker = MinerMerge.normalizeWorkerName(profile.workerName)
        var resultId = profile.id
        while (true) {
            val currentList = _savedProfiles.value
            val existingIndex = currentList.indexOfFirst { existing ->
                val existingWorker = MinerMerge.normalizeWorkerName(existing.workerName)
                when {
                    existing.id == profile.id -> true
                    incomingWorker.isNotBlank() && existingWorker.isNotBlank() ->
                        incomingWorker == existingWorker
                    incomingWorker.isBlank() && existingWorker.isBlank() ->
                        existing.host == profile.host && existing.location == profile.location
                    // Exactly one side knows its worker: the known
                    // identity cannot be contradicted by an address, and
                    // the anonymous side cannot vouch for the machine —
                    // no merge.
                    else -> false
                }
            }
            val nextList = if (existingIndex >= 0) {
                val existing = currentList[existingIndex]
                val merged = profile.copy(
                    id = existing.id,
                    nickname = if (profile.nickname.isNotBlank()) profile.nickname else existing.nickname,
                    location = if (profile.location.isNotBlank() && profile.location != "Default Location") profile.location else existing.location,
                    workerName = if (profile.workerName.isNotBlank()) profile.workerName else existing.workerName,
                    macAddress = if (profile.macAddress.isNotBlank()) profile.macAddress else existing.macAddress,
                    password = when {
                        !preserveExistingPassword && profile.password.isNotBlank() -> profile.password
                        profile.password.isNotBlank() && profile.password != "root" -> profile.password
                        else -> existing.password
                    }
                )
                resultId = merged.id
                currentList.toMutableList().apply {
                    this[existingIndex] = merged
                }
            } else {
                resultId = profile.id
                currentList + profile
            }
            if (_savedProfiles.compareAndSet(currentList, nextList)) {
                break
            }
        }
        if (setActive || _activeProfileId.value == null) {
            _activeProfileId.value = resultId
        }
        persist()
    }

    fun updateProfileHostByWorkerName(workerName: String, newHost: String): MinerProfile? {
        val targetNorm = MinerMerge.normalizeWorkerName(workerName)
        if (targetNorm.isBlank() || newHost.isBlank()) return null
        var result: MinerProfile? = null
        while (true) {
            val currentList = _savedProfiles.value
            var candidate: MinerProfile? = null
            val nextList = currentList.map {
                if (MinerMerge.normalizeWorkerName(it.workerName) == targetNorm) {
                    val updated = it.copy(host = newHost, lastConnected = System.currentTimeMillis())
                    candidate = updated
                    updated
                } else {
                    it
                }
            }
            if (_savedProfiles.compareAndSet(currentList, nextList)) {
                result = candidate
                break
            }
        }
        if (result != null) {
            persist()
        }
        return result
    }

    /**
     * Tap-to-rename (v0.5.5): point an existing saved profile at the NEW
     * pool worker its miner now proves, in place — same id, host,
     * nickname, location and credentials; no duplicate, no data clear.
     *
     * Called ONLY from an explicit user tap on a proven identity
     * mismatch; never automatically (at another site a different miner
     * can answer at the same IP with a different worker, and silently
     * renaming there would steal that identity — see v0.5.3).
     *
     * Returns the updated profile, or null when the profile is gone,
     * the new name is blank, or ANOTHER saved profile already carries
     * that worker identity (renaming would create two profiles for one
     * identity — the caller surfaces that instead of merging silently).
     */
    fun updateProfileWorkerName(profileId: String, newWorkerName: String): MinerProfile? {
        val newWorker = newWorkerName.trim()
        if (newWorker.isBlank()) return null
        val newNorm = MinerMerge.normalizeWorkerName(newWorker)
        var updated: MinerProfile? = null
        _savedProfiles.update { currentList ->
            val target = currentList.firstOrNull { it.id == profileId } ?: return@update currentList
            if (MinerMerge.normalizeWorkerName(target.workerName) == newNorm) {
                updated = target
                return@update currentList
            }
            val taken = currentList.any {
                it.id != profileId && MinerMerge.normalizeWorkerName(it.workerName) == newNorm
            }
            if (taken) return@update currentList
            val renamed = target.copy(
                workerName = newWorker,
                // Lite-saved profiles mirror the worker into displayName;
                // follow it only when it was exactly the old worker.
                displayName = if (target.displayName == target.workerName) newWorker else target.displayName,
                lastConnected = System.currentTimeMillis()
            )
            updated = renamed
            currentList.map { if (it.id == profileId) renamed else it }
        }
        val applied = _savedProfiles.value.firstOrNull { it.id == profileId }
            ?.takeIf { MinerMerge.normalizeWorkerName(it.workerName) == newNorm }
        if (updated != null && applied != null) {
            persist()
            return applied
        }
        return null
    }

    /** True when a DIFFERENT saved profile already carries [workerName] (normalised). */
    fun isWorkerNameTakenByOther(profileId: String, workerName: String): Boolean {
        val norm = MinerMerge.normalizeWorkerName(workerName)
        if (norm.isBlank()) return false
        return _savedProfiles.value.any {
            it.id != profileId && MinerMerge.normalizeWorkerName(it.workerName) == norm
        }
    }

    fun updateNicknameAndLocation(profileId: String, newNickname: String, newLocation: String) {
        _savedProfiles.update { currentList ->
            currentList.map {
                if (it.id == profileId) {
                    it.copy(nickname = newNickname, location = newLocation)
                } else {
                    it
                }
            }
        }
        persist()
    }

    fun selectProfile(profileId: String): MinerProfile? {
        val selected = _savedProfiles.value.firstOrNull { it.id == profileId }
        if (selected != null) {
            _activeProfileId.value = profileId
            storageManager?.setLastActiveProfileId(profileId)
        }
        return selected
    }

    fun removeProfile(profileId: String) {
        _savedProfiles.update { currentList ->
            currentList.filterNot { it.id == profileId }
        }
        if (_activeProfileId.value == profileId) {
            val next = _savedProfiles.value.firstOrNull()?.id
            _activeProfileId.value = next
            storageManager?.setLastActiveProfileId(next)
        }
        persist()
    }

    fun getActiveProfile(): MinerProfile? {
        val id = _activeProfileId.value ?: return null
        return _savedProfiles.value.firstOrNull { it.id == id }
    }

    private fun persist() {
        storageManager?.saveProfiles(_savedProfiles.value)
        storageManager?.setLastActiveProfileId(_activeProfileId.value)
    }
}
