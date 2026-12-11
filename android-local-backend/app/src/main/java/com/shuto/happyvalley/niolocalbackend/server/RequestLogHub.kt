package com.shuto.happyvalley.niolocalbackend.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

data class RequestLogEntry(
    val id: Long,
    val timestamp: String,
    val level: String,
    val method: String,
    val path: String,
    val statusCode: Int?,
    val durationMs: Long?,
    val summary: String
)

class RequestLogHub(
    private val maxEntries: Int = 200
) {
    private val lock = Any()
    private val nextId = AtomicLong(0L)
    private val entries = ArrayDeque<RequestLogEntry>(maxEntries.coerceAtLeast(1))
    private val _logs = MutableStateFlow<List<RequestLogEntry>>(emptyList())

    val logs: StateFlow<List<RequestLogEntry>> = _logs.asStateFlow()

    fun append(
        level: String,
        method: String,
        path: String,
        statusCode: Int?,
        durationMs: Long?,
        summary: String
    ) {
        val entry = RequestLogEntry(
            id = nextId.incrementAndGet(),
            timestamp = Instant.now().toString(),
            level = level.trim().uppercase().ifEmpty { "INFO" },
            method = method.trim().uppercase().ifEmpty { "GET" },
            path = sanitizePath(path),
            statusCode = statusCode,
            durationMs = durationMs?.coerceAtLeast(0L),
            summary = sanitizeSummary(summary)
        )
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > maxEntries.coerceAtLeast(1)) {
                entries.removeFirst()
            }
            _logs.value = entries.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            _logs.value = emptyList()
        }
    }

    companion object {
        private val BEARER_REGEX = Regex("(?i)Bearer\\s+\\S+")
        private val PEM_REGEX = Regex("-----BEGIN [^-]+-----[\\s\\S]*")
        private val SECRET_KV_REGEX = Regex(
            "(?i)(api[_-]?key|control[_-]?key|x-api-key|x-vehicle-control-key|pin[_-]?code|control[_-]?pin|signing[_-]?salt|bearer[_-]?token|access[_-]?token|refresh[_-]?token|password|secret)\\s*[:=]\\s*\\S+"
        )

        internal fun sanitizePath(rawPath: String): String {
            val noQuery = rawPath.substringBefore('?').trim()
            return if (noQuery.isEmpty()) "/" else noQuery.take(200)
        }

        internal fun sanitizeSummary(rawSummary: String): String {
            val cleaned = rawSummary
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace(PEM_REGEX, "[REDACTED_PEM]")
                .replace(BEARER_REGEX, "Bearer [REDACTED]")
                .replace(SECRET_KV_REGEX, "$1=[REDACTED]")
                .trim()
            return if (cleaned.length <= 240) cleaned else cleaned.take(237) + "..."
        }
    }
}
