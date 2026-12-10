package io.github.anyims.ui

import io.github.anyims.ui.model.LogFilterEngine
import io.github.anyims.ui.model.LogFilterEngine.LogFilterCriteria
import io.github.anyims.ui.model.LogFilterEngine.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogFilterEngineTest {

    @Test
    fun parseLineHandlesStandardNestedTagsEmptyMessageAndMalformedLines() {
        val info = LogFilterEngine.parseLine("18:24:10.123 [I/NetEnv] Network changed: wlan0", 0)
        assertEquals("18:24:10.123", info.timestamp)
        assertEquals(LogLevel.INFO, info.level)
        assertEquals("NetEnv", info.tag)
        assertEquals("Network changed: wlan0", info.message)

        val nestedTagWarn = LogFilterEngine.parseLine("18:24:11.402 [W/SlotCtrl[s0]] Connect gen=3 failed: DNS timeout", 1)
        assertEquals("18:24:11.402", nestedTagWarn.timestamp)
        assertEquals(LogLevel.WARN, nestedTagWarn.level)
        assertEquals("SlotCtrl[s0]", nestedTagWarn.tag)
        assertEquals("Connect gen=3 failed: DNS timeout", nestedTagWarn.message)

        val engineErr = LogFilterEngine.parseLine("18:24:12.005 [E/Engine[s0/g1]] IKE_SA_INIT failed", 2)
        assertEquals(LogLevel.ERROR, engineErr.level)
        assertEquals("Engine[s0/g1]", engineErr.tag)
        assertEquals("IKE_SA_INIT failed", engineErr.message)

        val emptyMsg = LogFilterEngine.parseLine("18:24:13.000 [I/Status]", 3)
        assertEquals(LogLevel.INFO, emptyMsg.level)
        assertEquals("Status", emptyMsg.tag)
        assertEquals("", emptyMsg.message)

        val malformed = LogFilterEngine.parseLine("\tat io.github.anyims.ike.IkeV2EpdgClient.connect(IkeV2EpdgClient.kt:88)", 4)
        assertEquals("", malformed.timestamp)
        assertEquals(LogLevel.INFO, malformed.level)
        assertEquals("", malformed.tag)
        assertEquals(malformed.rawLine, malformed.message)

        // LogLevel.fromCode aliases
        assertEquals(LogLevel.INFO, LogLevel.fromCode("i"))
        assertEquals(LogLevel.INFO, LogLevel.fromCode("INFO"))
        assertEquals(LogLevel.WARN, LogLevel.fromCode("warning"))
        assertEquals(LogLevel.ERROR, LogLevel.fromCode("error"))
        assertEquals(LogLevel.ALL, LogLevel.fromCode("unknown"))
    }

    @Test
    fun parseLinesAndParseRawTextHandleMultilineCrlfAndEmptyInput() {
        assertTrue(LogFilterEngine.parseLines(emptyList()).isEmpty())
        assertTrue(LogFilterEngine.parseRawText("").isEmpty())
        assertTrue(LogFilterEngine.parseRawText("\n").isEmpty())

        // Embedded multiline entry in parseLines inherits parent level & tag and skips blank continuation lines
        val multi = LogFilterEngine.parseLines(
            listOf(
                "18:00:01.000 [E/IkeV2] Handshake failed\r\n\tat Frame1\r\n\r\n\tat Frame2",
                "18:00:02.000 [I/NetEnv] Recovered"
            )
        )
        assertEquals(4, multi.size)
        assertEquals(listOf(0, 1, 2, 3), multi.map { it.index })
        assertEquals(LogLevel.ERROR, multi[0].level)
        assertEquals("IkeV2", multi[0].tag)
        assertEquals(LogLevel.ERROR, multi[1].level)
        assertEquals("IkeV2", multi[1].tag)
        assertEquals("\tat Frame1", multi[1].message)
        assertEquals(LogLevel.ERROR, multi[2].level)
        assertEquals("\tat Frame2", multi[2].message)
        assertEquals(LogLevel.INFO, multi[3].level)
        assertEquals("NetEnv", multi[3].tag)

        // parseRawText handles Windows CRLF and trailing newline
        val rawText = "18:00:01.000 [I/A] one\r\n18:00:02.000 [W/B] two\r\nplain line\r\n"
        val parsedRaw = LogFilterEngine.parseRawText(rawText)
        assertEquals(3, parsedRaw.size)
        assertEquals("A", parsedRaw[0].tag)
        assertEquals(LogLevel.WARN, parsedRaw[1].level)
        assertEquals("plain line", parsedRaw[2].message)
    }

    @Test
    fun filterSupportsLevelsTagSubstringCaseInsensitiveSearchAndEmptyStates() {
        // Empty input
        val emptyRes = LogFilterEngine.filter(emptyList(), LogFilterCriteria())
        assertEquals(0, emptyRes.totalCount)
        assertEquals(0, emptyRes.matchedCount)
        assertFalse(emptyRes.truncated)
        assertTrue(emptyRes.entries.isEmpty())

        val rawLines = listOf(
            "18:24:10.123 [I/NetEnv] Wi-Fi wlan0 validated",
            "18:24:11.402 [W/SlotCtrl[s0]] Connect gen=3 failed: DNS Timeout",
            "18:24:11.900 [I/SlotCtrl[s1]] Disabled -> stock IMS",
            "18:24:12.005 [E/CarrierCfg] overrideConfig failed: SecurityException",
            "18:24:13.250 [E/SlotCtrl[s0]] SIP REGISTER 403 Forbidden"
        )

        // Level filters
        val allRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(level = LogLevel.ALL))
        assertEquals(5, allRes.totalCount)
        assertEquals(5, allRes.matchedCount)

        val infoRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(level = LogLevel.INFO))
        assertEquals(2, infoRes.matchedCount)
        assertTrue(infoRes.entries.all { it.level == LogLevel.INFO })

        val warnRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(level = LogLevel.WARN))
        assertEquals(1, warnRes.matchedCount)
        assertEquals("SlotCtrl[s0]", warnRes.entries.single().tag)

        val errRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(level = LogLevel.ERROR))
        assertEquals(2, errRes.matchedCount)
        assertTrue(errRes.entries.all { it.level == LogLevel.ERROR })

        // Trimmed case-insensitive tag filter
        val tagRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(tagQuery = " slotctrl "))
        assertEquals(3, tagRes.matchedCount)

        // Case-insensitive keyword search across message and tag
        val msgQueryRes = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(textQuery = "  dns timeout "))
        assertEquals(1, msgQueryRes.matchedCount)
        assertEquals("SlotCtrl[s0]", msgQueryRes.entries.single().tag)

        val tagQueryViaText = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(textQuery = "CARRIERCFG"))
        assertEquals(1, tagQueryViaText.matchedCount)

        // Combined level + tag + text filter
        val combo = LogFilterEngine.filterLines(
            rawLines,
            LogFilterCriteria(level = LogLevel.ERROR, tagQuery = "s0", textQuery = "403")
        )
        assertEquals(1, combo.matchedCount)
        assertTrue(combo.entries.single().message.contains("403"))

        // No-match case distinguishes totalCount > 0 from matchedCount == 0
        val noMatch = LogFilterEngine.filterLines(rawLines, LogFilterCriteria(textQuery = "nonexistent_token_xyz"))
        assertEquals(5, noMatch.totalCount)
        assertEquals(0, noMatch.matchedCount)
        assertTrue(noMatch.entries.isEmpty())
    }

    @Test
    fun filterTruncatesSafelyAtMaxLinesPreservingLatestEntries() {
        val rawLines = (0 until 1_000).map { i ->
            String.format("18:00:%02d.%03d [I/Burst] line-%04d", (i / 100) % 60, i % 1000, i)
        }

        // Default cap (600) keeps latest 600 entries (#400..#999)
        val defaultCap = LogFilterEngine.filterLines(rawLines, LogFilterCriteria())
        assertEquals(1_000, defaultCap.totalCount)
        assertEquals(1_000, defaultCap.matchedCount)
        assertEquals(LogFilterEngine.DEFAULT_MAX_LINES, defaultCap.entries.size)
        assertTrue(defaultCap.truncated)
        assertEquals("line-0400", defaultCap.entries.first().message)
        assertEquals("line-0999", defaultCap.entries.last().message)

        // Exact boundary does not set truncated
        val exact = LogFilterEngine.filterLines(rawLines.take(50), LogFilterCriteria(maxLines = 50))
        assertFalse(exact.truncated)
        assertEquals(50, exact.entries.size)

        // Zero or negative maxLines returns empty safely without throwing
        val zeroCap = LogFilterEngine.filterLines(rawLines.take(5), LogFilterCriteria(maxLines = 0))
        assertTrue(zeroCap.truncated)
        assertEquals(5, zeroCap.matchedCount)
        assertTrue(zeroCap.entries.isEmpty())

        val negCap = LogFilterEngine.filterLines(rawLines.take(5), LogFilterCriteria(maxLines = -10))
        assertTrue(negCap.truncated)
        assertTrue(negCap.entries.isEmpty())
    }

    @Test
    fun formatForExportAndExtractUniqueTagsRespectHeaderAndCharCap() {
        val entries = LogFilterEngine.parseLines(
            listOf(
                "18:00:01.000 [I/NetEnv] alpha",
                "18:00:02.000 [W/SlotCtrl[s0]] beta",
                "raw continuation without tag",
                "18:00:03.000 [E/NetEnv] gamma"
            )
        )

        assertEquals(listOf("NetEnv", "SlotCtrl[s0]"), LogFilterEngine.extractUniqueTags(entries))
        assertEquals("", LogFilterEngine.formatForExport(emptyList(), header = "AnyIMS"))
        assertEquals("", LogFilterEngine.formatForExport(entries, maxChars = 0))

        // Plain export without header
        val plain = LogFilterEngine.formatForExport(entries)
        assertEquals(entries.joinToString("\n") { it.rawLine }, plain)

        // Export with header
        val withHeader = LogFilterEngine.formatForExport(entries, header = "  AnyIMS Log Export  ")
        assertTrue(withHeader.startsWith("AnyIMS Log Export\n----------------------------------------\n"))
        assertTrue(withHeader.endsWith("18:00:03.000 [E/NetEnv] gamma"))

        // Truncated export strictly obeys maxChars and keeps newest lines
        val bigEntries = (1..200).map { i ->
            LogFilterEngine.parseLine("18:00:00.000 [I/Dump] payload-entry-$i-${"x".repeat(40)}", i)
        }
        val capped = LogFilterEngine.formatForExport(bigEntries, header = "AnyIMS Export", maxChars = 350)
        assertTrue("Export length ${capped.length} exceeded cap 350", capped.length <= 350)
        assertTrue(capped.startsWith("AnyIMS Export\n"))
        assertTrue(capped.contains("已仅保留最新部分"))
        assertTrue(capped.contains("payload-entry-200"))
        assertFalse(capped.contains("payload-entry-1-"))

        // Tiny maxChars smaller than header + notice still obeys cap without throwing
        val tiny = LogFilterEngine.formatForExport(bigEntries, header = "Very Long Header Title", maxChars = 25)
        assertTrue("Tiny export length ${tiny.length} exceeded cap 25", tiny.length <= 25)
    }
}
