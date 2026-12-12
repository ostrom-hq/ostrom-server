// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.domain

import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.secrets.domain.Caller
import run.ostrom.server.secrets.domain.RevealSecretsUseCase
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * An expected refusal of an OAuth step, with its stable `error.type` (docs/mcp-oauth.md). TeamCode answers a server
 * that cannot be reached with a 502; Ostrom's kinds have no 502, so those are 503 `unavailable` kinds with the same
 * keys.
 */
class McpOAuthException(kind: ErrorKind, type: String, message: String) : OstromException(kind, message, type)

/**
 * The relay's addresses an OAuth flow names.
 *
 * @property publicUrl The API's public URL (`OSTROM_PUBLIC_URL`), without a trailing slash.
 * @property consoleUrl The console's URL (`OSTROM_CONSOLE_URL`), without a trailing slash.
 */
data class McpOAuthUrls(val publicUrl: String, val consoleUrl: String) {
    /** The redirect URI: registered with authorization servers and sent in every authorization and token request. */
    val callbackUrl: String get() = publicUrl + CALLBACK_PATH

    /** Where a member connects their servers; named in every authorization error. */
    val connectionsUrl: String get() = consoleUrl + CONNECTIONS_PAGE

    /** Ostrom's client ID metadata document, which is also its client ID; offered only from an HTTPS public URL. */
    val clientMetadataUrl: String?
        get() = (publicUrl + CLIENT_METADATA_PATH).takeIf { publicUrl.startsWith("https://") }

    /** The paths. */
    companion object {
        /** The authorization servers' redirect back. */
        const val CALLBACK_PATH: String = "/api/v1/mcp/oauth/callback"

        /** Ostrom's client ID metadata document. */
        const val CLIENT_METADATA_PATH: String = "/api/v1/mcp/oauth/client.json"

        /** The console's page of MCP connections. */
        const val CONNECTIONS_PAGE: String = "/mcp/connections"
    }
}

/**
 * The time limits of [McpOAuthService].
 *
 * @property refresh The longest a refresh or a client credentials fetch may take.
 * @property staleAfter A refresh owner silent this long is taken over.
 * @property maxWait The longest an operation waits for another replica's refresh.
 */
data class McpOAuthTimings(
    val refresh: Duration = 10.seconds,
    val staleAfter: Duration = 30.seconds,
    val maxWait: Duration = 10.seconds,
)

/**
 * OAuth between the relay and upstream MCP servers (docs/mcp-oauth.md, TeamCode's McpOAuthService): members and
 * administrators connect servers from the console (authorization code with PKCE, `state`, `resource` and `iss`), and
 * the relay asks it for the current token at each operation ([McpUpstreamTokens]), refreshed once and serialized
 * across replicas. No method returns a token, except to the relay's upstream client.
 *
 * @param store The OAuth storage.
 * @param relay The servers and assignments.
 * @param port The network side.
 * @param revealSecrets Opens a client secret.
 * @param journal Where an end nobody asked for is written.
 * @param urls The addresses.
 * @param clock The time.
 * @param timings The limits.
 * @param log One line per refresh or fetch the authorization server was asked for, never a token or a body.
 */
@Suppress("TooManyFunctions", "LongParameterList") // TeamCode's service, one class: the flows share their helpers.
class McpOAuthService(
    private val store: McpOAuthRepository,
    private val relay: McpRelayRepository,
    private val port: McpOAuthPort,
    private val revealSecrets: RevealSecretsUseCase,
    private val journal: McpOAuthJournal,
    val urls: McpOAuthUrls,
    private val clock: Clock,
    private val timings: McpOAuthTimings = McpOAuthTimings(),
    private val log: (binding: McpOAuthBinding, outcome: String) -> Unit = { _, _ -> },
) : McpUpstreamTokens {
    /** Where a member connects their servers, named in every authorization error. */
    val connectionsUrl: String get() = urls.connectionsUrl

    /**
     * The caller's OAuth servers (those they reach) and, for an administrator, every shared team server with OAuth,
     * with their states: one resolution and two reads.
     */
    suspend fun statuses(actor: McpOAuthActor): List<McpConnectionStatus> {
        val mine = relay.effectiveServers(actor.orgId, actor.memberId, McpRules.MAX_REACHED)
            .mapNotNull { it.oauthBinding(actor.memberId) }
        val shared = if (actor.admin) sharedTeamServers(actor.orgId) else emptyList()
        val connections = store.connections(actor.orgId, (mine + shared).map { it.key })
        val now = clock.now()
        val seen = mine.map { it.serverId }.toSet()
        return mine.map { status(it, manageable(actor, it), true, connections, now) } +
            shared.filter { it.serverId !in seen }.map { status(it, true, false, connections, now) }
    }

    /** The state of each OAuth server among [bindings] by server name, for a member's server list (one read). */
    suspend fun states(orgId: Uuid, bindings: List<McpOAuthBinding>): Map<String, String> {
        if (bindings.isEmpty()) return emptyMap()
        val connections = store.connections(orgId, bindings.map { it.key })
        val now = clock.now()
        return bindings.associate { it.serverName to state(it, connections[it.serverId to it.subjectId], now) }
    }

    /** The state of each shared team server with OAuth among [servers], by id, for the administrators' list. */
    suspend fun serverStates(orgId: Uuid, servers: List<McpServer>): Map<Uuid, String> {
        val bindings = servers.mapNotNull { it.sharedBinding() }
        val byName = states(orgId, bindings)
        return bindings.associate { it.serverId to byName.getValue(it.serverName) }
    }

    /**
     * The state of each member's connection to a per-member OAuth [server], by member, for its assignments' view: a
     * connection made under an earlier assignment is none.
     */
    @Suppress("ReturnCount") // No OAuth, or no per-member binding: nothing to show.
    suspend fun assignmentStates(server: McpServer, assignments: List<McpAssignment>): Map<Uuid, String> {
        val settings = server.oauth
        val endpoint = server.url
        if (settings == null || endpoint == null || server.sharing != McpSharing.PER_MEMBER) return emptyMap()
        val bindings = assignments.mapNotNull { assignment ->
            assignment.memberId?.let {
                it to McpOAuthBinding(
                    server.orgId, server.id, server.name, endpoint, settings, it, assignment.assignedAt,
                    server.ownerMemberId,
                )
            }
        }
        if (bindings.isEmpty()) return emptyMap()
        val connections = store.connections(server.orgId, bindings.map { it.second.key })
        val now = clock.now()
        return bindings.associate { (member, binding) ->
            member to state(binding, connections[server.id to member], now)
        }
    }

    /**
     * Connects [server]: one the caller reaches (their per-member assignment, their personal server, or a shared one
     * they administer), or a shared team server for an administrator, whether or not it is assigned to them.
     *
     * @throws McpOAuthException `not_found` (404), `forbidden` (403), or a refusal of the flow.
     */
    suspend fun connect(actor: McpOAuthActor, server: String): McpConnectResult =
        begin(actor, manageableBinding(actor, server))

    /**
     * Disconnects [server] (see [connect]), revoking its tokens at the authorization server, best effort.
     *
     * @return Whether it had a connection whose tokens were removed.
     */
    suspend fun disconnect(actor: McpOAuthActor, server: String): Boolean {
        val binding = manageableBinding(actor, server)
        val removed = store.remove(binding.key) ?: return false
        revoke(binding, removed)
        return true
    }

    /**
     * The redirect back from the authorization server. The flow is single-use, bound to the browser session that
     * started it, and `iss` is checked against the recorded issuer before the code goes anywhere (RFC 9207).
     *
     * @param session The browser session the callback came with, or null.
     * @param current The person of that session as the flow's organization knows them now, or null.
     * @return The organization and the server's name.
     */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod") // Each refusal of the callback is its own answer.
    suspend fun complete(
        state: String?,
        code: String?,
        iss: String?,
        error: String?,
        session: String?,
        current: (suspend (Uuid) -> Caller?),
    ): McpAuthorizationDone {
        val orgId = state?.takeIf { STATE.matches(it) }?.let { Uuid.parseOrNull(it.substringBefore('.')) }
            ?: throw flowNotFound()
        val flow = store.flow(orgId, sha256Hex(state)) ?: throw flowNotFound()
        if (session == null || !sameText(sha256Hex(session), flow.browserHash)) {
            throw McpOAuthException(
                ErrorKind.FORBIDDEN,
                "mcp_oauth_browser_mismatch",
                "Finish connecting in the browser that started it.",
            )
        }
        if (!store.consumeFlow(orgId, flow.id) || flow.expiresAt <= clock.now()) throw flowNotFound()
        // RFC 9207 2.4, as the MCP specification applies it: a present iss must match, and a server that advertises
        // iss must send it. On a mismatch nothing of the response is acted on or shown, error included.
        val issuerMatches = if (iss == null) !flow.issRequired else iss == flow.origin.issuer
        if (!issuerMatches) {
            throw McpOAuthException(
                ErrorKind.INVALID_REQUEST,
                "mcp_oauth_issuer_mismatch",
                "The authorization response did not come from the expected authorization server. " +
                    "Start again from the console.",
            )
        }
        if (error != null) throw denied("The authorization server did not grant access (${errorCode(error)}).")
        if (code == null || !isCode(code)) throw flowNotFound()
        val caller = current(orgId)?.takeIf { it.memberId == flow.memberId } ?: throw assignmentChanged()
        val actor = McpOAuthActor(caller.orgId, caller.memberId, caller.role.isAdmin, session)
        // Who connects must still be allowed to: the member of a per-member assignment, the owner, an admin. Checked
        // before the code is spent, and again by the store when the tokens are saved.
        val binding = relay.getServer(orgId, flow.key.serverId)?.let { bindingOf(it, flow.key) }
            ?.takeIf { manageable(actor, it) } ?: throw assignmentChanged()
        val client = client(flow.key, binding.settings, flow.origin)
        val parameters = linkedMapOf(
            "grant_type" to "authorization_code", "code" to code, "redirect_uri" to flow.redirectUri,
            "code_verifier" to flow.verifier, "resource" to flow.origin.resource,
        )
        val tokens = when (val result = remote { port.token(flow.origin.tokenEndpoint, client, parameters) }) {
            is McpTokenResult.Rejected -> {
                if (result.error == "invalid_client" && flow.origin.registration == McpClientRegistration.DYNAMIC) {
                    store.forgetRegisteredClient(orgId, flow.key.serverId)
                }
                throw denied("The authorization server refused the authorization code (${errorCode(result.error)}).")
            }
            is McpTokenResult.Issued -> result.tokens
        }
        try {
            store.saveTokens(flow.key, flow.memberId, flow.origin, tokens, clock.now())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // Never keep a live token nobody stores.
            withContext(NonCancellable) {
                revoke(binding, McpRevocable(flow.origin, tokens.accessToken, tokens.refreshToken))
            }
            throw failure
        }
        return McpAuthorizationDone(orgId, binding.serverName)
    }

    override suspend fun token(binding: McpOAuthBinding): String = acquire(binding, rejected = null)

    override suspend fun rejected(
        binding: McpOAuthBinding,
        token: String,
        challenge: McpBearerChallenge,
        retried: Boolean,
    ): String {
        if (challenge.status == FORBIDDEN) {
            val scope = challenge.scope?.takeIf { isScope(it) }
            // Step-up (MCP authorization, "Step-Up Authorization Flow"): a person reconnects with the union of the
            // scopes.
            if (challenge.error == "insufficient_scope" && scope != null && !binding.clientCredentials) {
                store.requireScope(binding.key, scope)
                throw required(
                    "This operation needs more permissions on the MCP server ($scope): " +
                        where(binding, "reconnect it to grant them"),
                )
            }
            val code = challenge.error
            val status = if (code == null) "HTTP 403" else "HTTP 403, ${errorCode(code)}"
            throw transient("The MCP server refused this operation for the connected account ($status).")
        }
        if (retried) {
            if (binding.clientCredentials) {
                throw transient("The MCP server refused the service account's token (HTTP 401).")
            }
            if (store.end(binding.key, McpConnectionStates.EXPIRED, "unauthorized")) journal(binding, "unauthorized")
            throw required("The MCP server no longer accepts this connection: " + where(binding, "connect it again"))
        }
        return acquire(binding, rejected = token)
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount", "ThrowsCount") // One branch per claim, as TeamCode's.
    private suspend fun acquire(binding: McpOAuthBinding, rejected: String?): String {
        var waited = Duration.ZERO
        while (true) {
            val now = clock.now()
            val window = McpClaimWindow(now, now + VALID_FOR, now + STILL_USABLE, timings.staleAfter)
            when (val claim = store.claim(binding.key, binding.clientCredentials, window, rejected)) {
                McpTokenClaim.NotConnected ->
                    return if (binding.clientCredentials) {
                        fetchClientCredentials(binding, null).accessToken
                    } else {
                        throw required("This MCP server needs authorization: " + where(binding, "connect it"))
                    }
                is McpTokenClaim.Unusable -> {
                    claim.ended?.let { journal(binding, it) }
                    if (binding.clientCredentials) {
                        throw transient(
                            "The authorization server refused this MCP server's client credentials. An administrator " +
                                "must check the server at ${urls.connectionsUrl}.",
                        )
                    }
                    throw required("This MCP server's authorization expired: " + where(binding, "connect it again"))
                }
                is McpTokenClaim.Ready -> return claim.accessToken
                McpTokenClaim.Wait -> {
                    if (waited >= timings.maxWait) {
                        throw transient("The MCP server's authorization is being renewed. Try again shortly.")
                    }
                    delay(WAIT_STEP)
                    waited += WAIT_STEP
                }
                is McpTokenClaim.Refresh -> return refresh(binding, claim)
            }
        }
    }

    // Each outcome of a refresh is its own answer; a failure is logged by its kind only, never its message.
    @Suppress("ThrowsCount", "CyclomaticComplexMethod", "LongMethod", "SwallowedException")
    private suspend fun refresh(binding: McpOAuthBinding, claim: McpTokenClaim.Refresh): String {
        val refreshToken = claim.refreshToken
        var failure = "timeout"
        val result = try {
            withTimeoutOrNull(timings.refresh) {
                val client = client(binding.key, binding.settings, claim.origin)
                val parameters = if (refreshToken == null) {
                    clientCredentialsParameters(binding, claim.origin)
                } else {
                    linkedMapOf(
                        "grant_type" to "refresh_token",
                        "refresh_token" to refreshToken,
                        "resource" to claim.origin.resource,
                    )
                }
                port.token(claim.origin.tokenEndpoint, client, parameters)
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) { store.abandonRefresh(binding.key, claim, null, null) }
            log(binding, "cancelled")
            throw error
        } catch (error: McpUpstreamTokenException) {
            store.abandonRefresh(binding.key, claim, null, null)
            throw error
        } catch (error: OstromException) {
            failure = error.type
            null
        } catch (error: Exception) {
            failure = error::class.simpleName ?: "error"
            null
        }
        return when (result) {
            is McpTokenResult.Issued -> {
                // A rotated refresh token is spent already: losing the new one would force a new connection.
                val saved = withContext(NonCancellable) { save(binding, claim, result.tokens) }
                log(binding, refreshOutcome(saved))
                if (saved == false) {
                    // A reconnection or a disconnection won meanwhile: this token belongs to no stored connection.
                    withContext(NonCancellable) {
                        val tokens = result.tokens
                        revoke(binding, McpRevocable(claim.origin, tokens.accessToken, tokens.refreshToken))
                    }
                    throw transient("The MCP server's connection changed during this operation. Try again.")
                }
                result.tokens.accessToken
            }
            is McpTokenResult.Rejected -> {
                val code = errorCode(result.error)
                log(binding, "rejected error=$code")
                if (refreshToken == null) {
                    if (store.abandonRefresh(binding.key, claim, McpConnectionStates.FAILED, code)) {
                        journal(binding, code)
                    }
                    throw credentialsRefused(code)
                }
                if (store.abandonRefresh(binding.key, claim, McpConnectionStates.EXPIRED, "refresh_rejected")) {
                    journal(binding, "refresh_rejected")
                }
                throw required("This MCP server's authorization expired: " + where(binding, "connect it again"))
            }
            null -> {
                log(binding, "failed cause=$failure")
                store.abandonRefresh(binding.key, claim, null, null)
                throw transient("The MCP server's authorization server could not be reached. Try again shortly.")
            }
        }
    }

    private fun credentialsRefused(code: String) = transient(
        "The authorization server refused this MCP server's client credentials ($code). An administrator " +
            "must check the server at ${urls.connectionsUrl}.",
    )

    /** True when saved, false when fenced, null when the database kept failing. */
    private suspend fun save(binding: McpOAuthBinding, claim: McpTokenClaim.Refresh, tokens: McpOAuthTokens): Boolean? {
        repeat(SAVE_ATTEMPTS) { attempt ->
            try {
                return store.completeRefresh(binding.key, claim, tokens, clock.now())
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (attempt < SAVE_ATTEMPTS - 1) delay(SAVE_BACKOFF * (attempt + 1))
            }
        }
        return null
    }

    /** A first client credentials token (or one asked for from the console): discovered, fetched and stored. */
    private suspend fun fetchClientCredentials(binding: McpOAuthBinding, connectedBy: Uuid?): McpOAuthTokens {
        val origin = upstream { clientCredentialsOrigin(binding) }
        val client = upstream { client(binding.key, binding.settings, origin) }
        val parameters = clientCredentialsParameters(binding, origin)
        val result = upstream { remote { port.token(origin.tokenEndpoint, client, parameters) } }
        log(binding, if (result is McpTokenResult.Issued) "fetched" else "rejected")
        return when (result) {
            is McpTokenResult.Rejected -> {
                val code = errorCode(result.error)
                store.end(binding.key, McpConnectionStates.FAILED, code)
                throw credentialsRefused(code)
            }
            is McpTokenResult.Issued ->
                result.tokens.also { store.saveTokens(binding.key, connectedBy, origin, it, clock.now()) }
        }
    }

    private suspend fun clientCredentialsOrigin(binding: McpOAuthBinding): McpTokenOrigin {
        val clientId = binding.settings.clientId ?: throw transient("This MCP server has no client ID.")
        val override = binding.settings.tokenEndpoint
        if (override != null) {
            return McpTokenOrigin(
                null, clientId, McpClientRegistration.PRESET,
                binding.settings.clientAuth ?: McpClientAuth.CLIENT_SECRET_BASIC, override, null, binding.endpoint,
            )
        }
        val discovery = port.discover(binding.endpoint)
        bindPreset(binding, discovery.server.issuer, clientId)
        return McpTokenOrigin(
            discovery.server.issuer, clientId, McpClientRegistration.PRESET,
            binding.settings.clientAuth ?: authFor(true, discovery.server.tokenAuthMethods),
            discovery.server.tokenEndpoint, discovery.server.revocationEndpoint, discovery.resource,
        )
    }

    private fun clientCredentialsParameters(binding: McpOAuthBinding, origin: McpTokenOrigin) =
        linkedMapOf("grant_type" to "client_credentials").apply {
            binding.settings.scope?.let { put("scope", it) }
            put("resource", origin.resource)
        }

    // The agent-facing message becomes the person's, without the cause, which never leaves the relay.
    @Suppress("ThrowsCount", "SwallowedException", "LongMethod")
    private suspend fun begin(actor: McpOAuthActor, binding: McpOAuthBinding): McpConnectResult {
        if (binding.clientCredentials) {
            try {
                fetchClientCredentials(binding, actor.memberId)
            } catch (error: McpUpstreamTokenException) {
                throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_failed", error.message)
            }
            return McpConnectResult.Connected
        }
        // The flow is bound to the browser session that starts it: the authorization server sends that browser back.
        val session = actor.browserSession
            ?: throw McpOAuthException(
                ErrorKind.FORBIDDEN,
                "browser_session_required",
                "Connect an MCP server from the console.",
            )
        val discovery = remote { port.discover(binding.endpoint) }
        val server = discovery.server
        // The client MUST verify PKCE support from the metadata and refuse to proceed without it (security
        // considerations).
        if ("S256" !in server.codeChallengeMethods) {
            throw McpOAuthException(
                ErrorKind.CONFLICT,
                "mcp_oauth_no_pkce",
                "This MCP server's authorization server does not offer PKCE with S256, which Ostrom requires.",
            )
        }
        val authorizationEndpoint = server.authorizationEndpoint
            ?: throw McpOAuthException(
                ErrorKind.UNAVAILABLE,
                "mcp_oauth_discovery",
                "This MCP server's authorization server publishes no authorization endpoint.",
            )
        val client = client(binding, server)
        val previous = store.connections(binding.orgId, listOf(binding.key))[binding.serverId to binding.subjectId]
        val scope = scope(binding, discovery, previous)
        val state = "${binding.orgId}.${randomToken()}"
        val verifier = randomToken()
        val origin = McpTokenOrigin(
            server.issuer, client.clientId, client.registration, client.auth, server.tokenEndpoint,
            server.revocationEndpoint, discovery.resource,
        )
        val now = clock.now()
        store.startFlow(
            McpOAuthFlow(
                sha256Hex(state), actor.memberId, binding.key, origin, server.issParameterSupported, urls.callbackUrl,
                scope, verifier, sha256Hex(session), now + FLOW_LIFETIME,
            ),
            now,
        )
        val parameters = linkedMapOf(
            "response_type" to "code",
            "client_id" to client.clientId,
            "redirect_uri" to urls.callbackUrl,
        )
        scope?.let { parameters["scope"] = it }
        parameters += listOf(
            "state" to state, "code_challenge" to challenge(verifier), "code_challenge_method" to "S256",
            "resource" to discovery.resource,
        )
        val query = parameters.entries.joinToString("&") { (name, value) -> "$name=${formEncode(value)}" }
        val url = authorizationEndpoint + (if ('?' in authorizationEndpoint) "&" else "?") + query
        return McpConnectResult.Redirect(McpAuthorizationStart(url, hostOf(authorizationEndpoint)))
    }

    /**
     * The client to sign in with, in the specification's order (client registration, "priority order"): the
     * administrator's client ID, Ostrom's client ID metadata document, then dynamic registration.
     */
    @Suppress("ReturnCount") // One return per kind of client, in the specification's order.
    private suspend fun client(binding: McpOAuthBinding, server: McpAuthorizationServer): McpOAuthClient {
        binding.settings.clientId?.let { clientId ->
            bindPreset(binding, server.issuer, clientId)
            val secret = clientSecret(binding.orgId, binding.settings)
            val auth = binding.settings.clientAuth ?: authFor(secret != null, server.tokenAuthMethods)
            return McpOAuthClient(clientId, secret, auth, McpClientRegistration.PRESET)
        }
        val metadata = urls.clientMetadataUrl
        if (server.clientIdMetadataDocumentSupported && metadata != null) {
            return McpOAuthClient(metadata, null, McpClientAuth.NONE, McpClientRegistration.METADATA)
        }
        if (server.registrationEndpoint == null) {
            throw McpOAuthException(
                ErrorKind.CONFLICT,
                "mcp_oauth_client_required",
                "This MCP server's authorization server offers no way for Ostrom to register. " +
                    "Register a client there " +
                    "with ${urls.callbackUrl} as redirect URI, then add the server with its client ID.",
            )
        }
        // A registered client belongs to the issuer that registered it; another issuer means registering again.
        store.registeredClient(binding.orgId, binding.serverId)
            ?.takeIf { it.issuer == server.issuer && it.client.registration == McpClientRegistration.DYNAMIC }
            ?.let { return it.client }
        val registered = remote { port.register(server, urls.callbackUrl, CLIENT_NAME) }
        store.saveRegisteredClient(binding.orgId, binding.serverId, server.issuer, registered)
        return registered
    }

    /** An administrator's client ID is bound to the first issuer it is used with; another one is refused. */
    private suspend fun bindPreset(binding: McpOAuthBinding, issuer: String, clientId: String) {
        val bound = store.registeredClient(binding.orgId, binding.serverId)
        if (bound != null && bound.client.registration == McpClientRegistration.PRESET) {
            if (bound.issuer != issuer) {
                throw McpOAuthException(
                    ErrorKind.CONFLICT,
                    "mcp_oauth_server_changed",
                    "This MCP server now names another authorization server than the one its client ID was used " +
                        "with. Add another server with a client ID for it.",
                )
            }
            return
        }
        store.saveRegisteredClient(
            binding.orgId, binding.serverId, issuer,
            McpOAuthClient(clientId, null, McpClientAuth.NONE, McpClientRegistration.PRESET),
        )
    }

    /**
     * The client that obtained tokens, with its current secret: the server's for a preset client, the registration's.
     */
    private suspend fun client(key: McpOAuthKey, settings: McpOAuthSettings, origin: McpTokenOrigin): McpOAuthClient =
        when (origin.registration) {
            McpClientRegistration.METADATA ->
                McpOAuthClient(origin.clientId, null, McpClientAuth.NONE, origin.registration)
            McpClientRegistration.PRESET -> {
                val secret = clientSecret(key.orgId, settings)
                McpOAuthClient(origin.clientId, secret, origin.clientAuth, origin.registration)
            }
            McpClientRegistration.DYNAMIC -> {
                val registered = store.registeredClient(key.orgId, key.serverId)?.client
                if (registered == null || registered.clientId != origin.clientId) {
                    throw required(
                        "This MCP server's client registration changed: " +
                            "open ${urls.connectionsUrl} to connect it again.",
                    )
                }
                registered
            }
        }

    private suspend fun clientSecret(orgId: Uuid, settings: McpOAuthSettings): String? {
        val id = settings.clientSecretId ?: return null
        val secret = revealSecrets(orgId, listOf(id))[id] ?: throw McpSecretNotFoundException()
        return secret.reveal()
    }

    private fun scope(binding: McpOAuthBinding, discovery: McpResourceDiscovery, previous: McpConnection?): String? {
        // MCP "Scope Selection Strategy": the challenge's scope, else scopes_supported; an administrator's choice
        // first.
        val base = binding.settings.scope ?: discovery.challengeScope
            ?: discovery.scopesSupported.joinToString(" ").takeIf { it.isNotBlank() }
        // Step-up: the union of what was granted and what a challenge asked for since.
        val stepUp = previous?.let { p -> p.requiredScope?.let { listOfNotNull(p.scope, it) } }.orEmpty()
        val offline = listOf(OFFLINE_ACCESS).filter { it in discovery.server.scopesSupported }
        val all = (listOfNotNull(base) + stepUp).flatMap { it.split(' ') }.plus(offline)
            .filter { it.isNotEmpty() }.distinct().joinToString(" ")
        return all.takeIf { it.isNotEmpty() && isScope(it) } ?: base
    }

    /** RFC 7009, best effort and bounded: the stored tokens are gone already. The refresh token first. */
    private suspend fun revoke(binding: McpOAuthBinding, revocable: McpRevocable) {
        val endpoint = revocable.origin.revocationEndpoint ?: return
        try {
            withTimeoutOrNull(REVOKE_TIMEOUT) {
                val client = client(binding.key, binding.settings, revocable.origin)
                val refresh = revocable.refreshToken
                if (refresh != null) {
                    port.revoke(endpoint, client, refresh, "refresh_token")
                } else {
                    port.revoke(endpoint, client, revocable.accessToken, "access_token")
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Best effort: the tokens are no longer stored.
        }
    }

    private suspend fun manageableBinding(actor: McpOAuthActor, server: String): McpOAuthBinding {
        val reached = relay.effectiveServer(actor.orgId, actor.memberId, server)
        val binding = reached?.oauthBinding(actor.memberId)
            ?: (if (actor.admin) sharedTeamServer(actor.orgId, server) else null)
            ?: throw McpOAuthException(ErrorKind.NOT_FOUND, "not_found", NOT_FOUND)
        if (!manageable(actor, binding)) {
            throw McpOAuthException(
                ErrorKind.FORBIDDEN,
                "forbidden",
                "An administrator connects this shared MCP server.",
            )
        }
        return binding
    }

    private suspend fun sharedTeamServers(orgId: Uuid): List<McpOAuthBinding> =
        relay.listServers(orgId, McpRules.MAX_SERVERS).mapNotNull { it.sharedBinding() }

    private suspend fun sharedTeamServer(orgId: Uuid, name: String): McpOAuthBinding? =
        relay.getServerByName(orgId, name)?.sharedBinding()

    private fun status(
        binding: McpOAuthBinding,
        manageable: Boolean,
        assigned: Boolean,
        connections: Map<Pair<Uuid, Uuid?>, McpConnection>,
        now: kotlin.time.Instant,
    ): McpConnectionStatus {
        val connection = connections[binding.serverId to binding.subjectId]
        return McpConnectionStatus(
            binding.serverName, binding.settings.grant, binding.shared, binding.ownerId != null, manageable, assigned,
            state(binding, connection, now), connection,
        )
    }

    private fun state(binding: McpOAuthBinding, connection: McpConnection?, now: kotlin.time.Instant) =
        if (connection == null) {
            McpConnectionStates.NEEDS_AUTHORIZATION
        } else {
            stateOf(connection, now, binding.clientCredentials)
        }

    private fun manageable(actor: McpOAuthActor, binding: McpOAuthBinding) = when {
        !binding.shared -> binding.subjectId == actor.memberId
        binding.ownerId != null -> binding.ownerId == actor.memberId
        else -> actor.admin
    }

    /** Where to connect, for an error message: the member's own page, or the administrator for a shared server. */
    private fun where(binding: McpOAuthBinding, action: String) =
        if (binding.shared && binding.ownerId == null) {
            "an administrator must $action at ${urls.connectionsUrl}, then try again."
        } else {
            "open ${urls.connectionsUrl} to $action with your account, then try again."
        }

    private suspend fun journal(binding: McpOAuthBinding, reason: String) {
        try {
            journal.reconnectRequired(binding, reason)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The journal is best effort: the connection's state already says it.
        }
    }

    /** Turns failures before any token exists into a relay failure for the agent. */
    @Suppress("SwallowedException") // Only the refusal's message goes on, never its cause.
    private suspend fun <T> upstream(block: suspend () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: McpUpstreamTokenException) {
        throw error
    } catch (error: OstromException) {
        throw transient(error.message)
    }

    /** The companion's rules, shared with the other layers. */
    companion object {
        /** The name Ostrom registers with. */
        const val CLIENT_NAME: String = "Ostrom"

        /** A pending authorization lives ten minutes, as the best practices suggest for `state`. */
        val FLOW_LIFETIME: Duration = 10.minutes

        /** The person of a callback that came without a browser session: nobody. */
        val NOBODY: suspend (Uuid) -> Caller? = { null }

        private const val NOT_FOUND = "This MCP server is not assigned to you or does not use OAuth."
        private const val FORBIDDEN = 403
        private const val MAX_CODE = 4096
        private const val SAVE_ATTEMPTS = 3
        private const val TOKEN_BYTES = 32
        private const val OFFLINE_ACCESS = "offline_access"
        private val VALID_FOR = 1.minutes
        private val STILL_USABLE = 10.seconds
        private val WAIT_STEP = 100.milliseconds
        private val SAVE_BACKOFF = 200.milliseconds
        private val REVOKE_TIMEOUT = 10.seconds
        private val STATE = Regex("[0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}")
        private val ERROR_CODE = Regex("[a-z_]{1,64}")
        private val SCOPE_TOKEN = Regex("[\\x21\\x23-\\x5B\\x5D-\\x7E]+")
        private const val MAX_SCOPE = 1024
        private val BASE64_URL = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /** The state to show: a sign-in whose access token is spent without a refresh token is expired. */
        fun stateOf(connection: McpConnection, now: kotlin.time.Instant, refetchable: Boolean): String {
            val spent = (connection.expiresAt ?: kotlin.time.Instant.DISTANT_FUTURE) <= now
            val ended = !refetchable && !connection.refreshable && spent
            return if (connection.state == McpConnectionStates.CONNECTED && ended) {
                McpConnectionStates.EXPIRED
            } else {
                connection.state
            }
        }

        /** An authorization server's `error` code when it is a plain token; never its description. */
        fun errorCode(value: String): String = value.takeIf { ERROR_CODE.matches(it) } ?: "error"

        /** RFC 6749 scope tokens (NQCHAR), separated by single spaces, at most 1024 characters. */
        fun isScope(value: String): Boolean =
            value.length <= MAX_SCOPE && value.split(' ').all { SCOPE_TOKEN.matches(it) }

        /** With a secret: basic when the server allows it (OAuth 2.1 requires servers to), else post. */
        fun authFor(hasSecret: Boolean, methods: List<String>): McpClientAuth = when {
            !hasSecret -> McpClientAuth.NONE
            methods.isEmpty() || McpClientAuth.CLIENT_SECRET_BASIC.wire in methods -> McpClientAuth.CLIENT_SECRET_BASIC
            McpClientAuth.CLIENT_SECRET_POST.wire in methods -> McpClientAuth.CLIENT_SECRET_POST
            else -> McpClientAuth.CLIENT_SECRET_BASIC
        }

        /** The SHA-256 of a text, in lowercase hexadecimal. */
        suspend fun sha256Hex(text: String): String = sha256(text.encodeToByteArray())
            .joinToString("") { (it.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0') }

        /** The PKCE S256 challenge of a verifier. */
        suspend fun challenge(verifier: String): String = BASE64_URL.encode(sha256(verifier.encodeToByteArray()))

        /** `application/x-www-form-urlencoded` encoding of one value (RFC 3986 unreserved kept). */
        fun formEncode(value: String): String = buildString {
            for (byte in value.encodeToByteArray()) {
                val c = byte.toInt() and BYTE_MASK
                if (c.toChar().isLetterOrDigit() && c < ASCII || c.toChar() in "-._~") {
                    append(c.toChar())
                } else {
                    append('%').append(HEX[c shr NIBBLE]).append(HEX[c and NIBBLE_MASK])
                }
            }
        }

        /** The host of an HTTPS URL, as shown to the person. */
        fun hostOf(url: String): String =
            url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfterLast('@').let { authority ->
                    if (authority.startsWith("[")) {
                        authority.substringBefore(']') + "]"
                    } else {
                        authority.substringBefore(':')
                    }
                }

        private suspend fun sha256(bytes: ByteArray): ByteArray =
            CryptographyProvider.Default.get(SHA256).hasher().hash(bytes)

        private fun randomToken(): String = BASE64_URL.encode(CryptographyRandom.nextBytes(TOKEN_BYTES))

        /** Compares two texts in a time that does not depend on where they differ. */
        internal fun sameText(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var difference = 0
            for (index in a.indices) difference = difference or (a[index].code xor b[index].code)
            return difference == 0
        }

        /** An authorization code Ostrom forwards: bounded, without spaces or control characters. */
        private fun isCode(code: String) =
            code.length in 1..MAX_CODE && code.none { it.isWhitespace() || it.isISOControl() }

        /** Network failures become a retryable 503 without the server's answer. */
        @Suppress("SwallowedException") // Only the message goes on, never the cause, which may name what was sent.
        internal suspend fun <T> remote(block: suspend () -> T): T = try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: OstromException) {
            throw error
        } catch (error: McpUpstreamTokenException) {
            throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_unreachable", error.message)
        } catch (_: Exception) {
            throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_unreachable", UNREACHABLE)
        }

        private const val UNREACHABLE = "The authorization server could not be reached. Try again."
        private const val BYTE_MASK = 0xff
        private const val ASCII = 0x80
        private const val NIBBLE = 4
        private const val NIBBLE_MASK = 0x0f
        private const val HEX = "0123456789ABCDEF"
        private const val HEX_RADIX = 16

        private fun flowNotFound() = McpOAuthException(
            ErrorKind.NOT_FOUND,
            "mcp_oauth_flow_not_found",
            "This authorization expired or was already used. Start again from the console.",
        )

        private fun denied(message: String) =
            McpOAuthException(ErrorKind.INVALID_REQUEST, "mcp_oauth_denied", "$message Start again from the console.")

        private fun assignmentChanged() = McpOAuthException(
            ErrorKind.CONFLICT,
            "mcp_oauth_assignment_changed",
            "This MCP server's assignment or your access changed while you were connecting it. " +
                "Start again from the console.",
        )

        private fun required(message: String) = McpUpstreamTokenException(message, authorizationRequired = true)

        private fun transient(message: String) = McpUpstreamTokenException(message, authorizationRequired = false)

        /** The log outcome of a refresh: saved, its save abandoned after retries, or fenced by a newer connection. */
        private fun refreshOutcome(saved: Boolean?) = when (saved) {
            true -> "refreshed"
            null -> "refreshed_unsaved"
            false -> "refreshed_fenced"
        }
    }
}

/** The assignment change exception, for the repository. */
fun mcpOAuthAssignmentChanged(): McpOAuthException = McpOAuthException(
    ErrorKind.CONFLICT,
    "mcp_oauth_assignment_changed",
    "This MCP server's assignment or your access changed while you were connecting it. Start again from the console.",
)

/**
 * Whose OAuth tokens a member's operation on this server uses, or null for a server without OAuth: the member's own
 * for a per-member server, the server's single connection for a shared one.
 *
 * @param memberId The member.
 */
@Suppress("ReturnCount") // Each server that is not an OAuth HTTPS one has none.
fun EffectiveServer.oauthBinding(memberId: Uuid): McpOAuthBinding? {
    val settings = server.oauth ?: return null
    val endpoint = server.url ?: return null
    val member = server.sharing == McpSharing.PER_MEMBER
    return McpOAuthBinding(
        server.orgId, server.id, server.name, endpoint, settings,
        subjectId = if (member) memberId else null,
        assignedAt = if (member) assignment.assignedAt else null,
        ownerId = server.ownerMemberId,
    )
}

/** The binding of a shared team server with OAuth, which an administrator connects; null for any other server. */
@Suppress("ReturnCount") // Each server that is not a shared OAuth HTTPS one has none.
fun McpServer.sharedBinding(): McpOAuthBinding? {
    val settings = oauth ?: return null
    val endpoint = url ?: return null
    if (sharing != McpSharing.SHARED || personal) return null
    return McpOAuthBinding(orgId, id, name, endpoint, settings)
}

/** The binding a stored key names on [server], or null when the server no longer matches it. */
@Suppress("ReturnCount") // Each change of the server since the key was made ends it.
internal fun bindingOf(server: McpServer, key: McpOAuthKey): McpOAuthBinding? {
    val settings = server.oauth ?: return null
    val endpoint = server.url ?: return null
    val member = server.sharing == McpSharing.PER_MEMBER
    if (member != (key.subjectId != null)) return null
    return McpOAuthBinding(
        server.orgId, server.id, server.name, endpoint, settings, key.subjectId, key.assignedAt, server.ownerMemberId,
    )
}
