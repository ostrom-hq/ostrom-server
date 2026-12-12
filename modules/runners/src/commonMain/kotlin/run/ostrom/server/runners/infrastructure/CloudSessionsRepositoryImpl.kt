// SPDX-License-Identifier: Apache-2.0
@file:Suppress("TooManyFunctions") // The port's statements, one function each, so each has its plan.

package run.ostrom.server.runners.infrastructure

import run.ostrom.server.kernel.audit.DiscardingTransactionalOrgAuditTrail
import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.TransactionalOrgAuditTrail
import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.kernel.database.lockUntilCommit
import run.ostrom.server.kernel.database.rowBefore
import run.ostrom.server.kernel.database.write
import run.ostrom.server.kernel.database.written
import run.ostrom.server.runners.domain.CloudSession
import run.ostrom.server.runners.domain.CloudSessionRetainedLimitException
import run.ostrom.server.runners.domain.CloudSessionWritten
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.CreateKey
import run.ostrom.server.runners.domain.DesiredState
import run.ostrom.server.runners.domain.DirectoryRow
import run.ostrom.server.runners.domain.GitHubAccessMode
import run.ostrom.server.runners.domain.HostedRow
import run.ostrom.server.runners.domain.KeyedCreateOutcome
import run.ostrom.server.runners.domain.NoCloudSessionWritten
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.ResumeOutcome
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionProfile
import run.ostrom.server.runners.domain.SessionRef
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.domain.StartOutcome
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.anyFrom
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.InsertStatement
import org.jetbrains.exposed.v1.core.statements.ReturningStatement
import org.jetbrains.exposed.v1.core.statements.StatementBuilder
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.UpsertStatement
import org.jetbrains.exposed.v1.core.statements.insertValue
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * [CloudSessionsRepository] on PostgreSQL through Exposed (tables of [RunnersMigrations]).
 *
 * Every read and write of a session or of the usage runs confined to the session's organization
 * ([JdbcDatabase.inOrg], S2-01). Only `runners_session_routes` is used across organizations, through the `SECURITY
 * DEFINER` functions of [RunnersMigrations] (version 3): the reconciler claims and releases due sessions there, and the
 * runner channel finds a session by its runner token there, before loading the session in its organization.
 *
 * The running cap is serialized per organization with a transaction-scoped advisory lock, so the count and the
 * write of two concurrent creations or resumes never interleave.
 *
 * Once a write of a session commits ([compareAndSet], [setDesiredState]), [written] is told, so that the inference
 * credentials of an execution that ended are revoked right after it (`runners.cloud.inference.v1`).
 *
 * An API write's audit entry is written in the transaction of the write it tells ([audit]): the write does not happen
 * when its entry cannot be written, and an entry is never kept for a write that did not happen.
 *
 * @param database The JDBC pool.
 * @param written Told of every session written by [compareAndSet] and [setDesiredState], once committed.
 * @param audit Writes an API write's audit entry in its transaction.
 */
class CloudSessionsRepositoryImpl(
    private val database: JdbcDatabase,
    private val written: CloudSessionWritten = NoCloudSessionWritten,
    private val audit: TransactionalOrgAuditTrail = DiscardingTransactionalOrgAuditTrail(),
) : CloudSessionsRepository {
    override suspend fun createWithinCap(
        session: CloudSession,
        maxRunning: Int,
        journal: OrgAuditRecord?,
        maxRetained: Int,
    ): Boolean =
        recording(session.orgId, journal) { record ->
            lockOrg(session.orgId)
            if (countHolding(session.orgId, null) >= maxRunning) return@recording false
            requireRoom(session, maxRetained)
            insertSession(session)
            record()
            true
        }

    override suspend fun createKeyed(
        session: CloudSession,
        maxRunning: Int,
        key: CreateKey,
        journal: OrgAuditRecord?,
        maxRetained: Int,
    ): KeyedCreateOutcome = recording(session.orgId, journal) { record ->
        // Serialized per organization like the cap: one of concurrent requests with a key creates, the others
        // then read its record.
        lockOrg(session.orgId)
        val k = RunnersCreateKeys
        val member = key.memberId ?: session.ownerId
        val existing = k.select(k.requestDigest, k.sessionId, k.expiresAt).where { createKeyOf(session, member, key) }
            .firstOrNull()
        if (existing != null && existing[k.expiresAt] > session.createdAt) {
            if (existing[k.requestDigest] != key.requestDigest) return@recording KeyedCreateOutcome.Conflict
            val replayed = select(existing[k.sessionId])
            return@recording replayed?.let { KeyedCreateOutcome.Replayed(it) } ?: KeyedCreateOutcome.Conflict
        }
        if (existing != null) write { createKeyForgotten(session, member, key) }
        if (countHolding(session.orgId, null) >= maxRunning) return@recording KeyedCreateOutcome.AtCap
        requireRoom(session, maxRetained)
        insertSession(session)
        write { createKeyInsert(session, member, key) }
        record()
        KeyedCreateOutcome.Created
    }

    // The one deletion across organizations, through the function of RunnersMigrations version 19.
    override suspend fun purgeExpiredCreateKeys(): Long = database.query { scalar(purgeCreateKeys()) }

    override suspend fun get(orgId: Uuid, id: Uuid): CloudSession? = database.inOrg(orgId) { select(id) }

    override suspend fun getById(id: Uuid): CloudSession? = orgOf(id)?.let { get(it, id) }

    @Suppress("LongParameterList") // As the interface's.
    override suspend fun list(
        orgId: Uuid,
        ownerId: String,
        before: Uuid?,
        limit: Int,
        kinds: Set<SessionKind>,
        states: Set<SessionState>,
        labels: Map<String, String>,
    ): List<CloudSession> = database.inOrg(orgId) {
        sessionList(orgId, ownerId, before, limit, kinds, states, labels).map(::toSession)
    }

    // One read by the primary key's session_id, inside the organization (migration 32).
    override suspend fun labels(orgId: Uuid, ids: Collection<Uuid>): Map<Uuid, Map<String, String>> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            database.inOrg(orgId) {
                val l = RunnersSessionLabels
                sessionLabels(orgId, ids).groupBy({ it[l.sessionId] }) { it[l.key] to it[l.value] }
                    .mapValues { (_, pairs) -> pairs.toMap() }
            }
        }

    override suspend fun executions(orgId: Uuid, ownerId: String, limit: Int): List<CloudSession> =
        database.inOrg(orgId) { sessionExecutions(orgId, ownerId, limit).map(::toSession) }

    override suspend fun setDesiredState(
        orgId: Uuid,
        id: Uuid,
        desiredState: DesiredState,
        now: Instant,
        journal: OrgAuditRecord?,
    ): CloudSession? = recording(orgId, journal) { record ->
        val updated = returned { sessionDesired(orgId, id, desiredState, now) }.firstOrNull()?.let(::toSession)
        if (updated != null) {
            write { sessionLookAt(id, now) }
            record()
        }
        updated ?: select(id)
    }?.also { written.written(it) }

    override suspend fun setGitHubAccess(
        orgId: Uuid,
        id: Uuid,
        access: GitHubAccessMode,
        now: Instant,
    ): CloudSession? = database.inOrg(orgId) {
        returned { sessionGitHubAccess(orgId, id, access, now) }.firstOrNull()?.let(::toSession)
    }

    override suspend fun resumeWithinCap(
        orgId: Uuid,
        id: Uuid,
        maxRunning: Int,
        now: Instant,
        journal: OrgAuditRecord?,
    ): ResumeOutcome = recording(orgId, journal) { record ->
        lockOrg(orgId)
        val current = select(id) ?: return@recording ResumeOutcome.NotFound
        // A remote session runs on its owner's device: it holds no place under the cap.
        val capped = current.kind == SessionKind.CLOUD && !current.state.holdsExecution
        if (capped && countHolding(orgId, id) >= maxRunning) {
            return@recording ResumeOutcome.AtCap
        }
        // A session deleted or ended since it was read is not brought back: it is gone, as the owner sees it.
        val updated = returned { sessionResumed(orgId, id, now) }.firstOrNull()
            ?: return@recording ResumeOutcome.NotFound
        write { sessionLookAt(id, now) }
        record()
        ResumeOutcome.Resumed(toSession(updated))
    }

    override suspend fun reopen(orgId: Uuid, id: Uuid, now: Instant, journal: OrgAuditRecord?): CloudSession? =
        recording(orgId, journal) { record ->
            // The row decides, not the read before it: a session reopened or deleted meanwhile is left as it is.
            val updated = returned { sessionReopened(orgId, id, now) }.firstOrNull() ?: return@recording null
            write { sessionLookAt(id, now) }
            record()
            toSession(updated)
        }?.also { written.written(it) }

    override suspend fun startWithinCap(
        current: CloudSession,
        next: CloudSession,
        memberRunning: Int,
        nextReconcileAt: Instant?,
    ): StartOutcome {
        // An automation's session has the automation cap, applied before its creation (TeamCode's).
        if (memberRunning == Int.MAX_VALUE || current.automationId != null) {
            return compareAndSet(next, nextReconcileAt)?.let { StartOutcome.Started(it) } ?: StartOutcome.Conflict
        }
        val outcome = database.inOrg(current.orgId) {
            lockOrg(current.orgId)
            val since = current.capacityWaitingSince ?: next.updatedAt
            when {
                countRunning(current) >= memberRunning || startsAhead(current, since) -> StartOutcome.WaitingCapacity
                else -> compareAndSetIn(next, nextReconcileAt)?.let { StartOutcome.Started(it) }
                    ?: StartOutcome.Conflict
            }
        }
        if (outcome is StartOutcome.Started) written.written(outcome.session)
        return outcome
    }

    override suspend fun compareAndSet(session: CloudSession, nextReconcileAt: Instant?): CloudSession? =
        database.inOrg(session.orgId) { compareAndSetIn(session, nextReconcileAt) }?.also { written.written(it) }

    override suspend fun touchActivity(id: Uuid, at: Instant) {
        val orgId = orgOf(id) ?: return
        database.inOrg(orgId) { write { sessionTouched(id, at) } }
    }

    override suspend fun findByRunnerTokenHash(tokenHash: String): CloudSession? = route(tokenHash)

    // The one read across organizations by device, through the function of RunnersMigrations version 22.
    override suspend fun hostedOn(deviceId: Uuid, live: Boolean): List<SessionRef> = database.query {
        val d = RunnersSessionsOnDevice
        d.of(deviceId, live).select(d.orgId, d.sessionId).map { SessionRef(it[d.orgId], it[d.sessionId]) }
    }

    // On the unique index of version 27, inside the organization.
    override suspend fun findLocal(orgId: Uuid, launchId: String): CloudSession? = database.inOrg(orgId) {
        sessionLocal(orgId, launchId).firstOrNull()?.let(::toSession)
    }

    // The directory: one bounded read per status, each in order from `runners_sessions_org_state` (or `_owner_state`
    // with an owner, migration 30), merged here.
    override suspend fun directory(
        orgId: Uuid,
        ownerId: String?,
        before: Uuid?,
        limit: Int,
        states: List<SessionState>,
    ): List<DirectoryRow> = database.inOrg(orgId) {
        states.flatMap { state -> sessionDirectory(orgId, ownerId, before, limit, state).map(::toDirectoryRow) }
            .sortedWith(compareByDescending<DirectoryRow> { it.createdAt }.thenByDescending { it.id.toString() })
            .take(limit)
    }

    // The devices list (`?include=sessions`): one grouped count from `runners_sessions_host_state` (migration 31).
    override suspend fun hostedCounts(
        orgId: Uuid,
        deviceIds: Collection<Uuid>,
        states: List<SessionState>,
    ): List<HostedRow> = if (deviceIds.isEmpty()) {
        emptyList()
    } else {
        database.inOrg(orgId) {
            val s = RunnersSessionsTable
            // COUNT(state): every column the read needs is in the index, so it reads no row.
            val count = s.state.count()
            sessionHostedCounts(orgId, deviceIds, states, count).map {
                HostedRow(it[s.hostDeviceId], SessionState.fromWire(it[s.state]), it[count].toInt())
            }
        }
    }

    // Read every second by each waiting daemon: the partial index of version 25 holds only the waiting sessions.
    override suspend fun daemonOrders(orgId: Uuid, deviceId: Uuid, limit: Int): List<CloudSession> =
        database.inOrg(orgId) { sessionDaemonOrders(orgId, deviceId, limit).map(::toSession) }

    override suspend fun endOnRemovedDevice(ref: SessionRef, deviceId: Uuid, now: Instant): Boolean =
        database.inOrg(ref.orgId) {
            // Its remote sessions end with the device: they could only ever run there. The reconciler finishes the
            // termination; every one of them loses its host, so that it can never run again.
            val ended = written { sessionDeviceEnded(ref.id, deviceId, now) } == 1
            write { sessionDeviceForgotten(ref.id, deviceId) }
            if (ended) write { sessionLookAt(ref.id, now) }
            ended
        }

    override suspend fun claimDue(owner: String, now: Instant, leaseUntil: Instant, limit: Int): List<CloudSession> {
        val claimed = database.query {
            val c = RunnersClaimDue
            c.of(owner, leaseUntil, now, limit).select(c.orgId, c.sessionId).map { it[c.orgId] to it[c.sessionId] }
        }
        return claimed.mapNotNull { (orgId, id) -> get(orgId, id) }
    }

    // The function returns ids and organizations only; each session is then read in its own organization.
    override suspend fun withoutProfile(after: Uuid?, limit: Int): List<SessionRef> = database.query {
        val p = RunnersSessionsWithoutProfile
        p.of(after, limit).select(p.orgId, p.sessionId).map { SessionRef(it[p.orgId], it[p.sessionId]) }
    }

    override suspend fun release(id: Uuid, owner: String, nextReconcileAt: Instant?) {
        // An API write or a heartbeat during the pass moves next_reconcile_at after claimed_at: that request for a
        // new look is kept (the earliest of the two wins), never erased by the end of the pass.
        database.query { Table.Dual.select(releaseClaim(id, owner, nextReconcileAt)).toList() }
    }

    override suspend fun usageSeconds(orgId: Uuid, month: String): Long = database.inOrg(orgId) {
        val u = RunnersUsage
        u.select(u.seconds).where { (u.orgId eq orgId) and (u.month eq month) }.firstOrNull()?.get(u.seconds) ?: 0L
    }

    override suspend fun addUsage(orgId: Uuid, month: String, seconds: Long) {
        database.inOrg(orgId) { write { usageAdded(orgId, month, seconds) } }
    }

    /**
     * Runs [change] in the organization's transaction. With a [journal], the change calls `record` once, as its last
     * statement, when it wrote: the entry is then appended to the organization's chain in the same transaction, and
     * kept if and only if it commits ([TransactionalOrgAuditTrail.recording]). Without one, `record` does nothing.
     */
    private suspend fun <T> recording(
        orgId: Uuid,
        journal: OrgAuditRecord?,
        change: JdbcTransaction.(record: () -> Boolean) -> T,
    ): T =
        if (journal == null) database.inOrg(orgId) { change { true } } else audit.recording(database, journal, change)

    /** The organization of a session, from the one table used across organizations (`runners_session_org`). */
    private suspend fun orgOf(id: Uuid): Uuid? = database.query { scalar(sessionOrg(id)) }

    /** The session whose runner token hashes to [tokenHash] (`runners_session_by_token`), in its organization. */
    private suspend fun route(tokenHash: String): CloudSession? {
        val b = RunnersSessionByToken
        val route = database.query {
            b.of(tokenHash).select(b.orgId, b.sessionId).firstOrNull()?.let { it[b.orgId] to it[b.sessionId] }
        } ?: return null
        return get(route.first, route.second)
    }
}

/**
 * Writes a session if nobody changed it since it was read, and asks the reconciler for its next look
 * ([CloudSessionsRepositoryImpl.compareAndSet]), inside a transaction the caller runs: a transfer writes it with its
 * own rows.
 *
 * @param session The session as it must be stored.
 * @param nextReconcileAt When the reconciler must look at it again.
 *
 * @return The stored session, or null when another writer changed it first.
 */
internal fun JdbcTransaction.compareAndSetIn(session: CloudSession, nextReconcileAt: Instant?): CloudSession? {
    val updated = returned { sessionStored(session) }.firstOrNull()?.let(::toSession)
    if (updated != null) write { sessionRouted(session, nextReconcileAt) }
    return updated
}

/** The session by id in the organization the transaction is confined to. */
private fun JdbcTransaction.select(id: Uuid): CloudSession? {
    val s = RunnersSessionsTable
    return s.select(s.columns).where { s.id eq id }.firstOrNull()?.let(::toSession)
}

/**
 * The per-organization lock of the running and retained caps, taken until the transaction ends: a creation and an
 * owner change ([CloudTransfersRepositoryImpl.complete]) count under it.
 */
internal fun JdbcTransaction.lockOrg(orgId: Uuid) = lockUntilCommit("runners:$orgId")

/**
 * The cloud sessions [ownerId] keeps (TeamCode's retained count): neither terminated nor failed, paused ones included.
 * Local and remote sessions keep no workspace on a cluster, and an automation's are bounded by their automation: none
 * is counted.
 */
internal fun JdbcTransaction.countRetained(orgId: Uuid, ownerId: String): Long {
    val s = RunnersSessionsTable
    val kept = s.id.count()
    return s.select(kept)
        .where {
            (s.orgId eq orgId) and (s.ownerId eq ownerId) and (s.state notInList OVER) and
                (s.kind eq SessionKind.CLOUD.wire) and s.automationId.isNull()
        }
        .single()[kept]
}

/**
 * The cloud sessions of [session]'s owner, other than it, with an execution started (TeamCode's executions not ended):
 * running or pausing, or starting with their execution asked for. A start that waits holds none, and an automation's
 * sessions have their own cap.
 */
private fun JdbcTransaction.countRunning(session: CloudSession): Long {
    val s = RunnersSessionsTable
    val running = s.id.count()
    return s.select(running)
        .where {
            (s.orgId eq session.orgId) and (s.ownerId eq session.ownerId) and (s.id neq session.id) and
                (s.kind eq SessionKind.CLOUD.wire) and s.automationId.isNull() and
                ((s.state inList EXECUTING) or ((s.state inList STARTING) and s.executionStartedAt.isNotNull()))
        }
        .single()[running]
}

/** Whether an older start of [session]'s owner waits for the cap: it goes first (TeamCode's FIFO admission). */
private fun JdbcTransaction.startsAhead(session: CloudSession, since: Instant): Boolean {
    val s = RunnersSessionsTable
    return !s.select(s.id)
        .where {
            (s.orgId eq session.orgId) and (s.ownerId eq session.ownerId) and s.capacityWaitingSince.isNotNull() and
                (s.id neq session.id) and (s.state inList STARTING) and
                (s.desiredState eq DesiredState.RUNNING.wire) and (s.kind eq SessionKind.CLOUD.wire) and
                s.automationId.isNull() and
                ((s.capacityWaitingSince less since) or ((s.capacityWaitingSince eq since) and (s.id less session.id)))
        }
        .limit(1)
        .empty()
}

/** Refuses a cloud session whose owner already keeps [maxRetained]; counted only when there is a cap. */
private fun JdbcTransaction.requireRoom(session: CloudSession, maxRetained: Int) {
    if (session.kind != SessionKind.CLOUD || session.automationId != null || maxRetained == Int.MAX_VALUE) return
    if (countRetained(session.orgId, session.ownerId) >= maxRetained) throw CloudSessionRetainedLimitException()
}

private fun JdbcTransaction.countHolding(orgId: Uuid, except: Uuid?): Long {
    val s = RunnersSessionsTable
    val held = s.id.count()
    return s.select(held)
        .where {
            (s.orgId eq orgId) and (s.state inList HOLDING) and (s.id neq (except ?: Uuid.NIL)) and
                (s.kind eq SessionKind.CLOUD.wire)
        }
        .single()[held]
}

private fun JdbcTransaction.insertSession(session: CloudSession) {
    write { sessionInsert(session) }
    write { sessionRouteInsert(session) }
    if (session.labels.isNotEmpty()) {
        val l = RunnersSessionLabels
        l.batchInsert(session.labels.entries, shouldReturnGeneratedValues = false) { (key, value) ->
            this[l.sessionId] = session.id
            this[l.orgId] = session.orgId
            this[l.key] = key
            this[l.value] = value
        }
    }
}

/** The states in which a session holds an execution. */
private val HOLDING = listOf("creating", "running", "pausing", "resuming")

/** The states in which an execution runs. */
private val EXECUTING = listOf("running", "pausing")

/** The states in which an execution is being started, or waits to be. */
private val STARTING = listOf("creating", "resuming")

/** The states a session is over in. */
private val OVER = listOf("terminated", "failed")

/** The record of a creation key. */
private fun createKeyOf(session: CloudSession, member: String, key: CreateKey): Op<Boolean> {
    val k = RunnersCreateKeys
    return (k.orgId eq session.orgId) and (k.memberId eq member) and (k.idempotencyKey eq key.key)
}

/** A key record past its end, forgotten before the key is used again. */
internal fun StatementBuilder.createKeyForgotten(session: CloudSession, member: String, key: CreateKey) =
    RunnersCreateKeys.deleteWhere { createKeyOf(session, member, key) }

/** The record of a creation key, written with its session. */
internal fun StatementBuilder.createKeyInsert(
    session: CloudSession,
    member: String,
    key: CreateKey,
): InsertStatement<Number> = RunnersCreateKeys.insert {
    it[orgId] = session.orgId
    it[memberId] = member
    it[idempotencyKey] = key.key
    it[requestDigest] = key.requestDigest
    it[sessionId] = session.id
    it[createdAt] = session.createdAt
    it[expiresAt] = key.expiresAt
}

/**
 * The member's sessions of these kinds (and of these states, when any is named, carrying these labels, when any is
 * named), newest first, before the cursor's session when there is one.
 */
@Suppress("LongParameterList") // The page and each filter of the list.
internal fun sessionList(
    orgId: Uuid,
    ownerId: String,
    before: Uuid?,
    limit: Int,
    kinds: Set<SessionKind>,
    states: Set<SessionState>,
    labels: Map<String, String> = emptyMap(),
): Query {
    val s = RunnersSessionsTable
    val l = RunnersSessionLabels
    val kind = s.kind eq anyFrom(kinds.map { it.wire }.sorted(), TextColumnType())
    // TeamCode's filter: one subquery per pair, each read from `runners_session_labels_lookup` (migration 32).
    var labelled: Op<Boolean> = Op.TRUE
    for ((key, value) in labels) {
        val carrying = l.select(l.sessionId).where { (l.orgId eq orgId) and (l.key eq key) and (l.value eq value) }
        labelled = labelled and (s.id inSubQuery carrying)
    }
    val state: Op<Boolean> = if (states.isEmpty()) {
        Op.TRUE
    } else {
        s.state eq anyFrom(states.map { it.wire }.sorted(), TextColumnType())
    }
    val cursor: Op<Boolean> = if (before == null) {
        Op.TRUE
    } else {
        rowBefore(
            listOf(s.createdAt, s.id),
            s.select(s.createdAt, s.id).where { (s.id eq before) and (s.orgId eq orgId) },
        )
    }
    return s.select(s.columns)
        .where { (s.orgId eq orgId) and (s.ownerId eq ownerId) and kind and state and labelled and cursor }
        .orderBy(s.createdAt to SortOrder.DESC, s.id to SortOrder.DESC)
        .limit(limit)
}

/** The labels of sessions of the organization, by the primary key's session_id. */
internal fun sessionLabels(orgId: Uuid, ids: Collection<Uuid>): Query {
    val l = RunnersSessionLabels
    return l.select(l.sessionId, l.key, l.value).where { (l.orgId eq orgId) and (l.sessionId inList ids) }
}

/** One status of the directory's page: the organization's (or one owner's) sessions in it, newest first. */
internal fun sessionDirectory(orgId: Uuid, ownerId: String?, before: Uuid?, limit: Int, state: SessionState): Query {
    val s = RunnersSessionsTable
    val owner: Op<Boolean> = if (ownerId == null) Op.TRUE else s.ownerId eq ownerId
    val cursor: Op<Boolean> = if (before == null) {
        Op.TRUE
    } else {
        rowBefore(
            listOf(s.createdAt, s.id),
            s.select(s.createdAt, s.id).where { (s.id eq before) and (s.orgId eq orgId) },
        )
    }
    return s.select(s.id, s.name, s.ownerId, s.createdAt)
        .where { (s.orgId eq orgId) and owner and (s.state eq state.wire) and cursor }
        .orderBy(s.createdAt to SortOrder.DESC, s.id to SortOrder.DESC)
        .limit(limit)
}

/**
 * The sessions of the devices in [states], counted per device and status: an index-only read of
 * `runners_sessions_host_state` (migration 31).
 */
internal fun sessionHostedCounts(
    orgId: Uuid,
    deviceIds: Collection<Uuid>,
    states: List<SessionState>,
    count: Expression<Long>,
): Query {
    val s = RunnersSessionsTable
    return s.select(s.hostDeviceId, s.state, count)
        .where {
            (s.orgId eq orgId) and (s.hostDeviceId inList deviceIds.distinct()) and
                (s.state inList states.map { it.wire })
        }
        .groupBy(s.hostDeviceId, s.state)
}

/** A row of [sessionDirectory]. */
private fun toDirectoryRow(row: ResultRow): DirectoryRow {
    val s = RunnersSessionsTable
    return DirectoryRow(row[s.id], row[s.name], row[s.ownerId], row[s.createdAt])
}

/** The member's sessions that hold an execution, newest first. */
internal fun sessionExecutions(orgId: Uuid, ownerId: String, limit: Int): Query {
    val s = RunnersSessionsTable
    return s.select(s.columns).where { (s.orgId eq orgId) and (s.ownerId eq ownerId) and (s.state inList HOLDING) }
        .orderBy(s.createdAt to SortOrder.DESC, s.id to SortOrder.DESC)
        .limit(limit)
}

/** The session of a launch: one at most per organization (the unique index of version 27). */
internal fun sessionLocal(orgId: Uuid, launchId: String): Query {
    val s = RunnersSessionsTable
    return s.select(s.columns).where { (s.orgId eq orgId) and (s.launchId eq launchId) }
}

/** A device daemon's queue: the sessions started through it that wait for their host, oldest request first. */
internal fun sessionDaemonOrders(orgId: Uuid, deviceId: Uuid, limit: Int): Query {
    val s = RunnersSessionsTable
    return s.select(s.columns)
        .where {
            (s.orgId eq orgId) and (s.hostDeviceId eq deviceId) and (s.phase eq RemoteSessionRules.WAITING_HOST) and
                (s.desiredState eq DesiredState.RUNNING.wire) and s.hostFolderId.isNotNull()
        }
        .orderBy(s.updatedAt to SortOrder.ASC, s.id to SortOrder.ASC)
        .limit(limit)
}

/** The desired state set, unless the session is over; the generation moves, as every write of the row. */
internal fun StatementBuilder.sessionDesired(
    orgId: Uuid,
    id: Uuid,
    desiredState: DesiredState,
    now: Instant,
): ReturningStatement {
    val s = RunnersSessionsTable
    return s.updateReturning(s.columns, where = { (s.id eq id) and (s.orgId eq orgId) and (s.state notInList OVER) }) {
        it[s.desiredState] = desiredState.wire
        it[generation] = s.generation + 1L
        it[updatedAt] = now
    }
}

/** Whose GitHub access the session uses, unless it is over; `none` only while it is paused. */
internal fun StatementBuilder.sessionGitHubAccess(
    orgId: Uuid,
    id: Uuid,
    access: GitHubAccessMode,
    now: Instant,
): ReturningStatement {
    val s = RunnersSessionsTable
    val allowed: Op<Boolean> = if (access == GitHubAccessMode.NONE) s.state eq PAUSED else Op.TRUE
    val open = (s.id eq id) and (s.orgId eq orgId) and (s.state notInList OVER)
    return s.updateReturning(s.columns, where = { open and allowed }) {
        it[githubAccess] = access.wire
        it[generation] = s.generation + 1L
        it[updatedAt] = now
    }
}

/** A session brought back to running, unless it is deleted, over or changing owner. */
internal fun StatementBuilder.sessionResumed(orgId: Uuid, id: Uuid, now: Instant): ReturningStatement {
    val s = RunnersSessionsTable
    return s.updateReturning(
        s.columns,
        where = {
            (s.id eq id) and (s.orgId eq orgId) and (s.desiredState neq DesiredState.TERMINATED.wire) and
                (s.state notInList OVER + TRANSFERRING) and s.transferId.isNull()
        },
    ) {
        it[desiredState] = DesiredState.RUNNING.wire
        it[generation] = s.generation + 1L
        it[updatedAt] = now
    }
}

/**
 * A remote session its device refused, reopened (`SessionStateMachine.reopenable`): paused, wanted running, with
 * nothing left of its end. Only that very row: terminated, remote, ended as `host_refused`, and moving to no other
 * owner (as `sessionResumed`).
 */
internal fun StatementBuilder.sessionReopened(orgId: Uuid, id: Uuid, now: Instant): ReturningStatement {
    val s = RunnersSessionsTable
    return s.updateReturning(
        s.columns,
        where = {
            (s.id eq id) and (s.orgId eq orgId) and (s.state eq SessionState.TERMINATED.wire) and
                (s.kind eq SessionKind.REMOTE.wire) and (s.terminatedReason eq RemoteSessionRules.HOST_REFUSED) and
                s.transferId.isNull()
        },
    ) {
        it[state] = PAUSED
        it[desiredState] = DesiredState.RUNNING.wire
        it[phase] = null
        it[failureCode] = null
        it[failureMessage] = null
        it[failureRetryable] = false
        it[terminatedAt] = null
        it[terminatedReason] = null
        it[expiresAt] = null
        it[pausedAt] = now
        it[pausingSince] = null
        it[generation] = s.generation + 1L
        it[updatedAt] = now
    }
}

/** A session written if nobody changed it since it was read; the generation moves. */
internal fun StatementBuilder.sessionStored(session: CloudSession): ReturningStatement {
    val s = RunnersSessionsTable
    return s.updateReturning(s.columns, where = { (s.id eq session.id) and (s.generation eq session.generation) }) {
        it[state] = session.state.wire
        it[desiredState] = session.desiredState.wire
        it[phase] = session.phase
        it[epoch] = session.epoch
        it[generation] = s.generation + 1L
        it[failureCode] = session.failure?.code
        it[failureMessage] = session.failure?.message
        it[failureRetryable] = session.failure?.retryable ?: false
        it[updatedAt] = session.updatedAt
        it[executionStartedAt] = session.executionStartedAt
        it[readyAt] = session.readyAt
        it[lastHeartbeatAt] = session.lastHeartbeatAt
        it[lastActivityAt] = greatest(s.lastActivityAt, session.lastActivityAt)
        it[pausedAt] = session.pausedAt
        it[terminatedAt] = session.terminatedAt
        it[pausingSince] = session.pausingSince
        it[runnerStoppedAt] = session.runnerStoppedAt
        it[runnerTokenHash] = session.runnerTokenHash
        it[backgroundSince] = session.backgroundSince
        it[backgroundSeenAt] = session.backgroundSeenAt
        it[capacityWaitingSince] = session.capacityWaitingSince
        it[profile] = session.profile?.let { spec -> RECIPE_JSON.encodeToString(SessionProfile.serializer(), spec) }
        it[clusterUnreachableSince] = session.clusterUnreachableSince
        it[ownerId] = session.ownerId
        it[transferId] = session.transferId
        it[untrustedWorkspace] = session.untrustedWorkspace
        it[githubAccess] = session.githubAccess.wire
        it[expiresAt] = session.expiresAt
        it[terminatedReason] = session.terminatedReason
        it[expiryBackfill] = session.expiryBackfill
        it.deletion(session.workspaceDeletion)
    }
}

/** The route of a written session: its runner token, and the reconciler's next look at the earliest asked. */
internal fun StatementBuilder.sessionRouted(session: CloudSession, nextReconcileAt: Instant?): UpdateStatement {
    val r = RunnersSessionRoutes
    return r.update({ r.sessionId eq session.id }) {
        it[runnerTokenHash] = session.runnerTokenHash
        if (nextReconcileAt != null) it[r.nextReconcileAt] = least(r.nextReconcileAt, nextReconcileAt)
    }
}

/** A request for a look at a session at [now] (an API write). */
internal fun StatementBuilder.sessionLookAt(id: Uuid, now: Instant): UpdateStatement {
    val r = RunnersSessionRoutes
    return r.update({ r.sessionId eq id }) { it[nextReconcileAt] = now }
}

/** The last activity moved forward, never backward. */
internal fun StatementBuilder.sessionTouched(id: Uuid, at: Instant): UpdateStatement {
    val s = RunnersSessionsTable
    return s.update({ s.id eq id }) { it[lastActivityAt] = greatest(s.lastActivityAt, at) }
}

/** A remote session asked to terminate with its device, unless it is over or ending already. */
internal fun StatementBuilder.sessionDeviceEnded(id: Uuid, deviceId: Uuid, now: Instant): UpdateStatement {
    val s = RunnersSessionsTable
    return s.update(
        {
            (s.id eq id) and (s.hostDeviceId eq deviceId) and (s.state notInList OVER) and
                (s.desiredState neq DesiredState.TERMINATED.wire)
        },
    ) {
        it[desiredState] = DesiredState.TERMINATED.wire
        it[terminatedReason] = RemoteSessionRules.DEVICE_REMOVED
        it[generation] = s.generation + 1L
        it[updatedAt] = now
    }
}

/** A session that lost its device: it can never run again. */
internal fun StatementBuilder.sessionDeviceForgotten(id: Uuid, deviceId: Uuid): UpdateStatement {
    val s = RunnersSessionsTable
    return s.update({ (s.id eq id) and (s.hostDeviceId eq deviceId) }) {
        it[hostDeviceId] = null
        it[generation] = s.generation + 1L
    }
}

/** Execution seconds added to an organization's month. */
internal fun StatementBuilder.usageAdded(orgId: Uuid, month: String, seconds: Long): UpsertStatement<Long> {
    val u = RunnersUsage
    return u.upsert(u.orgId, u.month, onUpdate = { it[u.seconds] = u.seconds + insertValue(u.seconds) }) {
        it[this.orgId] = orgId
        it[this.month] = month
        it[this.seconds] = seconds
    }
}
