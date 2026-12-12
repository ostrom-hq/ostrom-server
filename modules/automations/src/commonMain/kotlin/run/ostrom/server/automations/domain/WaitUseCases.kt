// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

import run.ostrom.server.kernel.audit.DiscardingOrgAuditTrail
import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.audit.auditDetails
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.Pages
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A question to ask.
 *
 * @property question The question.
 * @property sessionId The session that waits, if any.
 * @property runId The workflow run that waits, if any.
 * @property assignee The member asked, by id or username (an id wins over a username that spells it); the caller when
 *   null.
 * @property kind `human_request`, or `timed` for a wait that resolves by itself.
 * @property resolver `human` (by default), `time` or `event`: a wait for a time or an event, asked by an agent in its
 *   session only.
 * @property schedule When a wait for a time or an event resolves.
 */
data class AskWait(
    val question: WaitSpec,
    val sessionId: String? = null,
    val runId: String? = null,
    val assignee: String? = null,
    val kind: String? = null,
    val resolver: String? = null,
    val schedule: WaitSchedule = WaitSchedule(),
)

/**
 * The wait asked.
 *
 * @property wait The wait.
 * @property replayed Whether it was asked before with the same idempotency key, and is returned unchanged.
 * @property secret For a new wait for an event, its secret (`wev_…`): shown in this answer only, never stored.
 */
data class AskedWait(val wait: Wait, val replayed: Boolean, val secret: String? = null)

/** Asking a person. */
interface AskWaitUseCase {
    /**
     * Asks [request]; with an [idempotencyKey] already used by the caller, returns the first wait.
     *
     * @throws InvalidWaitException When the question, its session or the key is malformed.
     * @throws InvalidAssigneeException When the assignee is not an active member.
     * @throws WaitSessionNotFoundException When a member names a session the organization does not have.
     * @throws WaitSessionOwnerOnlyException When a member names a session someone else runs.
     * @throws SessionNotRunningException When the session ended.
     * @throws WaitLimitException When too many waits are open for the session or the caller.
     * @throws WaitForbiddenException When anyone but an agent in its session asks a wait for a time or an event.
     * @throws SecretUnsupportedSessionException When a secret field is asked outside a cloud session.
     * @throws SecretUnsupportedAgentException When a secret field is asked in a session whose agent is not Claude Code.
     */
    suspend fun ask(caller: WaitCaller, request: AskWait, idempotencyKey: String?): AskedWait
}

/**
 * [AskWaitUseCase]. Anyone may be asked who is an active member of the organization, an agent's person or a colleague
 * (a product question goes to the product owner while the session stays with the developer). A member asks in a
 * session only when it is theirs and running; an agent token asks in its launch's open segment, which the server
 * found. A wait for a time or an event (`wait_for`) is an agent's, in its session, of its person: it asks nobody.
 *
 * @param repository Where waits are stored.
 * @param members Who the members are.
 * @param events Told of the new wait.
 * @param clock The time.
 * @param sessions Whose the sessions are.
 * @param secrets The secrets of the event addresses.
 * @param secretSessions Which agent a cloud session runs, for the secret fields.
 */
@Suppress("LongParameterList") // One port per collaborator, wired by name in the composition root.
class AskWaitUseCaseImpl(
    private val repository: WaitsRepository,
    private val members: MemberDirectory,
    private val events: WaitEvents,
    private val clock: Clock,
    private val sessions: WaitSessions,
    private val secrets: WaitEventSecrets,
    private val secretSessions: WaitSecretSessions = NoSecretSessions,
) : AskWaitUseCase {
    override suspend fun ask(caller: WaitCaller, request: AskWait, idempotencyKey: String?): AskedWait {
        requireWait(idempotencyKey == null || KEY.matches(idempotencyKey)) {
            "Idempotency-Key is 1 to 200 visible characters."
        }
        val resolver = TimedWaitRules.resolver(request.resolver)
        // Its address is shown once, its secret kept as a hash: a replay could not show it again.
        requireWait(idempotencyKey == null || resolver != WaitResolver.EVENT) {
            "A wait for an event takes no Idempotency-Key: its address is shown once."
        }
        earlier(caller, idempotencyKey)?.let { return AskedWait(it, replayed = true) }
        val secret = secrets.mint().takeIf { resolver == WaitResolver.EVENT }
        val wait = if (resolver == WaitResolver.HUMAN) {
            requireWait(request.schedule.empty) {
                "at, after, source, timeoutSeconds and resumeMessage belong to waits for a time or an event: set " +
                    "resolver to time or event."
            }
            newWait(caller, request, idempotencyKey)
        } else {
            timedWait(caller, request, resolver, secret?.let { secrets.hash(it) }, idempotencyKey)
        }
        val limit = if (wait.sessionId == null) MAX_OPEN_ALONE else MAX_OPEN
        return when (repository.createWithinLimit(wait, limit, caller.segments.orEmpty())) {
            CreateOutcome.CREATED -> AskedWait(wait, replayed = false, secret).also { events.created(wait) }
            CreateOutcome.AT_LIMIT -> throw WaitLimitException(limit)
            CreateOutcome.DUPLICATE -> AskedWait(
                earlier(caller, idempotencyKey) ?: throw WaitKeyConflictException(),
                replayed = true,
            )
        }
    }

    private suspend fun earlier(caller: WaitCaller, key: String?): Wait? =
        key?.let { repository.findByIdempotencyKey(caller.orgId, caller.memberId, it) }

    private suspend fun newWait(caller: WaitCaller, request: AskWait, key: String?): Wait {
        requireWait(request.kind == null || request.kind == HUMAN_REQUEST) { "kind is $HUMAN_REQUEST." }
        val reference = WaitRules.REFERENCE
        requireWait(request.sessionId == null || reference.matches(request.sessionId)) { "sessionId is malformed." }
        requireWait(request.runId == null || reference.matches(request.runId)) { "runId is malformed." }
        val assignee = assigneeOf(caller, request.assignee)
        // An agent token's session is the open segment the server found; a member's is checked here.
        if (request.sessionId != null && !caller.agent) {
            val session = sessions.owned(caller, request.sessionId) { WaitSessionOwnerOnlyException() }
            if (!session.open) throw SessionNotRunningException()
        }
        // A secret is asked in a session and never by a workflow run: it has to reach an agent.
        val secretsAllowed = request.sessionId != null && request.runId == null
        val question = WaitRules.question(request.question, secretsAllowed)
        if (request.sessionId != null && question.fields.any { it.type == WaitFieldType.SECRET }) {
            requireSecretSession(caller, request.sessionId)
        }
        val now = now()
        return Wait(
            id = Uuid.random(),
            orgId = caller.orgId,
            kind = HUMAN_REQUEST,
            status = WaitStatus.OPEN,
            sessionId = request.sessionId,
            runId = request.runId,
            assignee = assignee,
            createdBy = caller.memberId,
            question = question,
            answer = null,
            createdAt = now,
            resolvedAt = null,
            idempotencyKey = key,
        )
    }

    /**
     * A secret reaches the agent through the per-command environment of Claude Code in a cloud session only: another
     * agent reads its environment once, when its process starts, so a value given later could not reach it, and one
     * given earlier could neither be withdrawn nor expire.
     */
    private suspend fun requireSecretSession(caller: WaitCaller, sessionId: String) {
        val agent = secretSessions.agentOf(caller.orgId, sessionId) ?: throw SecretUnsupportedSessionException()
        if (agent !in WaitRules.SECRET_AGENTS) throw SecretUnsupportedAgentException(agent)
    }

    /**
     * A wait for a time or an event: an agent's, in its session, of its person (TeamCode's `docs/waits.md`, « Waits
     * that resolve by themselves »).
     */
    private fun timedWait(
        caller: WaitCaller,
        request: AskWait,
        resolver: WaitResolver,
        secretHash: String?,
        key: String?,
    ): Wait {
        val session = caller.session
        if (!caller.agent || session == null) {
            throw WaitForbiddenException("Only an agent asks a wait for a time or an event, in its session (wait_for).")
        }
        requireWait(request.kind == null || request.kind == TimedWaitRules.TIMED) { "kind is ${TimedWaitRules.TIMED}." }
        requireWait(request.assignee == null || request.assignee == caller.memberId) {
            "A wait for a time or an event asks nobody: leave the assignee out."
        }
        val now = now()
        val timer = TimedWaitRules.timer(resolver, request.question, request.schedule, now, secretHash)
        return Wait(
            id = Uuid.random(),
            orgId = caller.orgId,
            kind = TimedWaitRules.TIMED,
            status = WaitStatus.OPEN,
            sessionId = session,
            runId = null,
            assignee = caller.memberId,
            createdBy = caller.memberId,
            question = WaitRules.question(request.question).copy(actions = emptyList()),
            answer = null,
            createdAt = now,
            resolvedAt = null,
            idempotencyKey = key,
            timer = timer,
        )
    }

    /** To the millisecond, as stored: the wait returned now equals the one read back later. */
    private fun now(): Instant = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())

    /** The member [reference] names: an id first, then a username. */
    private suspend fun assigneeOf(caller: WaitCaller, reference: String?): String = when {
        reference == null || reference == caller.memberId -> caller.memberId
        reference.length > MAX_REFERENCE -> throw InvalidAssigneeException()
        members.isActiveMember(caller.orgId, reference) -> reference
        else -> sessions.memberNamed(caller.orgId, reference) ?: throw InvalidAssigneeException()
    }

    /** The limits of a question, shared with the waits of start requests ([StartRequestWaitsImpl]). */
    internal companion object {
        const val MAX_REFERENCE = 64
        const val HUMAN_REQUEST = "human_request"
        const val MAX_OPEN = 20
        const val MAX_OPEN_ALONE = 100
        private val KEY = Regex("[\\x21-\\x7e]{1,200}")
    }
}

/**
 * What a listing asks for.
 *
 * @property mine Only the waits asked of the caller.
 * @property assignee `all`, or a member, for an administrator; the caller's own otherwise.
 * @property status `open` (the default), `resolved`, `cancelled` or `all`.
 * @property sessionId Only this session's.
 * @property runId Only this run's.
 * @property before The last wait of the previous page.
 * @property limit The page size, 1 to 100 (50).
 * @property sessionIds Only those of one of these sessions.
 * @property resolver `human` (the default: what "Waiting for you" shows), `time`, `event` or `all`.
 */
data class WaitQuery(
    val mine: Boolean = false,
    val assignee: String? = null,
    val status: String? = null,
    val sessionId: String? = null,
    val runId: String? = null,
    val before: Uuid? = null,
    val limit: Int? = null,
    val sessionIds: List<String>? = null,
    val resolver: String? = null,
)

/**
 * A page of waits.
 *
 * @property items The waits, newest first.
 * @property next The cursor of the next page, if any.
 */
data class WaitPage(val items: List<Wait>, val next: Uuid?)

/** Reading waits. */
interface ReadWaitsUseCase {
    /**
     * A wait the caller may read: its assignee, its asker or an administrator; for an agent token, only a wait its
     * person asked.
     *
     * @throws WaitNotFoundException Otherwise.
     */
    suspend fun get(caller: WaitCaller, id: Uuid): Wait

    /**
     * The waits a query names; for an agent token, the waits its person asked, whatever `mine` and `assignee` say.
     *
     * @throws InvalidWaitException When the query is malformed.
     * @throws WaitForbiddenException When a member who is no administrator lists someone else's.
     * @throws WaitSessionNotFoundException When a member names a session that is not theirs.
     */
    suspend fun list(caller: WaitCaller, query: WaitQuery): WaitPage
}

/**
 * [ReadWaitsUseCase]. The waits of one session (`sessionId`) are listed for the person who runs it only, an
 * administrator included: anyone else is told it does not exist (an administrator still lists every wait by assignee).
 *
 * @param repository Where waits are stored.
 * @param sessions Whose the sessions are.
 */
class ReadWaitsUseCaseImpl(
    private val repository: WaitsRepository,
    private val sessions: WaitSessions,
) : ReadWaitsUseCase {
    override suspend fun get(caller: WaitCaller, id: Uuid): Wait = visibleWait(repository, caller, id)

    override suspend fun list(caller: WaitCaller, query: WaitQuery): WaitPage {
        val limit = query.limit ?: DEFAULT_LIMIT
        requireWait(limit in 1..MAX_LIMIT) { "limit is 1 to $MAX_LIMIT." }
        val wire = query.status ?: WaitStatus.OPEN.wire
        val status = if (wire == ALL) {
            null
        } else {
            WaitStatus.entries.firstOrNull { it.wire == wire }
                ?: throw InvalidWaitException("status is open, resolved, cancelled or all.")
        }
        if (query.sessionId != null && !caller.agent) {
            sessions.owned(caller, query.sessionId) { WaitSessionNotFoundException() }
        }
        // A wait for a time, an event or another session's reply waits for nobody: listed only when asked for.
        val resolver = when (query.resolver) {
            null -> WaitResolver.HUMAN
            ALL -> null
            else -> WaitResolver.entries.firstOrNull { it.wire == query.resolver }
                ?: throw InvalidWaitException("resolver is human, time, event, session or all.")
        }
        val filter = scope(caller, query).copy(
            status = status,
            sessionId = query.sessionId,
            sessionIds = query.sessionIds,
            runId = query.runId,
            resolver = resolver,
        )
        // A `before` that names no wait of the organization (forged, or another's) is a 400, not an empty page.
        val items = Pages.checked("before", query.before, repository.list(filter, query.before, limit + 1)) {
            repository.get(filter.orgId, it) != null
        }
        return WaitPage(items.take(limit), if (items.size > limit) items[limit - 1].id else null)
    }

    private fun scope(caller: WaitCaller, query: WaitQuery): WaitFilter {
        val others = query.assignee != null && query.assignee != caller.memberId && !query.mine
        if (others && !caller.admin) throw WaitForbiddenException("Only an administrator lists someone else's waits.")
        return when {
            caller.agent -> WaitFilter(caller.orgId, createdBy = caller.memberId)
            query.mine -> WaitFilter(caller.orgId, assignee = caller.memberId)
            query.assignee == null -> WaitFilter(caller.orgId, involving = caller.memberId)
            query.assignee == ALL -> WaitFilter(caller.orgId)
            else -> WaitFilter(caller.orgId, assignee = query.assignee)
        }
    }

    private companion object {
        const val ALL = "all"
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 100
    }
}

/** Answering and cancelling waits. */
interface AnswerWaitUseCase {
    /**
     * Answers a wait. The first answer wins; the same member sending the same answer again gets the wait back.
     *
     * @throws WaitNotFoundException When the caller may not read it.
     * @throws WaitForbiddenException When the caller is an agent token (an agent never answers), or is not its
     *   assignee nor an administrator who signed in.
     * @throws WaitClosedException When another answer won, or it was cancelled.
     * @throws InvalidWaitAnswerException When the answer does not fit the question.
     * @throws WaitResolvesByItselfException When it waits for a time or an event.
     * @throws SecretsUnavailableException When it holds a secret and the server has no key to seal it with.
     */
    suspend fun answer(caller: WaitCaller, id: Uuid, action: String, values: Map<String, JsonElement>): Wait

    /**
     * Cancels an open wait.
     *
     * @throws WaitNotFoundException When the caller may not read it.
     * @throws WaitForbiddenException When the caller is not its asker, its assignee nor an administrator.
     * @throws WaitClosedException When it is not open any more.
     */
    suspend fun cancel(caller: WaitCaller, id: Uuid): Wait
}

/**
 * [AnswerWaitUseCase].
 *
 * @param repository Where waits are stored.
 * @param events Told of the answer or the cancellation.
 * @param clock The time.
 * @param audit The organization's audit log: that a secret was provided is written to it, never its value.
 * @param reaction What the server does with the answers of the waits it made, before their session is woken; none
 *   without the module that binds it.
 */
class AnswerWaitUseCaseImpl(
    private val repository: WaitsRepository,
    private val events: WaitEvents,
    private val clock: Clock,
    private val audit: OrgAuditTrail = DiscardingOrgAuditTrail(),
    private val reaction: WaitAnswerReaction? = null,
) : AnswerWaitUseCase {
    override suspend fun answer(
        caller: WaitCaller,
        id: Uuid,
        action: String,
        values: Map<String, JsonElement>,
    ): Wait {
        if (caller.agent) throw WaitForbiddenException("An agent never answers a wait: its person does.")
        val wait = visibleWait(repository, caller, id)
        if (wait.resolver != WaitResolver.HUMAN) throw WaitResolvesByItselfException()
        if (wait.assignee != caller.memberId && !caller.actsAsAdmin) {
            throw WaitForbiddenException("Only the member asked answers this wait.")
        }
        val open = wait.status == WaitStatus.OPEN
        val resolved = if (open) record(caller, wait, action, values) else null
        if (resolved != null) return resolved
        val replayed = replayed(if (open) visibleWait(repository, caller, id) else wait, caller, action, values)
        // The server stopped before it reacted to this answer: the same answer sent again reacts now.
        val pending = reactionTo(replayed)?.takeIf { replayed.outcome == null }
        return if (pending == null) replayed else react(pending, replayed)
    }

    /** The reaction to this wait's answer, if the server reacts to it. */
    private fun reactionTo(wait: Wait): WaitAnswerReaction? = reaction?.takeIf { it.reacts(wait) }

    /**
     * Runs the reaction to an answer, keeps its line and wakes the session with both. A concurrent retry of the same
     * answer that kept its line first wins: this one returns the wait as it was answered.
     */
    private suspend fun react(reaction: WaitAnswerReaction, wait: Wait): Wait {
        val outcome = reaction.answered(wait).orEmpty()
        val reacted = repository.react(wait.orgId, wait.id, outcome) ?: return wait
        events.resolved(reacted)
        return reacted
    }

    /** Checks and stores an answer; null when another answer won meanwhile. */
    private suspend fun record(
        caller: WaitCaller,
        wait: Wait,
        action: String,
        values: Map<String, JsonElement>,
    ): Wait? {
        WaitRules.answer(wait.question, action, values)
        val answeredAt = clock.now()
        // The values of secret fields leave the answer here: it stores `provided` for them, and the repository seals
        // the values apart.
        val split = WaitSecrets.split(wait.question.fields, values, answeredAt)
        val answer = WaitAnswer(action, split.values, caller.memberId, answeredAt)
        val reacting = reactionTo(wait)
        val resolved = repository.resolve(caller.orgId, wait.id, answer, split.secrets, wake = reacting == null)
            ?: return null
        if (split.secrets.isNotEmpty()) recordSecrets(caller, resolved, split.secrets)
        return if (reacting == null) resolved.also { events.resolved(it) } else react(reacting, resolved)
    }

    /** Only the fact is audited, by field id: never a value. */
    private suspend fun recordSecrets(caller: WaitCaller, wait: Wait, secrets: List<WaitSecret>) {
        audit.record(
            OrgAuditRecord(
                orgId = caller.orgId,
                actor = caller.principal ?: WAITS_ACTOR,
                event = "wait.secret_provided",
                subjectType = "wait",
                subjectId = wait.id.toString(),
                details = auditDetails("fields" to secrets.map { it.fieldId }),
            ),
        )
    }

    override suspend fun cancel(caller: WaitCaller, id: Uuid): Wait {
        val wait = visibleWait(repository, caller, id)
        val allowed = wait.createdBy == caller.memberId || wait.assignee == caller.memberId || caller.actsAsAdmin
        if (!allowed) throw WaitForbiddenException("Only the asker, the member asked or an administrator cancels it.")
        val cancelled = repository.cancel(caller.orgId, id, clock.now()) ?: throw WaitClosedException()
        events.cancelled(cancelled)
        return cancelled
    }

    /** The same member sending the same answer again gets the wait back; anyone else learns it is closed. */
    private fun replayed(wait: Wait, caller: WaitCaller, action: String, values: Map<String, JsonElement>): Wait {
        val answer = wait.answer
        // A secret is compared as the stored answer holds it (`provided`): its value is not kept, and a retry stores
        // nothing.
        val same = answer != null && answer.author == caller.memberId && answer.action == action &&
            answer.values == WaitSecrets.split(wait.question.fields, values, answer.answeredAt).values
        return if (same) wait else throw WaitClosedException()
    }
}

/**
 * A wait the caller may read: its assignee, its asker or an administrator; for an agent token, only a wait its person
 * asked (never one someone else asked of its person). Otherwise not found.
 */
private suspend fun visibleWait(repository: WaitsRepository, caller: WaitCaller, id: Uuid): Wait {
    val wait = repository.get(caller.orgId, id)?.takeIf { it.createdBy == caller.memberId || mayReadAsked(caller, it) }
    return wait ?: throw WaitNotFoundException()
}

/** Whether [caller] reads [wait] as its assignee or an administrator: never an agent token. */
private fun mayReadAsked(caller: WaitCaller, wait: Wait): Boolean =
    !caller.agent && (caller.admin || wait.assignee == caller.memberId)

/** Who writes the audit lines of the waits that no person's request causes: the waits, a service. */
val WAITS_ACTOR: AuthenticatedPrincipal = AuthenticatedPrincipal("waits", PrincipalKind.SERVICE, emptySet())
