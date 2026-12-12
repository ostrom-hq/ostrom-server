// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.mcprelay.domain.McpAuthorizationServer
import run.ostrom.server.mcprelay.domain.McpClaimWindow
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpConnection
import run.ostrom.server.mcprelay.domain.McpOAuthBinding
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthFlow
import run.ostrom.server.mcprelay.domain.McpOAuthJournal
import run.ostrom.server.mcprelay.domain.McpOAuthKey
import run.ostrom.server.mcprelay.domain.McpOAuthPort
import run.ostrom.server.mcprelay.domain.McpOAuthRepository
import run.ostrom.server.mcprelay.domain.McpOAuthTokens
import run.ostrom.server.mcprelay.domain.McpRegisteredClient
import run.ostrom.server.mcprelay.domain.McpResourceDiscovery
import run.ostrom.server.mcprelay.domain.McpRevocable
import run.ostrom.server.mcprelay.domain.McpTokenClaim
import run.ostrom.server.mcprelay.domain.McpTokenOrigin
import run.ostrom.server.mcprelay.domain.McpTokenResult
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A scripted OAuth store: each answer is set by the test, each write recorded. */
class ScriptedOAuthStore : McpOAuthRepository {
    val registered = mutableMapOf<Uuid, McpRegisteredClient>()
    val forgotten = mutableListOf<Uuid>()
    val flows = mutableMapOf<String, McpOAuthFlow>()
    var consumes = true
    val saved = mutableListOf<Triple<McpOAuthKey, Uuid?, McpOAuthTokens>>()
    var saveFailure: Exception? = null
    val connections = mutableMapOf<Pair<Uuid, Uuid?>, McpConnection>()
    val claims = ArrayDeque<McpTokenClaim>()
    val windows = mutableListOf<Pair<McpClaimWindow, String?>>()

    /** Each completion's answer in turn: a Boolean, or an Exception thrown. */
    val completions = ArrayDeque<Any>()
    var abandons = true
    val abandoned = mutableListOf<Pair<String?, String?>>()
    var ends = true
    val ended = mutableListOf<Pair<String, String>>()
    val required = mutableListOf<String>()
    var removed: McpRevocable? = null

    override suspend fun registeredClient(orgId: Uuid, serverId: Uuid): McpRegisteredClient? = registered[serverId]

    override suspend fun saveRegisteredClient(orgId: Uuid, serverId: Uuid, issuer: String, client: McpOAuthClient) {
        registered[serverId] = McpRegisteredClient(issuer, client)
    }

    override suspend fun forgetRegisteredClient(orgId: Uuid, serverId: Uuid) {
        forgotten += serverId
        registered.remove(serverId)
    }

    override suspend fun startFlow(flow: McpOAuthFlow, now: Instant) {
        flows[flow.id] = flow
    }

    override suspend fun flow(orgId: Uuid, id: String): McpOAuthFlow? = flows[id]?.takeIf { it.key.orgId == orgId }

    override suspend fun consumeFlow(orgId: Uuid, id: String): Boolean = consumes && flows.remove(id) != null

    override suspend fun saveTokens(
        key: McpOAuthKey,
        connectedBy: Uuid?,
        origin: McpTokenOrigin,
        tokens: McpOAuthTokens,
        now: Instant,
    ) {
        saveFailure?.let { throw it }
        saved += Triple(key, connectedBy, tokens)
    }

    override suspend fun connections(
        orgId: Uuid, keys: Collection<McpOAuthKey>,
    ): Map<Pair<Uuid, Uuid?>, McpConnection> =
        connections.filterKeys { (server, subject) -> keys.any { it.serverId == server && it.subjectId == subject } }

    override suspend fun claim(
        key: McpOAuthKey,
        refetchable: Boolean,
        window: McpClaimWindow,
        rejected: String?,
    ): McpTokenClaim {
        windows += window to rejected
        return claims.removeFirstOrNull() ?: McpTokenClaim.NotConnected
    }

    override suspend fun completeRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        tokens: McpOAuthTokens,
        now: Instant,
    ): Boolean = when (val next = completions.removeFirstOrNull() ?: true) {
        is Exception -> throw next
        else -> next as Boolean
    }

    override suspend fun abandonRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        state: String?,
        failure: String?,
    ): Boolean {
        abandoned += state to failure
        return abandons
    }

    override suspend fun end(key: McpOAuthKey, state: String, failure: String): Boolean {
        ended += state to failure
        return ends
    }

    override suspend fun requireScope(key: McpOAuthKey, scope: String) {
        required += scope
    }

    override suspend fun remove(key: McpOAuthKey): McpRevocable? = removed
}

/** A scripted authorization server: discoveries by endpoint, then token answers in turn. */
class ScriptedOAuthPort : McpOAuthPort {
    val discoveries = mutableMapOf<String, () -> McpResourceDiscovery>()
    var registration: () -> McpOAuthClient = {
        McpOAuthClient("synthetic-registered", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
    }
    var registrations = 0

    /** Each token request's answer in turn: an issued token by default. */
    val answers = ArrayDeque<suspend () -> McpTokenResult>()
    val tokenRequests = mutableListOf<Triple<String, McpOAuthClient, Map<String, String>>>()
    val revoked = mutableListOf<Pair<String, String>>()
    var revokeFailure: Exception? = null

    override suspend fun discover(endpoint: String): McpResourceDiscovery =
        discoveries[endpoint]?.invoke() ?: error("no discovery for $endpoint")

    override suspend fun register(
        server: McpAuthorizationServer, redirectUri: String, clientName: String,
    ): McpOAuthClient {
        registrations++
        return registration()
    }

    override suspend fun token(
        tokenEndpoint: String, client: McpOAuthClient, parameters: Map<String, String>,
    ): McpTokenResult {
        tokenRequests += Triple(tokenEndpoint, client, parameters)
        return answers.removeFirstOrNull()?.invoke() ?: issued("synthetic-access-${tokenRequests.size}")
    }

    override suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String) {
        revokeFailure?.let { throw it }
        revoked += token to hint
    }

    companion object {
        fun issued(access: String, refresh: String? = null) =
            McpTokenResult.Issued(McpOAuthTokens(access, refresh, null, null))
    }
}

/** The journal's entries, or a failing journal. */
class RecordingOAuthJournal(var failing: Boolean = false) : McpOAuthJournal {
    val entries = mutableListOf<Pair<String, String>>()

    override suspend fun reconnectRequired(binding: McpOAuthBinding, reason: String) {
        if (failing) error("journal down")
        entries += binding.serverName to reason
    }
}
