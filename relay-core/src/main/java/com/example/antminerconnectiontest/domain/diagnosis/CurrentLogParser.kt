package com.example.antminerconnectiontest.domain.diagnosis

import java.security.MessageDigest

/**
 * Incremental parser for stock Bitmain Antminer `/cgi-bin/log.cgi` text.
 *
 * Guarantees:
 *  - Caps parsed tail size ([DEFAULT_MAX_TAIL_BYTES]) because real-world
 *    `log.cgi` response sizes vary and are unmeasured.
 *  - SHA-256 hashes the capped tail; if unchanged vs [previousCursor],
 *    returns `skippedUnchanged = true` with zero line parsing.
 *  - Parses only NEW lines since [previousCursor.lastLineCount].
 *  - Detects log resets (shrunk line count or changed header line) and
 *    NTP clock jumps (e.g. 2015 -> 2026) as new sessions / restart events.
 */
object CurrentLogParser {

    /** 256 KB tail cap keeps memory and CPU predictable on mobile devices. */
    const val DEFAULT_MAX_TAIL_BYTES = 256 * 1024

    private val TIMESTAMP_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}:\d{2}:\d{2})""")
    private val OVER_MAX_TEMP_REGEX = Regex(
        """over\s+max\s+temp(?:.*?pcb\s+temp\s+(-?\d+)\s*\(max\s+(-?\d+)\))?(?:.*?chip\s+temp\s+(-?\d+)\s*\(max\s+(-?\d+)\))?""",
        RegexOption.IGNORE_CASE
    )
    private val VOLTAGE_STEP_REGEX = Regex(
        """(?:reduce|lower|step[\s-]*down|drop)\s+voltage|voltage\s+step[\s-]*down""",
        RegexOption.IGNORE_CASE
    )
    private val BAD_ASIC_REGEX = Regex(
        """(?:chain\s*\[?(\d+)\]?.*?bad\s+asic|bad\s+asic(?:\s*\[?(\d+)\]?)?)""",
        RegexOption.IGNORE_CASE
    )
    private val FIND_ASIC_REGEX = Regex(
        """(?:chain\s*\[?(\d+)\]?[^\n]*?)?find\s+(\d+)\s+asic""",
        RegexOption.IGNORE_CASE
    )
    private val PLL_ERROR_REGEX = Regex("""pll\s*(?:err|error|lock\s+fail|config\s+fail)""", RegexOption.IGNORE_CASE)
    private val POWER_OFF_BOARD_REGEX = Regex(
        """power\s*off\s*(?:hash\s*)?board|chain\s*\[?(\d+)\]?[^\n]*power\s*off""",
        RegexOption.IGNORE_CASE
    )
    private val POOL_ERROR_REGEX = Regex(
        """failed\s+to\s+resolve|stratum\s+connection\s+interrupted|stratum.*disconnect|waiting\s+for\s+work|pool\s+\d+\s+dead|no\s+servers\s+could\s+be\s+used""",
        RegexOption.IGNORE_CASE
    )

    fun parseIncremental(
        rawLog: String,
        previousCursor: LogCursor? = null,
        maxTailBytes: Int = DEFAULT_MAX_TAIL_BYTES
    ): LogParseResult {
        val capped = capTail(rawLog, maxTailBytes)
        val hash = sha256(capped)

        if (previousCursor != null && previousCursor.lastHash == hash && hash.isNotEmpty()) {
            return LogParseResult(
                skippedUnchanged = true,
                sessionResetDetected = false,
                clockJumpDetected = false,
                newEvents = emptyList(),
                nextCursor = previousCursor,
                parsedLineCount = 0
            )
        }

        val lines = capped.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() }
            .toList()

        if (lines.isEmpty()) {
            return LogParseResult(
                skippedUnchanged = false,
                sessionResetDetected = false,
                clockJumpDetected = false,
                newEvents = emptyList(),
                nextCursor = LogCursor(lastHash = hash, lastLineCount = 0),
                parsedLineCount = 0
            )
        }

        val firstLine = lines.first()
        val prevCount = previousCursor?.lastLineCount ?: 0
        val tailTruncated = capped.length < rawLog.length
        val sessionReset = previousCursor != null && previousCursor.lastHash.isNotEmpty() && (
            lines.size < prevCount ||
                (!tailTruncated && previousCursor.lastFirstLine.isNotEmpty() && firstLine != previousCursor.lastFirstLine)
            )

        val startIndex = if (previousCursor == null || sessionReset || tailTruncated && lines.size <= prevCount) {
            if (tailTruncated && previousCursor != null && previousCursor.lastTimestampText.isNotEmpty()) {
                val idx = lines.indexOfLast { it.startsWith(previousCursor.lastTimestampText) }
                if (idx >= 0) (idx + 1).coerceAtMost(lines.size) else 0
            } else {
                0
            }
        } else {
            prevCount.coerceAtMost(lines.size)
        }

        val events = mutableListOf<LogEvent>()
        if (sessionReset) {
            events += LogEvent(
                type = LogEventType.SESSION_RESET,
                timestampText = extractTimestamp(firstLine) ?: "",
                rawLine = "Log session reset detected (${prevCount}→${lines.size} lines)"
            )
        }

        var lastYear = if (sessionReset) null else previousCursor?.lastYear
        var lastTs = previousCursor?.lastTimestampText.orEmpty()
        var clockJumpDetected = false

        for (i in startIndex until lines.size) {
            val line = lines[i]
            val tsMatch = TIMESTAMP_REGEX.find(line)
            val tsText = tsMatch?.value.orEmpty()
            if (tsText.isNotEmpty()) {
                lastTs = tsText
                val year = tsMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (year != null) {
                    if (lastYear != null && (year - lastYear) >= 2) {
                        clockJumpDetected = true
                        events += LogEvent(
                            type = LogEventType.CLOCK_JUMP,
                            timestampText = tsText,
                            rawLine = line
                        )
                    }
                    lastYear = year
                }
            }

            parseLine(line, tsText)?.let(events::add)
        }

        val nextCursor = LogCursor(
            lastHash = hash,
            lastLineCount = lines.size,
            lastFirstLine = firstLine,
            lastYear = lastYear,
            lastTimestampText = lastTs
        )

        return LogParseResult(
            skippedUnchanged = false,
            sessionResetDetected = sessionReset,
            clockJumpDetected = clockJumpDetected,
            newEvents = events,
            nextCursor = nextCursor,
            parsedLineCount = (lines.size - startIndex).coerceAtLeast(0)
        )
    }

    private fun parseLine(line: String, tsText: String): LogEvent? {
        OVER_MAX_TEMP_REGEX.find(line)?.let { m ->
            return LogEvent(
                type = LogEventType.OVER_MAX_TEMP,
                timestampText = tsText,
                rawLine = line,
                pcbTemp = m.groupValues.getOrNull(1)?.toIntOrNull(),
                maxPcbTemp = m.groupValues.getOrNull(2)?.toIntOrNull(),
                chipTemp = m.groupValues.getOrNull(3)?.toIntOrNull(),
                maxChipTemp = m.groupValues.getOrNull(4)?.toIntOrNull()
            )
        }

        if (VOLTAGE_STEP_REGEX.containsMatchIn(line)) {
            return LogEvent(
                type = LogEventType.VOLTAGE_STEP_DOWN,
                timestampText = tsText,
                rawLine = line
            )
        }

        POWER_OFF_BOARD_REGEX.find(line)?.let { m ->
            return LogEvent(
                type = LogEventType.POWER_OFF_HASHBOARD,
                timestampText = tsText,
                rawLine = line,
                chainIndex = m.groupValues.getOrNull(1)?.toIntOrNull()
            )
        }

        FIND_ASIC_REGEX.find(line)?.let { m ->
            val chain = m.groupValues.getOrNull(1)?.toIntOrNull()
            val count = m.groupValues.getOrNull(2)?.toIntOrNull()
            return LogEvent(
                type = LogEventType.FIND_ASIC_COUNT,
                timestampText = tsText,
                rawLine = line,
                chainIndex = chain,
                asicCount = count
            )
        }

        BAD_ASIC_REGEX.find(line)?.let { m ->
            val chain = m.groupValues.getOrNull(1)?.toIntOrNull()
                ?: m.groupValues.getOrNull(2)?.toIntOrNull()
            return LogEvent(
                type = LogEventType.BAD_ASIC,
                timestampText = tsText,
                rawLine = line,
                chainIndex = chain
            )
        }

        if (PLL_ERROR_REGEX.containsMatchIn(line)) {
            return LogEvent(
                type = LogEventType.PLL_ERROR,
                timestampText = tsText,
                rawLine = line
            )
        }

        if (POOL_ERROR_REGEX.containsMatchIn(line)) {
            return LogEvent(
                type = LogEventType.POOL_DNS_OR_STRATUM,
                timestampText = tsText,
                rawLine = line
            )
        }

        return null
    }

    private fun extractTimestamp(line: String): String? = TIMESTAMP_REGEX.find(line)?.value

    private fun capTail(raw: String, maxBytes: Int): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return raw
        val sliced = String(bytes, bytes.size - maxBytes, maxBytes, Charsets.UTF_8)
        val firstNewline = sliced.indexOf('\n')
        return if (firstNewline >= 0 && firstNewline + 1 < sliced.length) {
            sliced.substring(firstNewline + 1)
        } else {
            sliced
        }
    }

    private fun sha256(text: String): String {
        if (text.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
