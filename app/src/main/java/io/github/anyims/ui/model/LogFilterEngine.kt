package io.github.anyims.ui.model

/**
 * Pure-JVM parser, filter, truncation guard, and plain-text exporter for AnyImsLog lines.
 *
 * Standard AnyImsLog format: `HH:mm:ss.SSS [L/Tag] message`
 * Supports nested brackets inside tags (e.g. `[I/SlotCtrl[s0]]`, `[E/Engine[s0/g1]]`)
 * as well as malformed or continuation lines without crashing.
 */
object LogFilterEngine {

    const val DEFAULT_MAX_LINES = 600
    const val DEFAULT_MAX_EXPORT_CHARS = 90_000

    enum class LogLevel(val code: String) {
        ALL("ALL"),
        INFO("I"),
        WARN("W"),
        ERROR("E");

        companion object {
            fun fromCode(code: String): LogLevel = when (code.trim().uppercase()) {
                "I", "INFO" -> INFO
                "W", "WARN", "WARNING" -> WARN
                "E", "ERROR" -> ERROR
                else -> ALL
            }
        }
    }

    data class LogEntry(
        val index: Int,
        val timestamp: String,
        val level: LogLevel,
        val tag: String,
        val message: String,
        val rawLine: String
    )

    data class LogFilterCriteria(
        val level: LogLevel = LogLevel.ALL,
        val tagQuery: String = "",
        val textQuery: String = "",
        val maxLines: Int = DEFAULT_MAX_LINES
    )

    data class LogFilterResult(
        val entries: List<LogEntry>,
        val totalCount: Int,
        val matchedCount: Int,
        val truncated: Boolean
    )

    // Matches `HH:mm:ss.SSS [I|W|E/ComponentWithOptional[Brackets]] message`
    // DOT_MATCHES_ALL ensures single entries that contain embedded newlines still parse cleanly.
    private val LINE_REGEX = Regex(
        pattern = "^(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+\\[([IWE])/((?:[^\\[\\]\\s]|\\[[^\\[\\]]*\\])+)\\]\\s?(.*)$",
        option = RegexOption.DOT_MATCHES_ALL
    )

    fun parseLine(rawLine: String, index: Int = 0): LogEntry {
        val match = LINE_REGEX.matchEntire(rawLine)
        if (match != null) {
            val ts = match.groupValues[1]
            val lvl = LogLevel.fromCode(match.groupValues[2])
            val tag = match.groupValues[3]
            val msg = match.groupValues[4]
            return LogEntry(
                index = index,
                timestamp = ts,
                level = lvl,
                tag = tag,
                message = msg,
                rawLine = rawLine
            )
        }
        return LogEntry(
            index = index,
            timestamp = "",
            level = LogLevel.INFO,
            tag = "",
            message = rawLine,
            rawLine = rawLine
        )
    }

    fun parseLines(rawLines: List<String>): List<LogEntry> {
        if (rawLines.isEmpty()) return emptyList()
        val result = ArrayList<LogEntry>(rawLines.size)
        var idx = 0
        for (raw in rawLines) {
            // Handle embedded newlines cleanly while keeping standard header lines intact
            if (raw.contains('\n')) {
                val subLines = raw.split(Regex("\\r?\\n"))
                var firstParsedLevel = LogLevel.INFO
                var firstParsedTag = ""
                for ((subIdx, sub) in subLines.withIndex()) {
                    if (subIdx == 0) {
                        val parsed = parseLine(sub, idx++)
                        firstParsedLevel = parsed.level
                        firstParsedTag = parsed.tag
                        result.add(parsed)
                    } else if (sub.isNotEmpty()) {
                        result.add(
                            LogEntry(
                                index = idx++,
                                timestamp = "",
                                level = firstParsedLevel,
                                tag = firstParsedTag,
                                message = sub,
                                rawLine = sub
                            )
                        )
                    }
                }
            } else {
                result.add(parseLine(raw, idx++))
            }
        }
        return result
    }

    fun parseRawText(rawText: String): List<LogEntry> {
        if (rawText.isBlank()) return emptyList()
        val split = rawText.split(Regex("\\r?\\n"))
        // Drop only a trailing empty line produced by a terminal '\n'
        val trimmed = if (split.isNotEmpty() && split.last().isEmpty()) split.dropLast(1) else split
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.mapIndexed { idx, line -> parseLine(line, idx) }
    }

    fun filter(entries: List<LogEntry>, criteria: LogFilterCriteria): LogFilterResult {
        if (entries.isEmpty()) {
            return LogFilterResult(
                entries = emptyList(),
                totalCount = 0,
                matchedCount = 0,
                truncated = false
            )
        }
        val tagFilter = criteria.tagQuery.trim()
        val textFilter = criteria.textQuery.trim()
        val cap = criteria.maxLines.coerceAtLeast(0)

        val matched = entries.filter { entry ->
            val levelOk = criteria.level == LogLevel.ALL || entry.level == criteria.level
            val tagOk = tagFilter.isEmpty() || entry.tag.contains(tagFilter, ignoreCase = true)
            val textOk = textFilter.isEmpty() ||
                entry.message.contains(textFilter, ignoreCase = true) ||
                entry.tag.contains(textFilter, ignoreCase = true) ||
                entry.rawLine.contains(textFilter, ignoreCase = true)
            levelOk && tagOk && textOk
        }

        val truncated = matched.size > cap
        val output = if (truncated) {
            if (cap == 0) emptyList() else matched.takeLast(cap)
        } else {
            matched
        }

        return LogFilterResult(
            entries = output,
            totalCount = entries.size,
            matchedCount = matched.size,
            truncated = truncated
        )
    }

    fun filterLines(rawLines: List<String>, criteria: LogFilterCriteria): LogFilterResult =
        filter(parseLines(rawLines), criteria)

    fun filterRawText(rawText: String, criteria: LogFilterCriteria): LogFilterResult =
        filter(parseRawText(rawText), criteria)

    fun formatForExport(
        entries: List<LogEntry>,
        header: String? = null,
        maxChars: Int = DEFAULT_MAX_EXPORT_CHARS
    ): String {
        if (entries.isEmpty() || maxChars <= 0) return ""
        val prefix = if (!header.isNullOrBlank()) {
            "${header.trim()}\n----------------------------------------\n"
        } else {
            ""
        }
        val body = entries.joinToString("\n") { it.rawLine }
        val full = prefix + body
        if (full.length <= maxChars) return full

        val truncNotice = "... (日志超出导出长度上限，已仅保留最新部分) ...\n"
        val budget = (maxChars - prefix.length - truncNotice.length).coerceAtLeast(0)
        if (budget == 0) {
            return full.takeLast(maxChars)
        }
        val kept = ArrayDeque<String>()
        var used = 0
        for (i in entries.lastIndex downTo 0) {
            val line = entries[i].rawLine
            val extra = if (kept.isEmpty()) line.length else line.length + 1
            if (used + extra > budget) {
                if (kept.isEmpty()) {
                    kept.addFirst(line.takeLast(budget))
                }
                break
            }
            kept.addFirst(line)
            used += extra
        }
        return prefix + truncNotice + kept.joinToString("\n")
    }

    fun extractUniqueTags(entries: List<LogEntry>): List<String> =
        entries.asSequence()
            .map { it.tag }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .toList()
}
