package com.example.antminerconnectiontest.domain.diagnosis

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON codec for [DiagnosisEvent] lists so serialization is unit-testable
 * without Android SharedPreferences.
 */
object DiagnosisEventJson {
    fun encode(events: List<DiagnosisEvent>): String {
        val arr = JSONArray()
        for (ev in events) {
            val obj = JSONObject()
            obj.put("id", ev.id)
            obj.put("workerKey", ev.workerKey)
            obj.put("workerDisplay", ev.workerDisplay)
            obj.put("cause", ev.cause.name)
            obj.put("severity", ev.severity.name)
            obj.put("confidence", ev.confidence.name)
            obj.put("title", ev.title)
            obj.put("summary", ev.summary)
            val evidenceArr = JSONArray()
            ev.evidenceLines.forEach { evidenceArr.put(it) }
            obj.put("evidenceLines", evidenceArr)
            obj.put("suggestedAction", ev.suggestedAction)
            obj.put("firstSeenMs", ev.firstSeenMs)
            obj.put("lastSeenMs", ev.lastSeenMs)
            obj.put("recovered", ev.recovered)
            if (ev.recoveredAtMs != null) {
                obj.put("recoveredAtMs", ev.recoveredAtMs)
            }
            obj.put("acknowledged", ev.acknowledged)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<DiagnosisEvent> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = mutableListOf<DiagnosisEvent>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val cause = runCatching { DiagnosisCause.valueOf(obj.optString("cause")) }.getOrNull() ?: continue
                val severity = runCatching { DiagnosisSeverity.valueOf(obj.optString("severity")) }.getOrNull() ?: continue
                val confidence = runCatching { DiagnosisConfidence.valueOf(obj.optString("confidence")) }.getOrNull() ?: DiagnosisConfidence.MEDIUM
                val evidenceArr = obj.optJSONArray("evidenceLines")
                val evidence = buildList {
                    if (evidenceArr != null) {
                        for (j in 0 until evidenceArr.length()) {
                            evidenceArr.optString(j).takeIf { it.isNotBlank() }?.let(this::add)
                        }
                    }
                }
                val workerKey = obj.optString("workerKey")
                if (workerKey.isBlank()) continue
                out += DiagnosisEvent(
                    id = obj.optString("id"),
                    workerKey = workerKey,
                    workerDisplay = obj.optString("workerDisplay", workerKey),
                    cause = cause,
                    severity = severity,
                    confidence = confidence,
                    title = obj.optString("title"),
                    summary = obj.optString("summary"),
                    evidenceLines = evidence,
                    suggestedAction = obj.optString("suggestedAction"),
                    firstSeenMs = obj.optLong("firstSeenMs", 0L),
                    lastSeenMs = obj.optLong("lastSeenMs", 0L),
                    recovered = obj.optBoolean("recovered", false),
                    recoveredAtMs = if (obj.has("recoveredAtMs") && !obj.isNull("recoveredAtMs")) obj.optLong("recoveredAtMs") else null,
                    acknowledged = obj.optBoolean("acknowledged", false)
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }
}

/**
 * Lightweight capped persistence for per-miner diagnosis event history so app
 * restarts and process death never erase evidence/history.
 */
class DiagnosisHistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_FILE = "antminer_diagnosis_history"
        private const val KEY_EVENTS = "events_json"
        const val MAX_EVENTS_PER_WORKER = 50
        const val MAX_TOTAL_EVENTS = 250
        private val LOCK = Any()
    }

    fun loadAll(): List<DiagnosisEvent> = synchronized(LOCK) {
        DiagnosisEventJson.decode(prefs.getString(KEY_EVENTS, null))
    }

    fun saveAll(events: List<DiagnosisEvent>) = synchronized(LOCK) {
        val capped = events
            .sortedByDescending { it.lastSeenMs }
            .groupBy { it.workerKey }
            .values
            .flatMap { it.take(MAX_EVENTS_PER_WORKER) }
            .sortedByDescending { it.lastSeenMs }
            .take(MAX_TOTAL_EVENTS)
        prefs.edit().putString(KEY_EVENTS, DiagnosisEventJson.encode(capped)).commit()
    }
}
