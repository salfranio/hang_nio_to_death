package com.shuto.happyvalley.niolocalbackend.server

import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.SseEventPayload
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

data class SseEvent(
    val id: Long,
    val eventType: String,
    val reason: String,
    val occurredAt: String
)

class SseEventHub(
    private val replayLimit: Int = 256,
    private val heartbeatIntervalMs: Long = 15_000L
) {
    private val lock = Any()
    private var nextId: Long = 0L
    private val history = ArrayDeque<SseEvent>(replayLimit.coerceAtLeast(1))
    private val subscribers = LinkedHashSet<Subscriber>()

    private inner class Subscriber {
        val channel = Channel<SseEvent>(capacity = replayLimit.coerceAtLeast(16))
        val lagged = AtomicBoolean(false)
    }

    inner class SseSubscription internal constructor(
        private val subscriber: Subscriber,
        val initialFrames: List<Pair<Long, String>>,
        val initialLastSent: Long
    ) {
        suspend fun streamTo(channel: ByteWriteChannel) {
            var lastSent = initialLastSent
            try {
                for ((frameId, frame) in initialFrames) {
                    channel.writeStringUtf8(frame)
                    if (frameId > lastSent) {
                        lastSent = frameId
                    }
                }
                channel.flush()

                val effectiveHeartbeatMs = heartbeatIntervalMs.coerceAtLeast(1L)
                while (currentCoroutineContext().isActive) {
                    val received: ChannelResult<SseEvent>? = withTimeoutOrNull(effectiveHeartbeatMs) {
                        subscriber.channel.receiveCatching()
                    }
                    if (received == null) {
                        channel.writeStringUtf8(HEARTBEAT_FRAME)
                        channel.flush()
                        continue
                    }
                    if (received.isClosed) {
                        break
                    }
                    val event = received.getOrNull() ?: break
                    if (event.id <= lastSent) {
                        continue
                    }
                    val wasLagged = subscriber.lagged.getAndSet(false)
                    if (wasLagged || event.id != lastSent + 1L) {
                        var latest = event.id
                        while (true) {
                            val drained = subscriber.channel.tryReceive().getOrNull() ?: break
                            if (drained.id > latest) {
                                latest = drained.id
                            }
                        }
                        val hubLatest = latestId()
                        val resyncRevision = maxOf(latest, hubLatest)
                        lastSent = resyncRevision
                        val reason = if (wasLagged) "consumer_lag" else "event_gap"
                        channel.writeStringUtf8(formatControlFrame("resync", resyncRevision, reason))
                        channel.flush()
                        continue
                    }
                    lastSent = event.id
                    channel.writeStringUtf8(formatEventFrame(event))
                    channel.flush()
                }
            } finally {
                close()
            }
        }

        fun close() {
            synchronized(lock) {
                subscribers.remove(subscriber)
            }
            subscriber.channel.close()
        }
    }

    fun publish(eventType: String, reason: String): SseEvent {
        val now = Instant.now().toString()
        val event: SseEvent
        synchronized(lock) {
            nextId += 1L
            event = SseEvent(
                id = nextId,
                eventType = eventType,
                reason = reason,
                occurredAt = now
            )
            history.addLast(event)
            while (history.size > replayLimit.coerceAtLeast(1)) {
                history.removeFirst()
            }
            for (sub in subscribers) {
                val result = sub.channel.trySend(event)
                if (result.isFailure) {
                    sub.lagged.set(true)
                }
            }
        }
        return event
    }

    fun latestId(): Long = synchronized(lock) { nextId }

    fun activeSubscriberCount(): Int = synchronized(lock) { subscribers.size }

    fun subscribe(lastEventId: String?): SseSubscription {
        val subscriber = Subscriber()
        val initialFrames = mutableListOf<Pair<Long, String>>()
        val initialLastSent: Long
        synchronized(lock) {
            subscribers.add(subscriber)
            val latest = nextId
            val oldest = history.firstOrNull()?.id ?: 0L
            if (lastEventId == null) {
                initialLastSent = latest
                initialFrames.add(latest to formatControlFrame("ready", latest, "initial_connect"))
            } else {
                val cursor = lastEventId.trim().toLongOrNull()
                val minAllowed = (oldest - 1L).coerceAtLeast(0L)
                if (cursor != null && cursor in minAllowed..latest) {
                    initialLastSent = cursor
                    for (event in history) {
                        if (event.id > cursor) {
                            initialFrames.add(event.id to formatEventFrame(event))
                        }
                    }
                } else {
                    initialLastSent = latest
                    initialFrames.add(latest to formatControlFrame("resync", latest, "cursor_unavailable"))
                }
            }
        }
        return SseSubscription(
            subscriber = subscriber,
            initialFrames = initialFrames,
            initialLastSent = initialLastSent
        )
    }

    fun closeAll() {
        val active: List<Subscriber>
        synchronized(lock) {
            active = subscribers.toList()
            subscribers.clear()
        }
        active.forEach { it.channel.close() }
    }

    companion object {
        const val HEARTBEAT_FRAME: String = ": heartbeat\n\n"
        private const val RETRY_MS: Int = 3000

        fun formatEventFrame(event: SseEvent): String {
            val payload = LocalBackendJson.encodeToString(
                SseEventPayload(
                    schemaVersion = 1,
                    occurredAt = event.occurredAt,
                    revision = event.id,
                    reason = event.reason
                )
            )
            return "id: ${event.id}\nevent: ${event.eventType}\nretry: $RETRY_MS\ndata: $payload\n\n"
        }

        fun formatControlFrame(kind: String, revision: Long, reason: String): String {
            val payload = LocalBackendJson.encodeToString(
                SseEventPayload(
                    schemaVersion = 1,
                    occurredAt = Instant.now().toString(),
                    revision = revision,
                    reason = reason
                )
            )
            return "id: $revision\nevent: $kind\nretry: $RETRY_MS\ndata: $payload\n\n"
        }
    }
}
