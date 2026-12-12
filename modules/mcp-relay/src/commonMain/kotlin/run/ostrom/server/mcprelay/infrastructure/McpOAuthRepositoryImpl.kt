// SPDX-License-Identifier: Apache-2.0
@file:Suppress("TooManyFunctions") // The OAuth storage and one query function per statement, so each has its plan.
package run.ostrom.server.mcprelay.infrastructure

import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.kernel.database.lockKeyUntilCommit
import run.ostrom.server.kernel.database.present
import run.ostrom.server.kernel.database.write
import run.ostrom.server.mcprelay.domain.McpClaimWindow
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpConnection
import run.ostrom.server.mcprelay.domain.McpConnectionStates
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthFlow
import run.ostrom.server.mcprelay.domain.McpOAuthGrant
import run.ostrom.server.mcprelay.domain.McpOAuthKey
import run.ostrom.server.mcprelay.domain.McpOAuthRepository
import run.ostrom.server.mcprelay.domain.McpOAuthService
import run.ostrom.server.mcprelay.domain.McpOAuthSettings
import run.ostrom.server.mcprelay.domain.McpOAuthTokens
import run.ostrom.server.mcprelay.domain.McpRegisteredClient
import run.ostrom.server.mcprelay.domain.McpRevocable
import run.ostrom.server.mcprelay.domain.McpSharing
import run.ostrom.server.mcprelay.domain.McpTokenClaim
import run.ostrom.server.mcprelay.domain.McpTokenOrigin
import run.ostrom.server.mcprelay.domain.mcpOAuthAssignmentChanged
import run.ostrom.server.secrets.domain.SecretCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.DeleteStatement
import org.jetbrains.exposed.v1.core.statements.StatementBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.deleteReturning
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.jetbrains.exposed.v1.jdbc.upsert
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The `mcp_relay_servers.oauth` column: a server's OAuth settings as JSON, never a secret (its id has its own column).
 */
internal object McpOAuthColumn {
    private val json = Json { ignoreUnknownKeys = false }

    /** The JSON of [settings], without the client secret's id. */
    fun encode(settings: McpOAuthSettings): String = json.encodeToString(
        StoredOAuthSettings.serializer(),
        StoredOAuthSettings(
            settings.grant.wire, settings.clientId, settings.scope, settings.tokenEndpoint, settings.clientAuth?.wire,
        ),
    )

    /** Null when this version cannot read them (a grant or a field added later): the caller withholds the server. */
    @Suppress("ReturnCount") // Each unknown part withholds the server.
    fun decode(value: String, clientSecretId: Uuid?): McpOAuthSettings? {
        val stored = try {
            json.decodeFromString(StoredOAuthSettings.serializer(), value)
        } catch (_: SerializationException) {
            return null
        }
        val grant = McpOAuthGrant.of(stored.grant) ?: return null
        val auth = stored.clientAuth?.let { McpClientAuth.of(it) ?: return null }
        return McpOAuthSettings(grant, stored.clientId, clientSecretId, stored.scope, stored.tokenEndpoint, auth)
    }

    @Serializable
    private class StoredOAuthSettings(
        val grant: String,
        val clientId: String? = null,
        val scope: String? = null,
        val tokenEndpoint: String? = null,
        val clientAuth: String? = null,
    )
}

/**
 * [McpOAuthRepository] on PostgreSQL (tables of [McpRelayMigrations] version 12), every statement in its organization
 * (`inOrg`). Tokens, a registered client's secret and a flow's verifier are sealed by [cipher], bound to their row: an
 * envelope copied to another row, server or organization does not open. Sealing and opening are suspend calls and a
 * transaction's block is not: they run around the transactions, and a claim decides on its locked row only if that row
 * still holds the envelope it opened, as the GitHub link store's.
 *
 * @param database The serving role's pool.
 * @param cipher Seals the secrets.
 * @param clock When a client is saved.
 */
@Suppress("TooManyFunctions") // One implementation of the port.
class McpOAuthRepositoryImpl(
    private val database: JdbcDatabase,
    private val cipher: SecretCipher,
    private val clock: Clock = Clock.System,
) : McpOAuthRepository {
    @Suppress("ReturnCount") // Each unreadable part withholds the client.
    override suspend fun registeredClient(orgId: Uuid, serverId: Uuid): McpRegisteredClient? {
        val c = McpRelayOAuthClients
        val row = database.inOrg(orgId) { clientOf(orgId, serverId).firstOrNull() } ?: return null
        val registration = McpClientRegistration.of(row[c.registration]) ?: return null
        val auth = McpClientAuth.of(row[c.clientAuth]) ?: return null
        val secret = row[c.secretSealed]?.let { cipher.open(it, clientContext(orgId, serverId)) ?: return null }
        return McpRegisteredClient(
            row[c.issuer],
            McpOAuthClient(row[c.clientId], secret?.decodeToString(), auth, registration),
        )
    }

    override suspend fun saveRegisteredClient(orgId: Uuid, serverId: Uuid, issuer: String, client: McpOAuthClient) {
        // A preset client keeps no secret here: the server holds its secret's id, so a rotation applies at once.
        val sealed = client.secret?.takeIf { client.registration == McpClientRegistration.DYNAMIC }
            ?.let { cipher.seal(it.encodeToByteArray(), clientContext(orgId, serverId)) }
        database.inOrg(orgId) {
            val c = McpRelayOAuthClients
            c.upsert(c.serverId) {
                it[c.serverId] = serverId
                it[c.orgId] = orgId
                it[c.issuer] = issuer
                it[c.registration] = client.registration.wire
                it[c.clientId] = client.clientId
                it[c.secretSealed] = sealed
                it[c.clientAuth] = client.auth.wire
                it[c.createdAt] = clock.now()
            }
        }
    }

    override suspend fun forgetRegisteredClient(orgId: Uuid, serverId: Uuid) {
        database.inOrg(orgId) {
            val c = McpRelayOAuthClients
            c.deleteWhere { (c.orgId eq orgId) and (c.serverId eq serverId) }
        }
    }

    override suspend fun startFlow(flow: McpOAuthFlow, now: Instant) {
        val orgId = flow.key.orgId
        val sealed = cipher.seal(flow.verifier.encodeToByteArray(), flowContext(orgId, flow.id, flow.memberId))
        database.inOrg(orgId) {
            // Serialized per member, so two starts for one server at once leave exactly one flow.
            lockKeyUntilCommit("mcp-oauth-flow:$orgId:${flow.memberId}")
            write { flowsCleanup(orgId, flow.memberId, flow.key.serverId, now) }
            val f = McpRelayOAuthFlows
            f.insert {
                it[f.id] = flow.id
                it[f.orgId] = orgId
                it[f.memberId] = flow.memberId
                it[f.serverId] = flow.key.serverId
                it[f.subjectId] = flow.key.subjectId
                it[f.assignedAt] = flow.key.assignedAt
                it[f.verifierSealed] = sealed
                it[f.origin] = encodeOrigin(flow.origin)
                it[f.issRequired] = flow.issRequired
                it[f.redirectUri] = flow.redirectUri
                it[f.scope] = flow.scope
                it[f.browserHash] = flow.browserHash
                it[f.expiresAt] = flow.expiresAt
                it[f.createdAt] = now
            }
        }
    }

    @Suppress("ReturnCount") // A flow that is missing or unreadable is no flow.
    override suspend fun flow(orgId: Uuid, id: String): McpOAuthFlow? {
        val f = McpRelayOAuthFlows
        val row = database.inOrg(orgId) { flowOf(orgId, id).firstOrNull() } ?: return null
        val memberId = row[f.memberId]
        val origin = decodeOrigin(row[f.origin]) ?: return null
        val verifier = cipher.open(row[f.verifierSealed], flowContext(orgId, id, memberId)) ?: return null
        return McpOAuthFlow(
            id, memberId, McpOAuthKey(orgId, row[f.serverId], row[f.subjectId], row[f.assignedAt]), origin,
            row[f.issRequired], row[f.redirectUri], row[f.scope], verifier.decodeToString(), row[f.browserHash],
            row[f.expiresAt],
        )
    }

    override suspend fun consumeFlow(orgId: Uuid, id: String): Boolean = database.inOrg(orgId) {
        val f = McpRelayOAuthFlows
        f.deleteWhere { (f.orgId eq orgId) and (f.id eq id) }
    } == 1

    override suspend fun saveTokens(
        key: McpOAuthKey,
        connectedBy: Uuid?,
        origin: McpTokenOrigin,
        tokens: McpOAuthTokens,
        now: Instant,
    ) {
        val sealed = sealTokens(key, tokens.accessToken, tokens.refreshToken)
        database.inOrg(key.orgId) {
            // The server's row, locked: an assignment change or a server change waits for this write, or wins before.
            val server = lockedOAuthServer(key.orgId, key.serverId).firstOrNull()
            if (server == null || !stands(key, server, connectedBy)) throw mcpOAuthAssignmentChanged()
            val t = McpRelayOAuthTokens
            val previous = tokenOf(key).forUpdate().firstOrNull()?.get(t.tokenVersion) ?: 0
            t.deleteWhere { tokenRow(key) }
            t.insert {
                it[t.orgId] = key.orgId
                it[t.serverId] = key.serverId
                it[t.subjectId] = key.subjectId
                it[t.assignedAt] = key.assignedAt
                it[t.tokensSealed] = sealed
                it[t.origin] = encodeOrigin(origin)
                it[t.state] = McpConnectionStates.CONNECTED
                it[t.failure] = null
                it[t.scope] = tokens.scope?.takeIf { s -> McpOAuthService.isScope(s) }
                it[t.requiredScope] = null
                it[t.expiresAt] = tokens.expiresAt
                it[t.refreshable] = tokens.refreshToken != null
                it[t.tokenVersion] = previous + 1
                it[t.refreshPending] = false
                it[t.refreshStartedAt] = null
                it[t.connectedBy] = connectedBy
                it[t.connectedAt] = now
                it[t.refreshedAt] = now
            }
        }
    }

    /**
     * Whether tokens for [key] may be stored now: a per-member server's assignment still made at
     * [McpOAuthKey.assignedAt], connected by its member; a personal server by its owner; a shared team server by the
     * person the service found allowed (an administrator), or by the relay's own client credentials fetch.
     */
    @Suppress("ReturnCount") // One answer per kind of server.
    private fun JdbcTransaction.stands(key: McpOAuthKey, server: ResultRow, connectedBy: Uuid?): Boolean {
        val s = McpRelayServers
        val sharing = server[s.sharing]
        val subject = key.subjectId
        if (subject != null) {
            if (sharing != McpSharing.PER_MEMBER.name || (connectedBy != null && connectedBy != subject)) return false
            return standingAssignment(key.orgId, key.serverId, subject, key.assignedAt).firstOrNull() != null
        }
        if (sharing != McpSharing.SHARED.name) return false
        val owner = server[s.ownerMemberId]
        return connectedBy == null || owner == null || connectedBy == owner
    }

    override suspend fun connections(
        orgId: Uuid,
        keys: Collection<McpOAuthKey>,
    ): Map<Pair<Uuid, Uuid?>, McpConnection> {
        if (keys.isEmpty()) return emptyMap()
        val wanted = keys.associateBy { it.serverId to it.subjectId }
        val rows = database.inOrg(orgId) { connectionsOf(orgId, keys).map { it.toConnection() } }
        // Tokens of an earlier assignment are another assignment's: absent for this one.
        return rows.filter { wanted[it.serverId to it.subjectId]?.assignedAt == it.assignedAt }
            .associateBy { it.serverId to it.subjectId }
    }

    override suspend fun claim(
        key: McpOAuthKey,
        refetchable: Boolean,
        window: McpClaimWindow,
        rejected: String?,
    ): McpTokenClaim {
        val t = McpRelayOAuthTokens
        repeat(CLAIM_ATTEMPTS) {
            // Opened outside the transaction (a suspend call); the locked row decides only if it still holds this
            // envelope, else the tokens may have changed since and are read again.
            val envelope = database.inOrg(key.orgId) { tokenOf(key).firstOrNull()?.get(t.tokensSealed) }
            val tokens = envelope?.let { openTokens(key, it) }
            val claim = database.inOrg(key.orgId) {
                val row = tokenOf(key).forUpdate(ForUpdateOption.PostgreSQL.ForUpdate()).firstOrNull()
                when {
                    row == null || row[t.assignedAt] != key.assignedAt -> McpTokenClaim.NotConnected
                    row[t.tokensSealed] != envelope -> null
                    else -> decide(key, row, tokens, Decision(refetchable, window, rejected))
                }
            }
            if (claim != null) return claim
        }
        // Tokens rewritten at every attempt: the caller waits and asks again, as for a refresh in flight.
        return McpTokenClaim.Wait
    }

    private class Decision(val refetchable: Boolean, val window: McpClaimWindow, val rejected: String?)

    // Every state a connection can be in, decided on the locked row with the tokens it was opened with (TeamCode's).
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun JdbcTransaction.decide(
        key: McpOAuthKey,
        row: ResultRow,
        tokens: StoredTokens?,
        d: Decision,
    ): McpTokenClaim {
        val t = McpRelayOAuthTokens
        if (row[t.state] != McpConnectionStates.CONNECTED) return McpTokenClaim.Unusable(row[t.state])
        val origin = decodeOrigin(row[t.origin])
        if (origin == null || tokens == null) {
            endRow(key, McpConnectionStates.EXPIRED, UNREADABLE)
            return McpTokenClaim.Unusable(McpConnectionStates.EXPIRED, UNREADABLE)
        }
        val w = d.window
        val expiresAt = row[t.expiresAt]
        val startedAt = row[t.refreshStartedAt]
        val pending = row[t.refreshPending]
        val fresh = tokens.accessToken != d.rejected
        val usable = expiresAt == null || expiresAt > w.usableUntil
        if (pending && startedAt != null && startedAt + w.staleAfter > w.now) {
            return if (fresh && usable) {
                McpTokenClaim.Ready(tokens.accessToken, origin)
            } else {
                McpTokenClaim.Wait
            }
        }
        // Another replica replaced the token the upstream refused: the new one is used.
        if (d.rejected != null && fresh) return McpTokenClaim.Ready(tokens.accessToken, origin)
        if (d.rejected == null && (expiresAt == null || expiresAt > w.validUntil)) {
            if (pending) t.update({ tokenRow(key) }) { it[t.refreshPending] = false }
            return McpTokenClaim.Ready(tokens.accessToken, origin)
        }
        val refreshToken = tokens.refreshToken
        if (refreshToken == null && !d.refetchable) {
            // Nothing to refresh with: the access token while it lasts, then someone connects again.
            if (d.rejected == null && usable) {
                return McpTokenClaim.Ready(tokens.accessToken, origin)
            }
            endRow(key, McpConnectionStates.EXPIRED, NO_REFRESH_TOKEN)
            return McpTokenClaim.Unusable(McpConnectionStates.EXPIRED, NO_REFRESH_TOKEN)
        }
        // Committed before the authorization server is called: a second replica waits instead of spending the same
        // refresh token. The start time is read back as stored (microseconds), since it fences this claim's writes.
        val started = t.updateReturning(listOf(t.refreshStartedAt, t.refreshPending), where = { tokenRow(key) }) {
            it[t.refreshPending] = true
            it[t.refreshStartedAt] = w.now
        }.first().present(t.refreshStartedAt, t.refreshPending)
        val version = row[t.tokenVersion]
        return McpTokenClaim.Refresh(tokens.accessToken, refreshToken, origin, row[t.scope], version, started)
    }

    override suspend fun completeRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        tokens: McpOAuthTokens,
        now: Instant,
    ): Boolean {
        // A refresh without a new refresh token keeps the current one (RFC 6749 6).
        val refreshToken = tokens.refreshToken ?: claim.refreshToken
        val sealed = sealTokens(key, tokens.accessToken, refreshToken)
        return database.inOrg(key.orgId) {
            val t = McpRelayOAuthTokens
            t.update({ owned(key, claim) }) {
                it[t.tokensSealed] = sealed
                it[t.expiresAt] = tokens.expiresAt
                it[t.scope] = (tokens.scope ?: claim.scope)?.takeIf { s -> McpOAuthService.isScope(s) }
                it[t.refreshable] = refreshToken != null
                it[t.tokenVersion] = claim.tokenVersion + 1
                it[t.refreshPending] = false
                it[t.refreshedAt] = now
            } == 1
        }
    }

    override suspend fun abandonRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        state: String?,
        failure: String?,
    ): Boolean = database.inOrg(key.orgId) {
        val t = McpRelayOAuthTokens
        t.update({ owned(key, claim) }) {
            it[t.refreshPending] = false
            if (state != null) {
                it[t.state] = state
                it[t.failure] = failure
            }
        } == 1
    } && state != null

    override suspend fun end(key: McpOAuthKey, state: String, failure: String): Boolean = database.inOrg(key.orgId) {
        val t = McpRelayOAuthTokens
        val row = tokenOf(key).forUpdate().firstOrNull()
        val connected = row != null && row[t.assignedAt] == key.assignedAt &&
            row[t.state] == McpConnectionStates.CONNECTED
        if (connected) endRow(key, state, failure)
        connected
    }

    override suspend fun requireScope(key: McpOAuthKey, scope: String) {
        database.inOrg(key.orgId) {
            val t = McpRelayOAuthTokens
            val row = tokenOf(key).forUpdate().firstOrNull()
            if (row == null || row[t.assignedAt] != key.assignedAt) return@inOrg
            val union = (listOfNotNull(row[t.requiredScope]) + scope).flatMap { it.split(' ') }
                .filter { it.isNotEmpty() }.distinct().joinToString(" ")
            if (McpOAuthService.isScope(union)) t.update({ tokenRow(key) }) { it[t.requiredScope] = union }
        }
    }

    @Suppress("ReturnCount") // No connection, or one whose tokens no longer open, revokes nothing.
    override suspend fun remove(key: McpOAuthKey): McpRevocable? {
        val t = McpRelayOAuthTokens
        val row = database.inOrg(key.orgId) {
            val f = McpRelayOAuthFlows
            f.deleteWhere {
                (f.orgId eq key.orgId) and (f.serverId eq key.serverId) and f.subjectId.isOrNull(key.subjectId)
            }
            t.deleteReturning(listOf(t.tokensSealed, t.origin), where = { tokenRow(key) }).firstOrNull()
        } ?: return null
        val origin = decodeOrigin(row[t.origin]) ?: return null
        val tokens = openTokens(key, row[t.tokensSealed]) ?: return null
        return McpRevocable(origin, tokens.accessToken, tokens.refreshToken)
    }

    private fun JdbcTransaction.endRow(key: McpOAuthKey, state: String, failure: String) {
        val t = McpRelayOAuthTokens
        t.update({ tokenRow(key) }) {
            it[t.state] = state
            it[t.failure] = failure
            it[t.refreshPending] = false
        }
    }

    private suspend fun sealTokens(key: McpOAuthKey, access: String, refresh: String?): String = cipher.seal(
        Json.encodeToString(StoredTokens.serializer(), StoredTokens(access, refresh)).encodeToByteArray(),
        tokenContext(key),
    )

    private suspend fun openTokens(key: McpOAuthKey, envelope: String): StoredTokens? {
        val text = (cipher.open(envelope, tokenContext(key)) ?: return null).decodeToString()
        return try {
            Json.decodeFromString(StoredTokens.serializer(), text)
        } catch (_: SerializationException) {
            // Opened by the key but not ours: as good as sealed by another key.
            null
        }
    }

    /**
     * The tokens of a connection, as sealed.
     *
     * @property accessToken The access token.
     * @property refreshToken The refresh token.
     */
    @Serializable
    private class StoredTokens(val accessToken: String, val refreshToken: String? = null)

    private fun ResultRow.toConnection(): McpConnection {
        val t = McpRelayOAuthTokens
        return McpConnection(
            this[t.serverId], this[t.subjectId], this[t.state], this[t.failure], this[t.scope], this[t.requiredScope],
            this[t.expiresAt], this[t.refreshable], this[t.connectedAt], this[t.assignedAt],
        )
    }
}

/**
 * Where a token was obtained, as stored with it and with a pending flow.
 */
@Serializable
@Suppress("LongParameterList") // The stored JSON's fields.
private class StoredOrigin(
    val issuer: String? = null,
    val clientId: String,
    val registration: String,
    val clientAuth: String,
    val tokenEndpoint: String,
    val revocationEndpoint: String? = null,
    val resource: String,
)

private fun encodeOrigin(origin: McpTokenOrigin): String = Json.encodeToString(
    StoredOrigin.serializer(),
    StoredOrigin(
        origin.issuer, origin.clientId, origin.registration.wire, origin.clientAuth.wire, origin.tokenEndpoint,
        origin.revocationEndpoint, origin.resource,
    ),
)

private fun decodeOrigin(value: String): McpTokenOrigin? {
    val stored = try {
        Json.decodeFromString(StoredOrigin.serializer(), value)
    } catch (_: SerializationException) {
        return null
    }
    val registration = McpClientRegistration.of(stored.registration)
    val auth = McpClientAuth.of(stored.clientAuth)
    return if (registration == null || auth == null) {
        null
    } else {
        McpTokenOrigin(
            stored.issuer, stored.clientId, registration, auth, stored.tokenEndpoint, stored.revocationEndpoint,
            stored.resource,
        )
    }
}

private const val CLAIM_ATTEMPTS = 3
private const val UNREADABLE = "unreadable"
private const val NO_REFRESH_TOKEN = "no_refresh_token"

private fun tokenContext(key: McpOAuthKey) = "mcp-oauth-token:${key.orgId}:${key.serverId}:${key.subjectId ?: "shared"}"

private fun clientContext(orgId: Uuid, serverId: Uuid) = "mcp-oauth-client:$orgId:$serverId"

private fun flowContext(orgId: Uuid, id: String, memberId: Uuid) = "mcp-oauth-flow:$orgId:$id:$memberId"

/** `column = value`, or `column IS NULL` when [value] is null: a shared server's connection has no subject. */
private fun <T : Any> Column<T?>.isOrNull(value: T?): Op<Boolean> = if (value == null) isNull() else this eq value

/** The row of a connection, by its unique `(server_id, subject_id)`. */
private fun tokenRow(key: McpOAuthKey): Op<Boolean> {
    val t = McpRelayOAuthTokens
    return (t.orgId eq key.orgId) and (t.serverId eq key.serverId) and t.subjectId.isOrNull(key.subjectId)
}

/** Only the current refresh owner writes: a takeover (new start time) or a reconnection (new version) fences it. */
private fun owned(key: McpOAuthKey, claim: McpTokenClaim.Refresh): Op<Boolean> {
    val t = McpRelayOAuthTokens
    return tokenRow(key) and t.assignedAt.isOrNull(key.assignedAt) and (t.tokenVersion eq claim.tokenVersion) and
        (t.refreshPending eq true) and (t.refreshStartedAt eq claim.startedAt)
}

/** A connection's row: the claim's read (locked by the caller) and the save's. */
internal fun tokenOf(key: McpOAuthKey): Query {
    val t = McpRelayOAuthTokens
    return t.select(t.columns).where { tokenRow(key) }
}

/** The connections of some servers and subjects, in one read. */
internal fun connectionsOf(orgId: Uuid, keys: Collection<McpOAuthKey>): Query {
    val t = McpRelayOAuthTokens
    val servers = keys.map { it.serverId }.distinct()
    val subjects = keys.mapNotNull { it.subjectId }.distinct()
    val subject = listOfNotNull(
        if (subjects.isEmpty()) null else t.subjectId inList subjects,
        if (keys.any { it.subjectId == null }) t.subjectId.isNull() else null,
    ).reduce { a, b -> a or b }
    return t.select(t.columns).where { (t.orgId eq orgId) and (t.serverId inList servers) and subject }
}

/** The client used with a server's authorization server. */
internal fun clientOf(orgId: Uuid, serverId: Uuid): Query {
    val c = McpRelayOAuthClients
    return c.select(c.columns).where { (c.orgId eq orgId) and (c.serverId eq serverId) }
}

/** A pending flow by the SHA-256 of its `state`. */
internal fun flowOf(orgId: Uuid, id: String): Query {
    val f = McpRelayOAuthFlows
    return f.select(f.columns).where { (f.orgId eq orgId) and (f.id eq id) }
}

/** The member's earlier flow for this server, and the organization's expired flows. */
internal fun StatementBuilder.flowsCleanup(orgId: Uuid, memberId: Uuid, serverId: Uuid, now: Instant): DeleteStatement {
    val f = McpRelayOAuthFlows
    return f.deleteWhere {
        (f.orgId eq orgId) and (((f.memberId eq memberId) and (f.serverId eq serverId)) or (f.expiresAt lessEq now))
    }
}

/** An OAuth server's row, locked while tokens are saved for it. */
internal fun lockedOAuthServer(orgId: Uuid, serverId: Uuid): Query {
    val s = McpRelayServers
    return s.select(s.sharing, s.ownerMemberId)
        .where { (s.orgId eq orgId) and (s.id eq serverId) and s.oauth.isNotNull() }
        .forUpdate()
}

/** The assignment a member's connection was made under, if it still stands: theirs, or the organization's. */
internal fun standingAssignment(orgId: Uuid, serverId: Uuid, memberId: Uuid, assignedAt: Instant?): Query {
    val a = McpRelayAssignments
    val at = if (assignedAt == null) Op.FALSE else a.assignedAt eq assignedAt
    return a.select(a.serverId)
        .where {
            (a.orgId eq orgId) and (a.serverId eq serverId) and ((a.memberId eq memberId) or a.memberId.isNull()) and at
        }
        .limit(1)
}
