// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.fakes

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.runners.domain.AgentKind
import run.ostrom.server.runners.domain.CloudPlan
import run.ostrom.server.runners.domain.CloudPlanProvider
import run.ostrom.server.runners.domain.CloudSession
import run.ostrom.server.runners.domain.CloudSessionRetainedLimitException
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.CreateKey
import run.ostrom.server.runners.domain.KeyedCreateOutcome
import run.ostrom.server.runners.domain.DesiredState
import run.ostrom.server.runners.domain.DirectoryRow
import run.ostrom.server.runners.domain.HostedRow
import run.ostrom.server.runners.domain.GitHubAccessMode
import run.ostrom.server.runners.domain.ExecutionSpec
import run.ostrom.server.runners.domain.ExecutionStatus
import run.ostrom.server.runners.domain.ResumeOutcome
import run.ostrom.server.runners.domain.RunnerTokens
import run.ostrom.server.runners.domain.RuntimeDriver
import run.ostrom.server.runners.domain.RuntimeUnreachableException
import run.ostrom.server.runners.domain.SessionLimits
import run.ostrom.server.runners.domain.SessionRef
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.domain.SessionStateMachine
import run.ostrom.server.runners.domain.StartOutcome
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A clock the test moves by hand. */
class SettableClock(var now: Instant = Instant.parse("2026-10-30T10:00:00Z")) : Clock {
    override fun now(): Instant = now
}

/** The organization and member most tests act for. */
val ORG_A: Uuid = Uuid.parse("00000000-0000-0000-0000-00000000000a")
val ORG_B: Uuid = Uuid.parse("00000000-0000-0000-0000-00000000000b")

/** A session in a given state, for reconciler and heartbeat tests. */
@Suppress("LongParameterList") // Every field a test may set, each with a default.
fun session(
    state: SessionState = SessionState.CREATING,
    desired: DesiredState = DesiredState.RUNNING,
    orgId: Uuid = ORG_A,
    ownerId: String = "alice",
    createdAt: Instant = Instant.parse("2026-10-30T10:00:00Z"),
    limits: SessionLimits = CloudPlan.FREE.sessionLimits(),
) = CloudSession(
    id = Uuid.random(),
    orgId = orgId,
    ownerId = ownerId,
    name = "task",
    agent = AgentKind.CLAUDE,
    repository = null,
    state = state,
    desiredState = desired,
    phase = null,
    epoch = 0,
    generation = 0,
    failure = null,
    limits = limits,
    createdAt = createdAt,
    updatedAt = createdAt,
)

/** Plans fixed by the test. */
class FixedPlans(var plan: CloudPlan = CloudPlan.FREE) : CloudPlanProvider {
    override suspend fun planFor(orgId: Uuid): CloudPlan = plan
}

/** Predictable tokens: `token-1`, `token-2`…, hashed as `hash(<token>)`. */
class FakeRunnerTokens : RunnerTokens {
    private var count = 0
    val minted = mutableListOf<String>()

    override fun mint(): String = "token-${++count}".also { minted += it }

    override fun hash(token: String): String = "hash($token)"
}

/** A runtime that records calls and answers what the test sets. */
class FakeRuntimeDriver : RuntimeDriver {
    override var relocates = false
    val calls = mutableListOf<String>()
    val started = mutableListOf<ExecutionSpec>()
    var status: ExecutionStatus = ExecutionStatus.PENDING
    var workspaceDeleted = true
    var failStart: Exception? = null
    var holder: Uuid? = null

    /** Whether every operation finds the cluster unreachable. */
    var unreachable = false

    /** What [reachable] answers; whether operations reach the cluster when null. */
    var probe: Boolean? = null

    private fun reach() {
        if (unreachable) throw RuntimeUnreachableException("gone")
    }

    override suspend fun ensureWorkspace(session: CloudSession) {
        calls += "ensureWorkspace"
        reach()
    }

    override suspend fun startExecution(spec: ExecutionSpec) {
        calls += "start:${spec.epoch}"
        reach()
        failStart?.let { throw it }
        started += spec
    }

    override suspend fun executionStatus(session: CloudSession): ExecutionStatus {
        calls += "status"
        reach()
        return status
    }

    override suspend fun stopExecutions(session: CloudSession) {
        calls += "stop"
        reach()
    }

    override suspend fun deleteWorkspace(session: CloudSession): Boolean {
        calls += "deleteWorkspace"
        reach()
        return workspaceDeleted
    }

    override suspend fun reachable(session: CloudSession): Boolean {
        calls += "reachable"
        return probe ?: !unreachable
    }

    override suspend fun holder(session: CloudSession): Uuid? = holder
}

/**
 * Sessions in memory, with the same rules as PostgreSQL: compare-and-set on the generation, monotonic activity,
 * the running cap.
 */
@Suppress("ReturnCount") // The fake mirrors the SQL guards one early return at a time.
class InMemoryCloudSessionsRepository : CloudSessionsRepository {
    val sessions = linkedMapOf<Uuid, CloudSession>()
    val next = mutableMapOf<Uuid, Instant?>()
    val usage = mutableMapOf<Pair<Uuid, String>, Long>()
    val released = mutableListOf<Pair<Uuid, Instant?>>()

    /** Makes the next compare-and-set lose its race, as if another writer came first. */
    var loseNextRaces = 0

    fun put(session: CloudSession) {
        sessions[session.id] = session
    }

    /** The audit entries written with the writes, as the database's transaction does. */
    val journal = mutableListOf<OrgAuditRecord>()

    override suspend fun createWithinCap(
        session: CloudSession,
        maxRunning: Int,
        journal: OrgAuditRecord?,
        maxRetained: Int,
    ): Boolean {
        if (holding(session.orgId, null) >= maxRunning) return false
        val capped = session.kind == SessionKind.CLOUD && session.automationId == null
        if (capped && retained(session.orgId, session.ownerId) >= maxRetained) {
            throw CloudSessionRetainedLimitException()
        }
        // The unique index of a launch's local session, as the database's.
        val launch = session.launchId
        check(launch == null || sessions.values.none { it.orgId == session.orgId && it.launchId == launch }) {
            "duplicate key value violates unique constraint \"runners_sessions_launch\""
        }
        // The labels go to their own table, as the database's: the session's reads leave them out.
        sessions[session.id] = session.copy(labels = emptyMap())
        if (session.labels.isNotEmpty()) labelled[session.id] = session.labels
        next[session.id] = session.createdAt
        journal?.let(this.journal::add)
        return true
    }

    /** The labels of each session created with some, as `runners_session_labels` holds them. */
    val labelled = mutableMapOf<Uuid, Map<String, String>>()

    override suspend fun labels(orgId: Uuid, ids: Collection<Uuid>): Map<Uuid, Map<String, String>> =
        ids.filter { sessions[it]?.orgId == orgId }.mapNotNull { id -> labelled[id]?.let { id to it } }.toMap()

    /** The idempotency records, by organization, member and key. */
    val createKeys = mutableMapOf<Triple<Uuid, String, String>, Pair<CreateKey, Uuid>>()

    override suspend fun createKeyed(
        session: CloudSession,
        maxRunning: Int,
        key: CreateKey,
        journal: OrgAuditRecord?,
        maxRetained: Int,
    ): KeyedCreateOutcome {
        val scope = Triple(session.orgId, key.memberId ?: session.ownerId, key.key)
        val existing = createKeys[scope]
        if (existing != null && existing.first.expiresAt > session.createdAt) {
            if (existing.first.requestDigest != key.requestDigest) return KeyedCreateOutcome.Conflict
            return sessions[existing.second]?.let { KeyedCreateOutcome.Replayed(it) } ?: KeyedCreateOutcome.Conflict
        }
        if (!createWithinCap(session, maxRunning, journal, maxRetained)) return KeyedCreateOutcome.AtCap
        createKeys[scope] = key to session.id
        return KeyedCreateOutcome.Created
    }

    override suspend fun purgeExpiredCreateKeys(): Long = 0

    override suspend fun get(orgId: Uuid, id: Uuid): CloudSession? = sessions[id]?.takeIf { it.orgId == orgId }

    override suspend fun getById(id: Uuid): CloudSession? = sessions[id]

    override suspend fun list(
        orgId: Uuid,
        ownerId: String,
        before: Uuid?,
        limit: Int,
        kinds: Set<SessionKind>,
        states: Set<SessionState>,
        labels: Map<String, String>,
    ): List<CloudSession> {
        val all = sessions.values
            .filter { it.orgId == orgId && it.ownerId == ownerId && it.kind in kinds }
            .filter { states.isEmpty() || it.state in states }
            .filter { session -> labels.all { (key, value) -> labelled[session.id]?.get(key) == value } }
            .sortedWith(compareByDescending<CloudSession> { it.createdAt }.thenByDescending { it.id.toString() })
        // None after a session it does not hold, as the database.
        val start = before?.let { cursor -> all.indexOfFirst { it.id == cursor } + 1 } ?: 0
        return if (before != null && start == 0) emptyList() else all.drop(start).take(limit)
    }

    override suspend fun executions(orgId: Uuid, ownerId: String, limit: Int): List<CloudSession> =
        list(orgId, ownerId, null, Int.MAX_VALUE, SessionKind.entries.toSet(), emptySet())
            .filter { it.state.holdsExecution }.take(limit)

    override suspend fun setDesiredState(
        orgId: Uuid,
        id: Uuid,
        desiredState: DesiredState,
        now: Instant,
        journal: OrgAuditRecord?,
    ): CloudSession? {
        val current = get(orgId, id) ?: return null
        if (current.state.isFinal) return current
        val updated = current.copy(desiredState = desiredState, generation = current.generation + 1, updatedAt = now)
        sessions[id] = updated
        next[id] = now
        journal?.let(this.journal::add)
        return updated
    }

    override suspend fun setGitHubAccess(
        orgId: Uuid,
        id: Uuid,
        access: GitHubAccessMode,
        now: Instant,
    ): CloudSession? {
        val current = get(orgId, id)?.takeUnless { it.state.isFinal } ?: return null
        if (access == GitHubAccessMode.NONE && current.state != SessionState.PAUSED) return null
        val updated = current.copy(githubAccess = access, generation = current.generation + 1, updatedAt = now)
        sessions[id] = updated
        return updated
    }

    override suspend fun resumeWithinCap(
        orgId: Uuid,
        id: Uuid,
        maxRunning: Int,
        now: Instant,
        journal: OrgAuditRecord?,
    ): ResumeOutcome {
        val current = get(orgId, id) ?: return ResumeOutcome.NotFound
        val capped = current.kind == SessionKind.CLOUD && !current.state.holdsExecution
        if (capped && holding(orgId, id) >= maxRunning) return ResumeOutcome.AtCap
        if (current.state.isFinal || current.desiredState == DesiredState.TERMINATED) return ResumeOutcome.NotFound
        // As the SQL: a session moving to another owner is not resumed.
        if (current.transferId != null || current.state == SessionState.TRANSFERRING) return ResumeOutcome.NotFound
        val updated = current.copy(
            desiredState = DesiredState.RUNNING,
            generation = current.generation + 1,
            updatedAt = now,
        )
        sessions[id] = updated
        next[id] = now
        journal?.let(this.journal::add)
        return ResumeOutcome.Resumed(updated)
    }

    override suspend fun reopen(orgId: Uuid, id: Uuid, now: Instant, journal: OrgAuditRecord?): CloudSession? {
        // As the SQL: only a remote session its device refused.
        val current = get(orgId, id)?.takeIf(SessionStateMachine::reopenable) ?: return null
        val updated = current.copy(
            state = SessionState.PAUSED,
            desiredState = DesiredState.RUNNING,
            phase = null,
            failure = null,
            terminatedAt = null,
            terminatedReason = null,
            expiresAt = null,
            pausedAt = now,
            pausingSince = null,
            generation = current.generation + 1,
            updatedAt = now,
        )
        sessions[id] = updated
        next[id] = now
        journal?.let(this.journal::add)
        return updated
    }

    override suspend fun startWithinCap(
        current: CloudSession,
        next: CloudSession,
        memberRunning: Int,
        nextReconcileAt: Instant?,
    ): StartOutcome {
        val capped = memberRunning != Int.MAX_VALUE && current.automationId == null
        if (capped && waitsForCapacity(current, current.capacityWaitingSince ?: next.updatedAt, memberRunning)) {
            return StartOutcome.WaitingCapacity
        }
        return compareAndSet(next, nextReconcileAt)?.let { StartOutcome.Started(it) } ?: StartOutcome.Conflict
    }

    /** The SQL's count of the owner's executions, and its FIFO among the owner's waiting starts. */
    private fun waitsForCapacity(current: CloudSession, since: Instant, memberRunning: Int): Boolean {
        val mine = sessions.values.filter {
            it.orgId == current.orgId && it.ownerId == current.ownerId && it.id != current.id &&
                it.kind == SessionKind.CLOUD && it.automationId == null
        }
        val running = mine.count {
            it.state == SessionState.RUNNING || it.state == SessionState.PAUSING ||
                (it.state.starting && it.executionStartedAt != null)
        }
        val ahead = mine.any {
            val at = it.capacityWaitingSince
            at != null && it.state.starting && it.desiredState == DesiredState.RUNNING &&
                (at < since || (at == since && it.id < current.id))
        }
        return running >= memberRunning || ahead
    }

    private val SessionState.starting: Boolean
        get() = this == SessionState.CREATING || this == SessionState.RESUMING

    override suspend fun compareAndSet(session: CloudSession, nextReconcileAt: Instant?): CloudSession? {
        val current = sessions[session.id] ?: return null
        if (loseNextRaces > 0) {
            loseNextRaces--
            sessions[session.id] = current.copy(generation = current.generation + 1)
            return null
        }
        if (current.generation != session.generation) return null
        val activity = listOfNotNull(current.lastActivityAt, session.lastActivityAt).maxOrNull()
        val stored = session.copy(generation = session.generation + 1, lastActivityAt = activity)
        sessions[session.id] = stored
        if (nextReconcileAt != null) next[session.id] = listOfNotNull(next[session.id], nextReconcileAt).min()
        return stored
    }

    override suspend fun touchActivity(id: Uuid, at: Instant) {
        val current = sessions[id] ?: return
        sessions[id] = current.copy(lastActivityAt = listOfNotNull(current.lastActivityAt, at).max())
    }

    override suspend fun findByRunnerTokenHash(tokenHash: String): CloudSession? =
        sessions.values.firstOrNull { it.runnerTokenHash == tokenHash }

    override suspend fun hostedOn(deviceId: Uuid, live: Boolean): List<SessionRef> =
        sessions.values.filter { it.host?.deviceId == deviceId && !(live && it.state.isFinal) }
            .map { SessionRef(it.orgId, it.id) }

    override suspend fun findLocal(orgId: Uuid, launchId: String): CloudSession? =
        sessions.values.firstOrNull { it.orgId == orgId && it.launchId == launchId }

    override suspend fun directory(
        orgId: Uuid,
        ownerId: String?,
        before: Uuid?,
        limit: Int,
        states: List<SessionState>,
    ): List<DirectoryRow> {
        val cursor = before?.let { id -> sessions[id]?.takeIf { it.orgId == orgId } }
        if (before != null && cursor == null) return emptyList()
        val order = compareByDescending<CloudSession> { it.createdAt }.thenByDescending { it.id.toString() }
        return sessions.values
            .filter { it.orgId == orgId && (ownerId == null || it.ownerId == ownerId) && it.state in states }
            .filter { cursor == null || order.compare(it, cursor) > 0 }
            .sortedWith(order)
            .take(limit)
            .map { DirectoryRow(it.id, it.name, it.ownerId, it.createdAt) }
    }

    override suspend fun hostedCounts(
        orgId: Uuid,
        deviceIds: Collection<Uuid>,
        states: List<SessionState>,
    ): List<HostedRow> = sessions.values
        .filter { it.orgId == orgId && it.host?.deviceId in deviceIds && it.state in states }
        .groupBy { it.host?.deviceId to it.state }
        .map { (key, rows) -> HostedRow(key.first, key.second, rows.size) }

    override suspend fun daemonOrders(orgId: Uuid, deviceId: Uuid, limit: Int): List<CloudSession> = sessions.values
        .filter {
            it.orgId == orgId && it.host?.deviceId == deviceId && it.host.folderId != null &&
                it.phase == RemoteSessionRules.WAITING_HOST && it.desiredState == DesiredState.RUNNING
        }
        .sortedBy { it.updatedAt }
        .take(limit)

    override suspend fun endOnRemovedDevice(ref: SessionRef, deviceId: Uuid, now: Instant): Boolean {
        val current = get(ref.orgId, ref.id)?.takeIf { it.host?.deviceId == deviceId } ?: return false
        val live = !current.state.isFinal && current.desiredState != DesiredState.TERMINATED
        val ended = if (live) {
            current.copy(desiredState = DesiredState.TERMINATED, terminatedReason = RemoteSessionRules.DEVICE_REMOVED)
        } else {
            current
        }
        sessions[ref.id] = ended.copy(host = current.host?.copy(deviceId = null), generation = current.generation + 1)
        if (live) next[ref.id] = now
        return live
    }

    override suspend fun claimDue(owner: String, now: Instant, leaseUntil: Instant, limit: Int): List<CloudSession> =
        sessions.values.filter { s -> next[s.id]?.let { it <= now } == true }.take(limit)

    // By id as PostgreSQL orders UUIDs: their lowercase text sorts the same.
    override suspend fun withoutProfile(after: Uuid?, limit: Int): List<SessionRef> = sessions.values
        .filter { it.profile == null && it.state != SessionState.TERMINATED }
        .sortedBy { it.id.toString() }
        .filter { after == null || it.id.toString() > after.toString() }
        .take(limit)
        .map { SessionRef(it.orgId, it.id) }

    override suspend fun release(id: Uuid, owner: String, nextReconcileAt: Instant?) {
        released += id to nextReconcileAt
        next[id] = nextReconcileAt
    }

    override suspend fun usageSeconds(orgId: Uuid, month: String): Long = usage[orgId to month] ?: 0

    override suspend fun addUsage(orgId: Uuid, month: String, seconds: Long) {
        usage[orgId to month] = usageSeconds(orgId, month) + seconds
    }

    /** The cloud sessions [ownerId] keeps, as the SQL's retained count: neither terminated nor failed. */
    fun retained(orgId: Uuid, ownerId: String): Int =
        sessions.values.count {
            it.orgId == orgId && it.ownerId == ownerId && !it.state.isFinal && it.kind == SessionKind.CLOUD &&
                it.automationId == null
        }

    private fun holding(orgId: Uuid, except: Uuid?): Int =
        sessions.values.count {
            it.orgId == orgId && it.id != except && it.state.holdsExecution && it.kind == SessionKind.CLOUD
        }
}
