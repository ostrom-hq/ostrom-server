// SPDX-License-Identifier: Apache-2.0

package run.ostrom.server.identity.fakes

import run.ostrom.server.identity.domain.ApiToken
import run.ostrom.server.identity.domain.ApiTokensRepository
import run.ostrom.server.identity.domain.AuditEntry
import run.ostrom.server.identity.domain.AuditEvent
import run.ostrom.server.identity.domain.AuditLog
import run.ostrom.server.identity.domain.AuditRepository
import run.ostrom.server.identity.domain.ChainedAuditEvent
import run.ostrom.server.identity.domain.DeviceAuthorization
import run.ostrom.server.identity.domain.DeviceAuthorizationStatus
import run.ostrom.server.identity.domain.DeviceAuthorizationsRepository
import run.ostrom.server.identity.domain.DeviceLimitException
import run.ostrom.server.identity.domain.DeviceSignIn
import run.ostrom.server.identity.domain.DeviceSignInRequest
import run.ostrom.server.identity.domain.DevicesRepository
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.identity.domain.MAX_REGISTERED_DEVICES
import run.ostrom.server.identity.domain.RegisteredDevice
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.identity.domain.ElevatedTokensRepository
import run.ostrom.server.identity.domain.DuplicateIdentityException
import run.ostrom.server.identity.domain.OrgAuditQuery
import run.ostrom.server.identity.domain.RateLimiter
import run.ostrom.server.identity.domain.SecretGenerator
import run.ostrom.server.identity.domain.SecretHasher
import run.ostrom.server.identity.domain.ServiceKeysRepository
import run.ostrom.server.identity.domain.TokenKind
import run.ostrom.server.identity.domain.User
import run.ostrom.server.identity.domain.UserEmail
import run.ostrom.server.identity.domain.UsersRepository
import run.ostrom.server.identity.domain.VerifiedIdentity
import run.ostrom.server.identity.domain.WebSession
import run.ostrom.server.identity.domain.WebSessionsRepository
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

// Hand-written fakes (Kotlin/Native has no MockK), shared by the unit tests of the identity module.

class SettableClock(var now: Instant = Instant.parse("2026-10-30T10:00:00Z")) : Clock {
    override fun now(): Instant = now
}

class CountingSecretGenerator : SecretGenerator {
    var secrets = 0
    var codes = 0

    override fun secret(): String = "secret${++secrets}"

    override fun userCode(): String = listOf("BCDF-GHJK", "MNPQ-RSTV", "WXZB-CDFG")[codes++ % 3]
}

class FakeHasher : SecretHasher {
    override suspend fun hash(secret: String): String = "h($secret)"

    override suspend fun csrfToken(sessionSecret: String): String = "csrf($sessionSecret)"

    override suspend fun pkceChallenge(verifier: String): String = "s256($verifier)"
}

class ScriptedRateLimiter(var allow: Boolean = true) : RateLimiter {
    val keys = mutableListOf<String>()

    override suspend fun tryAcquire(key: String, limit: Int, window: Duration): Boolean {
        keys += key
        return allow
    }
}

class RecordingAuditLog : AuditLog {
    val entries = mutableListOf<AuditEntry>()

    override suspend fun record(entry: AuditEntry): AuditEvent {
        entries += entry
        val occurredAt = Instant.parse("2026-10-30T10:00:00Z")
        return AuditEvent(Uuid.random(), entries.size.toLong(), entry, occurredAt, null, "hash", "sig", "kid")
    }

    override fun sign(entry: AuditEntry): suspend (String?, Long) -> AuditEvent = { previousHash, sequence ->
        AuditEvent(Uuid.random(), sequence, entry, Instant.fromEpochMilliseconds(0), previousHash, "hash", "sig", "kid")
    }
}

class InMemoryUsersRepository : UsersRepository {
    val users = mutableMapOf<Uuid, User>()
    val identities = mutableMapOf<Pair<String, String>, Uuid>()
    val emails = mutableMapOf<Uuid, MutableMap<String, Boolean>>()

    /** Duplicate failures to throw from the next creations (a race lost to another sign-in). */
    var duplicatesToThrow = 0
    var onDuplicate: () -> Unit = {}

    override suspend fun get(id: Uuid): User? = users[id]

    override suspend fun findByIdentity(issuer: String, subject: String): User? =
        identities[issuer to subject]?.let(users::get)

    override suspend fun findByVerifiedEmail(email: String): User? =
        emails.entries.firstOrNull { it.value[email] == true }?.key?.let(users::get)

    override suspend fun loginTaken(login: String): Boolean = users.values.any { it.login == login }

    override suspend fun findByLogin(login: String): User? = users.values.firstOrNull { it.login == login.lowercase() }

    override suspend fun getMany(ids: Collection<Uuid>): List<User> = ids.distinct().mapNotNull { users[it] }

    override suspend fun create(user: User, identity: VerifiedIdentity, email: UserEmail?, at: Instant) {
        if (duplicatesToThrow > 0) {
            duplicatesToThrow--
            onDuplicate()
            throw DuplicateIdentityException()
        }
        users[user.id] = user
        link(user.id, identity, email, at)
    }

    override suspend fun link(userId: Uuid, identity: VerifiedIdentity, email: UserEmail?, at: Instant) {
        val owner = identities.getOrPut(identity.issuer to identity.subject) { userId }
        if (owner != userId) throw DuplicateIdentityException()
        if (email != null) {
            val mine = emails.getOrPut(userId) { mutableMapOf() }
            mine[email.email] = (mine[email.email] ?: false) || email.verified
        }
    }

    override suspend fun listEmails(userId: Uuid): List<UserEmail> =
        emails[userId].orEmpty().map { UserEmail(it.key, it.value) }
            .sortedWith(compareBy({ !it.verified }, { it.email }))

    override suspend fun listIssuers(userId: Uuid): List<String> =
        identities.filterValues { it == userId }.keys.map { it.first }.distinct().sorted()
}

class InMemoryWebSessionsRepository : WebSessionsRepository {
    val sessions = mutableMapOf<String, WebSession>()
    var touches = 0

    override suspend fun create(session: WebSession, secretHash: String) {
        sessions[secretHash] = session
    }

    override suspend fun findBySecretHash(secretHash: String): WebSession? = sessions[secretHash]

    override suspend fun touch(id: Uuid, at: Instant) {
        touches++
        update(id) { it.copy(lastSeenAt = at) }
    }

    override suspend fun revoke(id: Uuid, at: Instant) =
        update(id) { if (it.revokedAt == null) it.copy(revokedAt = at) else it }

    override suspend fun revokeAllOfUser(userId: Uuid, at: Instant): Long {
        val live = sessions.filterValues { it.userId == userId && it.revokedAt == null }
        live.forEach { (hash, session) -> sessions[hash] = session.copy(revokedAt = at) }
        return live.size.toLong()
    }

    override suspend fun listLive(userId: Uuid, now: Instant, limit: Int): List<WebSession> =
        sessions.values.filter { it.userId == userId && it.revokedAt == null && it.expiresAt > now }
            .sortedByDescending { it.lastSeenAt }.take(limit)

    override suspend fun revokeOfUser(userId: Uuid, id: Uuid, at: Instant): Boolean {
        val live = sessions.values.any {
            it.id == id && it.userId == userId && it.revokedAt == null && it.expiresAt > at
        }
        if (live) revoke(id, at)
        return live
    }

    private fun update(id: Uuid, change: (WebSession) -> WebSession) {
        sessions.entries.firstOrNull { it.value.id == id }?.let { it.setValue(change(it.value)) }
    }
}

class InMemoryApiTokensRepository : ApiTokensRepository {
    val tokens = mutableMapOf<String, ApiToken>()
    var touches = 0
    var failRotation = false

    override suspend fun create(token: ApiToken, secretHash: String) {
        tokens[secretHash] = token
    }

    override suspend fun findBySecretHash(secretHash: String): ApiToken? = tokens[secretHash]

    override suspend fun get(userId: Uuid, id: Uuid): ApiToken? =
        tokens.values.firstOrNull { it.id == id && it.userId == userId }

    override suspend fun listLive(userId: Uuid, kinds: Set<TokenKind>, now: Instant): List<ApiToken> =
        tokens.values.filter {
            it.userId == userId && it.kind in kinds && it.revokedAt == null &&
                (it.expiresAt?.let { e -> e > now } ?: true)
        }
            .sortedByDescending { it.createdAt }

    override suspend fun countLive(userId: Uuid, kinds: Set<TokenKind>, now: Instant): Int =
        listLive(userId, kinds, now).size

    override suspend fun touch(id: Uuid, at: Instant) {
        touches++
        update(id) { it.copy(lastUsedAt = at) }
    }

    override suspend fun revoke(userId: Uuid, id: Uuid, at: Instant, orgId: Uuid?): Boolean {
        val token = get(userId, id)?.takeIf { it.revokedAt == null && it.kind != TokenKind.AGENT } ?: return false
        update(token.id) { it.copy(revokedAt = at) }
        return true
    }

    override suspend fun rotate(
        userId: Uuid,
        oldId: Uuid,
        replacement: ApiToken,
        secretHash: String,
        at: Instant,
    ): Boolean {
        if (failRotation) return false
        update(oldId) { it.copy(revokedAt = at) }
        tokens[secretHash] = replacement
        return true
    }

    override suspend fun revokeOfAgentSession(agentSessionId: String, at: Instant): Long {
        val live = tokens.values.filter { it.agentSessionId == agentSessionId && it.revokedAt == null }
        live.forEach { token -> update(token.id) { it.copy(revokedAt = at) } }
        return live.size.toLong()
    }

    override suspend fun createForLiveAgentSession(token: ApiToken, secretHash: String, now: Instant): Boolean {
        val live = tokens.values.any {
            it.kind == TokenKind.AGENT && it.agentSessionId == token.agentSessionId && it.orgId == token.orgId &&
                it.revokedAt == null && it.expiresAt?.let { at -> at > now } == true
        }
        if (live) create(token, secretHash)
        return live
    }

    override suspend fun agentSessionLive(orgId: Uuid, agentSessionId: String, now: Instant): Boolean =
        tokens.values.any {
            it.kind == TokenKind.AGENT && it.agentSessionId == agentSessionId && it.orgId == orgId &&
                it.revokedAt == null && it.expiresAt?.let { at -> at > now } == true
        }

    override suspend fun revokeAgentToken(orgId: Uuid, id: Uuid, at: Instant): Boolean {
        val token = tokens.values.firstOrNull {
            it.id == id && it.orgId == orgId && it.kind == TokenKind.AGENT && it.revokedAt == null
        } ?: return false
        update(token.id) { it.copy(revokedAt = at) }
        return true
    }

    override suspend fun purgeAgentTokens(before: Instant): Long {
        val gone = tokens.filterValues { it.kind == TokenKind.AGENT && it.expiresAt?.let { at -> at < before } == true }
        gone.keys.forEach { tokens.remove(it) }
        return gone.size.toLong()
    }

    private fun update(id: Uuid, change: (ApiToken) -> ApiToken) {
        tokens.entries.firstOrNull { it.value.id == id }?.let { it.setValue(change(it.value)) }
    }
}

class InMemoryServiceKeysRepository(private val tokens: InMemoryApiTokensRepository) : ServiceKeysRepository {
    override suspend fun listLive(orgId: Uuid, now: Instant): List<ApiToken> =
        tokens.tokens.values.filter {
            it.orgId == orgId && it.kind == TokenKind.SERVICE && it.revokedAt == null &&
                (it.expiresAt?.let { e -> e > now } ?: true)
        }
            .sortedByDescending { it.createdAt }

    override suspend fun revoke(orgId: Uuid, id: Uuid, at: Instant): Boolean {
        listLive(orgId, at).firstOrNull { it.id == id } ?: return false
        tokens.tokens.entries.first { it.value.id == id }.let { it.setValue(it.value.copy(revokedAt = at)) }
        return true
    }
}

class InMemoryElevatedTokensRepository(private val tokens: InMemoryApiTokensRepository) : ElevatedTokensRepository {
    override suspend fun listLive(orgId: Uuid, userId: Uuid?, now: Instant): List<ApiToken> =
        tokens.tokens.values.filter {
            it.orgId == orgId && it.kind == TokenKind.ADMIN && (userId == null || it.userId == userId) &&
                it.revokedAt == null && (it.expiresAt?.let { e -> e > now } ?: true)
        }
            .sortedByDescending { it.createdAt }

    override suspend fun get(orgId: Uuid, id: Uuid): ApiToken? =
        tokens.tokens.values.firstOrNull { it.id == id && it.orgId == orgId && it.kind == TokenKind.ADMIN }

    override suspend fun revoke(orgId: Uuid, id: Uuid, at: Instant): Boolean {
        get(orgId, id)?.takeIf { it.revokedAt == null } ?: return false
        tokens.tokens.entries.first { it.value.id == id }.let { it.setValue(it.value.copy(revokedAt = at)) }
        return true
    }
}

class InMemoryDevicesRepository(private val tokens: InMemoryApiTokensRepository) : DevicesRepository {
    val devices = mutableMapOf<Uuid, RegisteredDevice>()
    val published = mutableMapOf<Uuid, List<DaemonFolder>>()
    var refuseRename = false
    var refuseRemove = false

    override suspend fun find(userId: Uuid, installationId: String): RegisteredDevice? =
        devices.values.firstOrNull { it.userId == userId && it.installationId == installationId }

    override suspend fun count(userId: Uuid): Int = devices.values.count { it.userId == userId }

    override suspend fun get(id: Uuid): RegisteredDevice? = devices[id]

    override suspend fun getAll(ids: Collection<Uuid>): List<RegisteredDevice> = ids.mapNotNull { devices[it] }

    override suspend fun list(userId: Uuid): List<RegisteredDevice> =
        devices.values.filter { it.userId == userId }.sortedByDescending { it.lastLoginAt }

    override suspend fun folders(ids: Collection<Uuid>): Map<Uuid, List<DaemonFolder>> =
        published.filterKeys { it in ids }

    override suspend fun rename(id: Uuid, name: String): Boolean {
        if (refuseRename) return false
        devices[id] = devices.getValue(id).copy(name = name)
        return true
    }

    override suspend fun remove(userId: Uuid, id: Uuid, at: Instant): Boolean {
        if (refuseRemove) return false
        tokens.tokens.values.filter { it.deviceId == id && it.revokedAt == null }.forEach { token ->
            tokens.revoke(token.userId, token.id, at)
        }
        return devices.remove(id) != null
    }

    /** The registration of a sign-in, as the database does it under the person's lock. */
    fun signIn(userId: Uuid, login: DeviceSignInRequest, now: Instant): DeviceSignIn {
        val existing = lookup(userId, login.installationId)
        if (existing != null) {
            val reported = login.platform != null
            val device = existing.copy(
                lastLoginAt = now,
                platform = if (reported) login.platform else existing.platform,
                osVersion = if (reported) login.osVersion else existing.osVersion,
            )
            devices[device.id] = device
            return DeviceSignIn(device, registered = false)
        }
        if (devices.values.count { it.userId == userId } >= MAX_REGISTERED_DEVICES) throw DeviceLimitException()
        val device = RegisteredDevice(
            Uuid.random(), userId, login.installationId, login.name, login.platform, login.osVersion, now, now,
        )
        devices[device.id] = device
        return DeviceSignIn(device, registered = true)
    }

    private fun lookup(userId: Uuid, installationId: String): RegisteredDevice? =
        devices.values.firstOrNull { it.userId == userId && it.installationId == installationId }
}

class FakeMemberDirectory : MemberDirectory {
    /** The users of the organizations' members: (organization, member id) to user. */
    val members = mutableMapOf<Pair<Uuid, String>, Uuid>()

    override suspend fun isActiveMember(orgId: Uuid, memberId: String): Boolean = (orgId to memberId) in members

    override suspend fun userIdOf(orgId: Uuid, memberId: String): Uuid? = members[orgId to memberId]

    override suspend fun hasUser(orgId: Uuid, userId: Uuid): Boolean =
        members.any { it.key.first == orgId && it.value == userId }
}

class InMemoryDeviceAuthorizationsRepository(
    private val tokens: InMemoryApiTokensRepository,
    val devices: InMemoryDevicesRepository = InMemoryDevicesRepository(tokens),
) : DeviceAuthorizationsRepository {
    val authorizations = mutableMapOf<String, DeviceAuthorization>()
    var refuseAnswer = false
    var refuseConsume = false

    override suspend fun create(authorization: DeviceAuthorization, deviceCodeHash: String) {
        authorizations[deviceCodeHash] = authorization
    }

    override suspend fun findByDeviceCodeHash(deviceCodeHash: String): DeviceAuthorization? =
        authorizations[deviceCodeHash]

    override suspend fun findPendingByUserCode(userCode: String, now: Instant): DeviceAuthorization? =
        authorizations.values.firstOrNull {
            it.userCode == userCode && it.status == DeviceAuthorizationStatus.PENDING && it.expiresAt > now
        }

    override suspend fun answer(
        id: Uuid,
        userId: Uuid,
        approved: Boolean,
        now: Instant,
        approvingOrgId: Uuid?,
    ): Boolean {
        if (refuseAnswer) return false
        update(id) {
            val status = if (approved) DeviceAuthorizationStatus.APPROVED else DeviceAuthorizationStatus.DENIED
            it.copy(status = status, userId = userId, approvingOrgId = approvingOrgId)
        }
        return true
    }

    override suspend fun markPolled(id: Uuid, at: Instant) = update(id) { it.copy(lastPolledAt = at) }

    override suspend fun consume(id: Uuid, token: ApiToken, secretHash: String): Boolean {
        if (refuseConsume) return false
        update(id) { it.copy(status = DeviceAuthorizationStatus.CONSUMED) }
        tokens.create(token, secretHash)
        return true
    }

    override suspend fun consumeOnDevice(
        id: Uuid,
        token: ApiToken,
        secretHash: String,
        login: DeviceSignInRequest,
        now: Instant,
    ): DeviceSignIn? {
        if (refuseConsume) return null
        val signIn = devices.signIn(token.userId, login, now)
        update(id) { it.copy(status = DeviceAuthorizationStatus.CONSUMED) }
        tokens.create(token.copy(deviceId = signIn.device.id), secretHash)
        return signIn
    }

    fun update(id: Uuid, change: (DeviceAuthorization) -> DeviceAuthorization) {
        authorizations.entries.firstOrNull { it.value.id == id }?.let { it.setValue(change(it.value)) }
    }
}

class InMemoryAuditRepository : AuditRepository {
    val events = mutableListOf<AuditEvent>()

    /** Every read of an organization's log, in order. */
    val orgReads = mutableListOf<OrgAuditQuery>()

    override suspend fun append(
        orgId: Uuid?,
        build: suspend (previousHash: String?, sequence: Long) -> AuditEvent,
    ): AuditEvent {
        val chain = events.filter { it.entry.orgId == orgId }
        return build(chain.lastOrNull()?.hash, chain.size + 1L).also { events += it }
    }

    override suspend fun list(orgId: Uuid?, actorId: Uuid?, beforeSequence: Long?, limit: Int): List<AuditEvent> =
        events.filter { it.entry.orgId == orgId && it.sequence < (beforeSequence ?: Long.MAX_VALUE) }
            .reversed().take(limit)

    override suspend fun listOrg(orgId: Uuid, query: OrgAuditQuery): List<ChainedAuditEvent> =
        list(orgId, null, query.beforeSequence, Int.MAX_VALUE).also { orgReads += query }
            .filter { query.actorId == null || it.entry.actorId == query.actorId }
            .filter { query.action == null || it.entry.action == query.action }
            .take(query.limit)
            .map { event ->
                val before = events.firstOrNull { it.entry.orgId == orgId && it.sequence == event.sequence - 1 }
                ChainedAuditEvent(event, before?.hash)
            }
}
