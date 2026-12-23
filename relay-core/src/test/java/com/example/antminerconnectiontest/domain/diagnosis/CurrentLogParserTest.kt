package com.example.antminerconnectiontest.domain.diagnosis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentLogParserTest {

    @Test
    fun parsesRealFormatOverMaxTempLine() {
        val log = "2026-12-20 18:14:02 over max temp, pcb temp 78 (max 77), chip temp 93 (max 95)\n"
        val res = CurrentLogParser.parseIncremental(log)
        assertFalse(res.skippedUnchanged)
        assertEquals(1, res.newEvents.size)
        val ev = res.newEvents.single()
        assertEquals(LogEventType.OVER_MAX_TEMP, ev.type)
        assertEquals(78, ev.pcbTemp)
        assertEquals(77, ev.maxPcbTemp)
        assertEquals(93, ev.chipTemp)
        assertEquals(95, ev.maxChipTemp)
    }

    @Test
    fun parsesBadAsicFindCountAndPoolResolveFailure() {
        val log = """
            2026-12-20 18:20:01 chain[2] find 5 asic
            2026-12-20 18:20:02 chain[2] bad asic[5]
            2026-12-20 18:21:00 Failed to resolve stratum.pool.com
        """.trimIndent()

        val res = CurrentLogParser.parseIncremental(log)
        assertEquals(3, res.newEvents.size)

        assertEquals(LogEventType.FIND_ASIC_COUNT, res.newEvents[0].type)
        assertEquals(2, res.newEvents[0].chainIndex)
        assertEquals(5, res.newEvents[0].asicCount)

        assertEquals(LogEventType.BAD_ASIC, res.newEvents[1].type)
        assertEquals(2, res.newEvents[1].chainIndex)

        assertEquals(LogEventType.POOL_DNS_OR_STRATUM, res.newEvents[2].type)
    }

    @Test
    fun skipsUnchangedHashAndParsesOnlyNewLinesIncrementally() {
        val logV1 = "2026-12-20 18:00:00 miner started\n2026-12-20 18:01:00 find 77 asic\n"
        val r1 = CurrentLogParser.parseIncremental(logV1, null)
        assertEquals(1, r1.newEvents.size)

        // Same text -> SHA-256 skip
        val rSame = CurrentLogParser.parseIncremental(logV1, r1.nextCursor)
        assertTrue(rSame.skippedUnchanged)
        assertTrue(rSame.newEvents.isEmpty())

        // Appended line -> parses ONLY the new line
        val logV2 = logV1 + "2026-12-20 18:02:00 Failed to resolve pool.example\n"
        val r2 = CurrentLogParser.parseIncremental(logV2, r1.nextCursor)
        assertFalse(r2.skippedUnchanged)
        assertEquals(1, r2.parsedLineCount)
        assertEquals(1, r2.newEvents.size)
        assertEquals(LogEventType.POOL_DNS_OR_STRATUM, r2.newEvents.single().type)
    }

    @Test
    fun detectsSessionResetAndClockJump() {
        val boot1 = "2015-01-01 00:00:05 boot start\n2015-01-01 00:00:10 line two\n2015-01-01 00:00:15 line three\n"
        val r1 = CurrentLogParser.parseIncremental(boot1)
        assertFalse(r1.sessionResetDetected)
        assertFalse(r1.clockJumpDetected)

        // Clock jump 2015 -> 2026 (NTP sync) in appended line
        val withJump = boot1 + "2026-12-20 18:00:00 ntp synced\n"
        val rJump = CurrentLogParser.parseIncremental(withJump, r1.nextCursor)
        assertTrue(rJump.clockJumpDetected)
        assertTrue(rJump.newEvents.any { it.type == LogEventType.CLOCK_JUMP })

        // Shorter log -> session reset (power/restart)
        val resetLog = "2015-01-01 00:00:01 fresh boot\n"
        val rReset = CurrentLogParser.parseIncremental(resetLog, rJump.nextCursor)
        assertTrue(rReset.sessionResetDetected)
        assertTrue(rReset.newEvents.any { it.type == LogEventType.SESSION_RESET })
    }

    @Test
    fun capsTailSizeOnVeryLargeLog() {
        val filler = (1..2000).joinToString("\n") { "2026-12-20 12:00:00 normal tick $it xxxxxxxxxxxxxxxxxxxxxxxxx" }
        val bigLog = "$filler\n2026-12-20 18:14:02 over max temp, pcb temp 78 (max 77), chip temp 93 (max 95)\n"
        val res = CurrentLogParser.parseIncremental(bigLog, maxTailBytes = 4096)
        assertTrue(res.newEvents.any { it.type == LogEventType.OVER_MAX_TEMP })
    }
}
