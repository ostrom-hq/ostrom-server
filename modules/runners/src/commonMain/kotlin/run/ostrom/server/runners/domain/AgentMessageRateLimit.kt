// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import run.ostrom.server.kernel.errors.ErrorKind
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * At most [perWindow] messages per sending session in a sliding [window], per replica (TeamCode's `EventRateLimit` of
 * the messages between sessions: 30 an hour, `429 agent_message_rate_limit`). Bounded: past [maxKeys] sessions, the
 * one that sent least recently is forgotten.
 *
 * @param clock The time.
 * @param perWindow The messages a session sends in a window.
 * @param window The window.
 * @param maxKeys The most sessions remembered.
 */
class AgentMessageRateLimit(
    private val clock: Clock,
    private val perWindow: Int = SendAgentMessageUseCaseImpl.MAX_PER_HOUR,
    private val window: Duration = 1.hours,
    private val maxKeys: Int = MAX_KEYS,
) {
    private val lock = Mutex()
    private val sent = LinkedHashMap<Uuid, ArrayDeque<Instant>>()

    /**
     * Counts one message of [session], or refuses it.
     *
     * @param session The sending session.
     *
     * @throws AgentMessageException `agent_message_rate_limit` (429) past the limit; the message is not counted.
     */
    suspend fun check(session: Uuid) = lock.withLock {
        val now = clock.now()
        val times = sent.remove(session) ?: ArrayDeque()
        while (times.isNotEmpty() && times.first() <= now - window) times.removeFirst()
        sent[session] = times
        if (times.size >= perWindow) {
            throw AgentMessageException(
                ErrorKind.RATE_LIMITED,
                "agent_message_rate_limit",
                "A session sends at most $perWindow messages an hour to other sessions.",
            )
        }
        times.addLast(now)
        if (sent.size > maxKeys) sent.remove(sent.keys.first())
    }

    private companion object {
        const val MAX_KEYS = 10_000
    }
}
