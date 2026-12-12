// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * What a session that writes to another and waits for its reply asks for.
 *
 * @property orgId The organization.
 * @property memberId The sending member.
 * @property senderSessionId The sending session, where the wait is open and woken.
 * @property targetSessionId The session it waits for.
 * @property targetName That session's name.
 * @property timeoutSeconds How long it waits.
 * @property clientMessageId Makes a retry open one wait.
 */
data class ReplyWaitRequest(
    val orgId: Uuid,
    val memberId: String,
    val senderSessionId: String,
    val targetSessionId: String,
    val targetName: String,
    val timeoutSeconds: Long,
    val clientMessageId: String?,
)

/**
 * The waits of messages between sessions (`runners.cloud.agentmessages.v1`, TeamCode's `session` waits): the sender
 * of a message that expects a reply waits for it, asked of nobody, resolved by the reply or else its timeout, and
 * counted in its session's open waits. The automations module binds it; the runners module's messages use it.
 */
interface AgentReplyWaits {
    /**
     * Opens the sender's wait for the reply.
     *
     * @param request The message's wait.
     *
     * @return The wait, the earlier one for a retry with the same [ReplyWaitRequest.clientMessageId].
     *
     * @throws WaitLimitException When the sending session holds as many open waits as it may.
     */
    suspend fun open(request: ReplyWaitRequest): Wait

    /**
     * A `session` wait of the organization, open or not.
     *
     * @param orgId The organization.
     * @param id The wait.
     *
     * @return It, or null when it is no `session` wait of the organization.
     */
    suspend fun find(orgId: Uuid, id: Uuid): Wait?

    /**
     * Resolves an open `session` wait with its reply ([AgentMessages.REPLIED]) and wakes its session.
     *
     * @param orgId The organization.
     * @param id The wait.
     * @param values The reply ([AgentMessages.TEXT] and the others).
     * @param author The replying member.
     *
     * @return The wait, or null when it was no longer open (timed out, cancelled, replied).
     */
    suspend fun reply(orgId: Uuid, id: Uuid, values: Map<String, JsonElement>, author: String): Wait?

    /**
     * Cancels an open `session` wait: its message never left.
     *
     * @param orgId The organization.
     * @param id The wait.
     */
    suspend fun cancel(orgId: Uuid, id: Uuid)
}

/**
 * [AgentReplyWaits] on the waits' repository: the reply resolves like an answer (`wake_pending` with it) and wakes
 * the session through [events], as an answer does; the clock's pass ([ResolveDueWaitsUseCase]) times it out.
 *
 * @param repository Where waits are stored.
 * @param events Told of each wait opened, resolved or cancelled.
 * @param clock The time.
 */
class AgentReplyWaitsImpl(
    private val repository: WaitsRepository,
    private val events: WaitEvents,
    private val clock: Clock,
) : AgentReplyWaits {
    override suspend fun open(request: ReplyWaitRequest): Wait {
        val now = clock.now()
        val name = request.targetName.filterNot { it.isISOControl() }.take(MAX_NAME)
        val title = "Reply from session \"$name\""
        val key = request.clientMessageId?.let { "agent-message:$it" }
        val wait = Wait(
            id = Uuid.random(),
            orgId = request.orgId,
            kind = TimedWaitRules.TIMED,
            status = WaitStatus.OPEN,
            sessionId = request.senderSessionId,
            runId = null,
            assignee = request.memberId,
            createdBy = request.memberId,
            question = WaitSpec(
                title = title,
                refs = listOf(WaitRef(AgentMessages.SESSION_REF, request.targetSessionId, title = name)),
            ),
            answer = null,
            createdAt = now,
            resolvedAt = null,
            idempotencyKey = key,
            timer = WaitTimer(WaitResolver.SESSION, now + request.timeoutSeconds.seconds),
        )
        return when (repository.createWithinLimit(wait, MAX_OPEN, listOf(request.senderSessionId))) {
            CreateOutcome.CREATED -> wait.also { events.created(it) }
            CreateOutcome.AT_LIMIT -> throw WaitLimitException(MAX_OPEN)
            // A retry of the same message: the wait it opened.
            CreateOutcome.DUPLICATE -> key?.let { repository.findByIdempotencyKey(request.orgId, request.memberId, it) }
                ?: throw WaitKeyConflictException()
        }
    }

    override suspend fun find(orgId: Uuid, id: Uuid): Wait? =
        repository.get(orgId, id)?.takeIf { it.resolver == WaitResolver.SESSION }

    override suspend fun reply(orgId: Uuid, id: Uuid, values: Map<String, JsonElement>, author: String): Wait? {
        val answer = WaitAnswer(AgentMessages.REPLIED, values, author, clock.now())
        return repository.resolve(orgId, id, answer)?.also { events.resolved(it) }
    }

    override suspend fun cancel(orgId: Uuid, id: Uuid) {
        repository.cancel(orgId, id, clock.now())?.let { events.cancelled(it) }
    }

    private companion object {
        /** A session's open waits, as an agent's ([AskWaitUseCaseImpl]). */
        const val MAX_OPEN = 20

        /** The most of the other session's name in the title. */
        const val MAX_NAME = 160
    }
}
