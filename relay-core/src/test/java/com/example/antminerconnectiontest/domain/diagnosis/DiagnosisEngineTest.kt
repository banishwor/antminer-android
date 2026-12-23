package com.example.antminerconnectiontest.domain.diagnosis

import com.example.antminerconnectiontest.domain.model.ChainStats
import com.example.antminerconnectiontest.domain.model.FanStats
import com.example.antminerconnectiontest.domain.model.LiveIdentity
import com.example.antminerconnectiontest.domain.model.MinerPool
import com.example.antminerconnectiontest.domain.model.MinerStats
import com.example.antminerconnectiontest.domain.model.MinerSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosisEngineTest {

    private val proven = LiveIdentity.Verdict(LiveIdentity.Decision.VERIFIED, "banishwor.001")
    private val mismatched = LiveIdentity.Verdict(LiveIdentity.Decision.MISMATCH, "stranger.009")

    private fun normalSummary(
        elapsed: Long = 3600L,
        rate5s: Double = 110.0,
        ideal: Double = 110.0
    ) = MinerSummary(
        elapsedSeconds = elapsed,
        hashrate5s = rate5s,
        hashrateAvg = rate5s,
        hashrateIdeal = ideal
    )

    private fun normalChains(
        c1Asics: Int = 77,
        c2Asics: Int = 77,
        c3Asics: Int = 77,
        c1Rate: Double = 36.6,
        c2Rate: Double = 36.6,
        c3Rate: Double = 36.6,
        chipMax: Int = 60,
        pcbMax: Int = 53
    ) = listOf(
        ChainStats(1, 0, c1Rate, 36.6, 500.0, c1Asics, "ooo", chipMax, 52, listOf(chipMax, 55), pcbMax, 47, listOf(pcbMax, 48), 0, emptyList(), 0L, 0.0),
        ChainStats(2, 1, c2Rate, 36.6, 500.0, c2Asics, "ooo", chipMax, 52, listOf(chipMax, 55), pcbMax, 47, listOf(pcbMax, 48), 0, emptyList(), 0L, 0.0),
        ChainStats(3, 2, c3Rate, 36.6, 500.0, c3Asics, "ooo", chipMax, 52, listOf(chipMax, 55), pcbMax, 47, listOf(pcbMax, 48), 0, emptyList(), 0L, 0.0)
    )

    private fun normalFans(rpms: List<Int> = listOf(5800, 5800, 5750, 5750)) =
        rpms.mapIndexed { idx, rpm -> FanStats(idx + 1, rpm) }

    private fun normalPool(status: String = "Alive", accepted: Long = 100L) =
        listOf(MinerPool(0, "stratum+tcp://pool.example:3333", "banishwor.001", status, 0, accepted, 0L))

    @Test
    fun unprovenIdentityProducesZeroAlerts() {
        val engine = DiagnosisEngine()
        val sample = MinerTelemetrySample(
            timestampMs = 1000L,
            isOnline = true,
            summary = normalSummary(),
            stats = MinerStats(normalChains(chipMax = 92, pcbMax = 76), normalFans(listOf(0, 5800, 5800, 5800)), 0L, 92, 76, 5800),
            pools = normalPool("Dead")
        )
        assertTrue(engine.evaluate("banishwor.001", mismatched, sample).isEmpty())
        assertTrue(engine.historyFor("banishwor.001").isEmpty())
    }

    @Test
    fun heatingAlertStateChangeOnlyWithHysteresisAndRecovery() {
        val engine = DiagnosisEngine()
        val t0 = 1_000_000L

        // Raise warning at chip 76°C
        val r1 = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(t0, true, normalSummary(), MinerStats(normalChains(chipMax = 76, pcbMax = 60), normalFans(), 0L, 76, 60, 5800), normalPool(accepted = 100L))
        )
        assertEquals(1, r1.size)
        assertTrue(r1.single() is DiagnosisTransition.Raised)
        assertEquals(DiagnosisCause.HEATING, r1.single().event.cause)
        assertEquals(DiagnosisSeverity.WARNING, r1.single().event.severity)

        // Same warning repeated -> NO duplicate transition
        val r2 = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(t0 + 15_000L, true, normalSummary(), MinerStats(normalChains(chipMax = 77, pcbMax = 60), normalFans(), 0L, 77, 60, 5800), normalPool(accepted = 110L))
        )
        assertTrue(r2.isEmpty())

        // Still inside hysteresis band (73°C > 72°C clear threshold) -> does NOT recover
        val r3 = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(t0 + 120_000L, true, normalSummary(), MinerStats(normalChains(chipMax = 73, pcbMax = 58), normalFans(), 0L, 73, 58, 5800), normalPool(accepted = 150L))
        )
        assertTrue(r3.isEmpty())

        // Below clear threshold (65°C) — starts cooldown
        val r4 = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(t0 + 150_000L, true, normalSummary(), MinerStats(normalChains(chipMax = 65, pcbMax = 55), normalFans(), 0L, 65, 55, 5800), normalPool(accepted = 180L))
        )
        assertTrue(r4.isEmpty())

        // Still below clear threshold after 60s cooldown -> Recovered!
        val r5 = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(t0 + 210_000L, true, normalSummary(), MinerStats(normalChains(chipMax = 63, pcbMax = 54), normalFans(), 0L, 63, 54, 5800), normalPool(accepted = 220L))
        )
        assertEquals(1, r5.size)
        assertTrue(r5.single() is DiagnosisTransition.Recovered)
        assertEquals(DiagnosisCause.HEATING, r5.single().event.cause)
    }

    @Test
    fun fanZeroRpmIsCritical() {
        val engine = DiagnosisEngine()
        val transitions = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(1000L, true, normalSummary(), MinerStats(normalChains(), normalFans(listOf(5800, 0, 5800, 5800)), 0L, 60, 53, 5800), normalPool())
        )
        assertEquals(1, transitions.size)
        assertEquals(DiagnosisCause.FAN_FAILURE, transitions.single().event.cause)
        assertEquals(DiagnosisSeverity.CRITICAL, transitions.single().event.severity)
    }

    @Test
    fun poolOfflineDetected() {
        val engine = DiagnosisEngine()
        val transitions = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(1000L, true, normalSummary(rate5s = 0.0), MinerStats(normalChains(), normalFans(), 0L, 58, 50, 5800), normalPool("Dead"))
        )
        assertEquals(1, transitions.size)
        assertEquals(DiagnosisCause.INTERNET_POOL, transitions.single().event.cause)
    }

    @Test
    fun powerRestartDetectedAfterUnreachableAndUptimeReset() {
        val engine = DiagnosisEngine()
        engine.evaluate("banishwor.001", proven, MinerTelemetrySample(1000L, true, normalSummary(elapsed = 10_000L), MinerStats(normalChains(), normalFans(), 0L, 60, 53, 5800), normalPool()))
        engine.evaluate("banishwor.001", proven, MinerTelemetrySample(16_000L, false))
        val transitions = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(31_000L, true, normalSummary(elapsed = 45L), MinerStats(normalChains(), normalFans(), 0L, 55, 48, 5800), normalPool())
        )
        assertEquals(1, transitions.size)
        assertEquals(DiagnosisCause.POWER_RESTART, transitions.single().event.cause)
    }

    @Test
    fun invalidSensorTemp255NeverTriggersHeating() {
        val engine = DiagnosisEngine()
        val transitions = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(1000L, true, normalSummary(), MinerStats(normalChains(chipMax = 60, pcbMax = 53), normalFans(), 0L, 255, 53, 5800), normalPool())
        )
        assertEquals(1, transitions.size)
        assertEquals(DiagnosisCause.SENSOR_INVALID, transitions.single().event.cause)
    }

    @Test
    fun conflictingWarningsReportUnclear() {
        val engine = DiagnosisEngine()
        val transitions = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(
                1000L, true,
                normalSummary(rate5s = 70.0),
                MinerStats(normalChains(chipMax = 76, pcbMax = 66), normalFans(), 0L, 76, 66, 5800),
                normalPool("Dead")
            )
        )
        assertEquals(1, transitions.size)
        assertEquals(DiagnosisCause.UNCLEAR, transitions.single().event.cause)
    }

    @Test
    fun replay_2026_12_20_S19kPro_overheatFiresBeforeThermalStopThenChipIssueOnReboot() {
        val engine = DiagnosisEngine()
        val baseTime = 1_797_770_040_000L // 2026-12-20 18:04:00 IST reference

        // Establish normal baseline (77 ASICs per chain, PCB 53°C)
        val baseline = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(
                baseTime, true,
                normalSummary(elapsed = 7200L),
                MinerStats(normalChains(chipMax = 62, pcbMax = 53), normalFans(), 0L, 62, 53, 5800),
                normalPool()
            )
        )
        assertTrue(baseline.isEmpty())

        // 43 seconds later: PCB jumps 53 -> 65°C (+16.7°C/min) — MUST fire HEATING CRITICAL
        // well BEFORE the firmware stop 10 minutes later at PCB 78°C!
        val earlyWarning = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(
                baseTime + 43_000L, true,
                normalSummary(elapsed = 7243L),
                MinerStats(normalChains(chipMax = 74, pcbMax = 65), normalFans(), 0L, 74, 65, 5800),
                normalPool()
            )
        )
        assertTrue(earlyWarning.any { it.event.cause == DiagnosisCause.HEATING && it.event.severity == DiagnosisSeverity.CRITICAL })

        // 10 minutes later: firmware thermal stop log line arrives
        val stopLog = CurrentLogParser.parseIncremental(
            "2026-12-20 18:14:02 over max temp, pcb temp 78 (max 77), chip temp 93 (max 95)\n"
        )
        assertTrue(stopLog.newEvents.any { it.type == LogEventType.OVER_MAX_TEMP })

        // Later boot: chain 1 = 0 ASICs, chain 2 = 5 ASICs (bad asic[5]) -> CHIP_ISSUE CRITICAL
        val bootLogs = CurrentLogParser.parseIncremental(
            """
            2026-12-20 18:30:01 chain[1] find 0 asic
            2026-12-20 18:30:02 chain[2] find 5 asic
            2026-12-20 18:30:03 chain[2] bad asic[5]
            """.trimIndent()
        )
        val afterBoot = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(
                baseTime + 1_560_000L, true,
                normalSummary(elapsed = 60L, rate5s = 36.0, ideal = 110.0),
                MinerStats(normalChains(c1Asics = 0, c2Asics = 5, c3Asics = 77, c1Rate = 0.0, c2Rate = 2.0, c3Rate = 34.0, chipMax = 58, pcbMax = 49), normalFans(), 120L, 58, 49, 5800),
                normalPool()
            ),
            logEvents = bootLogs.newEvents
        )
        assertTrue(afterBoot.any { it.event.cause == DiagnosisCause.CHIP_ISSUE && it.event.severity == DiagnosisSeverity.CRITICAL })
    }

    @Test
    fun seedHistory_restoresWithoutReAlertingAndAdvancesSequence() {
        val engine = DiagnosisEngine()
        val old = DiagnosisEvent(
            id = "banishwor.001_HEATING_7",
            workerKey = "banishwor.001",
            workerDisplay = "banishwor.001",
            cause = DiagnosisCause.HEATING,
            severity = DiagnosisSeverity.WARNING,
            confidence = DiagnosisConfidence.HIGH,
            title = "Heating Warning",
            summary = "Old event",
            evidenceLines = listOf("Chip temp 76 °C"),
            suggestedAction = "Check fans",
            firstSeenMs = 1000L,
            lastSeenMs = 1000L,
            recovered = true,
            recoveredAtMs = 2000L
        )
        engine.seedHistory(listOf(old))
        assertEquals(1, engine.historyFor("banishwor.001").size)
        assertTrue(engine.activeEventsFor("banishwor.001").isEmpty())

        // Raising a new alert must NOT collide with persisted id suffix _7
        val raised = engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(10_000L, true, normalSummary(), MinerStats(normalChains(), normalFans(listOf(0, 5800, 5800, 5800)), 0L, 60, 53, 5800), normalPool())
        )
        assertEquals(1, raised.size)
        assertTrue(raised.single().event.id.endsWith("_8"))
        assertEquals(2, engine.historyFor("banishwor.001").size)
    }

    @Test
    fun multiWorker_historiesStayIsolatedOnMismatch() {
        val engine = DiagnosisEngine()
        val provenB = LiveIdentity.Verdict(LiveIdentity.Decision.VERIFIED, "banishwor.002")
        engine.evaluate(
            "banishwor.001", proven,
            MinerTelemetrySample(1000L, true, normalSummary(), MinerStats(normalChains(), normalFans(listOf(0, 5800, 5800, 5800)), 0L, 60, 53, 5800), normalPool())
        )
        engine.evaluate(
            "banishwor.002", provenB,
            MinerTelemetrySample(2000L, true, normalSummary(), MinerStats(normalChains(), normalFans(), 0L, 60, 53, 5800), normalPool("Dead"))
        )
        // Mismatch on worker 1 must not pollute or erase worker 1 or worker 2 history
        assertTrue(engine.evaluate("banishwor.001", mismatched, MinerTelemetrySample(3000L, true, normalSummary())).isEmpty())
        assertEquals(1, engine.historyFor("banishwor.001").size)
        assertEquals(1, engine.historyFor("banishwor.002").size)
        assertEquals(DiagnosisCause.FAN_FAILURE, engine.historyFor("banishwor.001").single().cause)
        assertEquals(DiagnosisCause.INTERNET_POOL, engine.historyFor("banishwor.002").single().cause)
    }
}
