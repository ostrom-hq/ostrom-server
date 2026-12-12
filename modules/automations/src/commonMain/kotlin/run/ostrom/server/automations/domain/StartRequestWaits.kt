// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * A session's request to start another, asked of its owner.
 *
 * @property orgId The organization.
 * @property memberId The owner, who is asked, and whose session asks.
 * @property sessionId The asking session, where the wait is open and woken.
 * @property question What will be started, the fields the owner may edit and the actions.
 * @property key The request's `Idempotency-Key`: a retry opens one wait.
 */
data class StartRequestWait(
    val orgId: Uuid,
    val memberId: String,
    val sessionId: String,
    val question: WaitSpec,
    val key: String,
)

/**
 * The waits of the sessions started by a session (`runners.cloud.startrequests.v1`, TeamCode's start requests): an
 * ordinary wait of the asking session, asked of its owner, counted in the session's open waits, whose answer the
 * runners module acts on ([WaitAnswerReaction]). The automations module binds it; the runners module's start requests
 * use it.
 */
fun interface StartRequestWaits {
    /**
     * Opens the owner's wait.
     *
     * @param request The request.
     * @return The wait, and whether it is the one an earlier request with the same key opened.
     * @throws InvalidWaitException When the question is malformed.
     * @throws WaitLimitException When the asking session holds as many open waits as it may.
     */
    suspend fun open(request: StartRequestWait): AskedWait
}

/**
 * [StartRequestWaits] on the waits' repository, as an agent's question ([AskWaitUseCaseImpl]): the same checks of the
 * question, the same limit of open waits per session, the key kept as `session-start:<key>`.
 *
 * @param repository Where waits are stored.
 * @param events Told of each wait opened.
 * @param clock The time.
 */
class StartRequestWaitsImpl(
    private val repository: WaitsRepository,
    private val events: WaitEvents,
    private val clock: Clock,
) : StartRequestWaits {
    override suspend fun open(request: StartRequestWait): AskedWait {
        val key = "session-start:${request.key}"
        val wait = Wait(
            id = Uuid.random(),
            orgId = request.orgId,
            kind = AskWaitUseCaseImpl.HUMAN_REQUEST,
            status = WaitStatus.OPEN,
            sessionId = request.sessionId,
            runId = null,
            assignee = request.memberId,
            createdBy = request.memberId,
            question = WaitRules.question(request.question),
            answer = null,
            createdAt = clock.now(),
            resolvedAt = null,
            idempotencyKey = key,
        )
        val limit = AskWaitUseCaseImpl.MAX_OPEN
        return when (repository.createWithinLimit(wait, limit, listOf(request.sessionId))) {
            CreateOutcome.CREATED -> AskedWait(wait, replayed = false).also { events.created(wait) }
            CreateOutcome.AT_LIMIT -> throw WaitLimitException(limit)
            // A retry of the same request: the wait it opened.
            CreateOutcome.DUPLICATE -> {
                val earlier = repository.findByIdempotencyKey(request.orgId, request.memberId, key)
                AskedWait(earlier ?: throw WaitKeyConflictException(), replayed = true)
            }
        }
    }
}
