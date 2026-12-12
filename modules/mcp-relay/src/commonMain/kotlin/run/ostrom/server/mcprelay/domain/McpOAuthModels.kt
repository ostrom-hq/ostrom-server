// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

// OAuth between the relay and the upstream MCP servers that ask for it (docs/mcp-oauth.md, TeamCode 1.8.4 #294):
// what the domain knows of authorization servers, clients, pending sign-ins and tokens. No type here prints a token,
// a secret or a verifier.

/** How an OAuth MCP server obtains its tokens. [wire] is the API and stored value. */
enum class McpOAuthGrant(val wire: String) {
    /** A person signs in from the console: each member for a per-member server, an administrator for a shared one. */
    AUTHORIZATION_CODE("authorization_code"),

    /** A service account: the relay exchanges the client ID and secret for a token, with no browser. */
    CLIENT_CREDENTIALS("client_credentials"),
    ;

    /** Lookup by wire value. */
    companion object {
        /** The grant named [wire], or null for a value this version does not know. */
        fun of(wire: String): McpOAuthGrant? = entries.firstOrNull { it.wire == wire }
    }
}

/** How Ostrom authenticates to a token endpoint (RFC 6749 2.3.1, OAuth 2.1 2.4.1). */
enum class McpClientAuth(val wire: String) {
    NONE("none"),
    CLIENT_SECRET_BASIC("client_secret_basic"),
    CLIENT_SECRET_POST("client_secret_post"),
    ;

    /** Lookup by wire value. */
    companion object {
        /** The method named [wire], or null for a value this version does not know. */
        fun of(wire: String): McpClientAuth? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The OAuth setup of an HTTPS server, fixed at creation like its URL (only [clientSecretId] may change). Not secret:
 * administrators read it. Everything else (the authorization server, its endpoints, the scopes it offers, the client
 * registration) is discovered from the MCP server.
 *
 * @property grant How tokens are obtained.
 * @property clientId A client the administrator registered with the authorization server; required for client
 *   credentials.
 * @property clientSecretId The secret holding that client's secret (an org secret, or the owner's personal one for a
 *   personal server), never sent to the MCP server.
 * @property scope Space-separated scopes to request instead of those the server advertises.
 * @property tokenEndpoint Client credentials only: the token URL of a server that publishes no metadata.
 * @property clientAuth How to authenticate to the token endpoint; chosen from the metadata when null.
 */
data class McpOAuthSettings(
    val grant: McpOAuthGrant,
    val clientId: String? = null,
    val clientSecretId: Uuid? = null,
    val scope: String? = null,
    val tokenEndpoint: String? = null,
    val clientAuth: McpClientAuth? = null,
)

/** The connection states of an OAuth server. An open list: clients show an unknown value as is. */
object McpConnectionStates {
    /** Tokens are stored and usable. */
    const val CONNECTED: String = "connected"

    /** Never connected, disconnected, or connected for an assignment that has since changed. */
    const val NEEDS_AUTHORIZATION: String = "needs_authorization"

    /** The tokens are spent: the refresh token was refused or missing. Someone connects again. */
    const val EXPIRED: String = "expired"

    /** Client credentials the authorization server refused. An administrator fixes the server. */
    const val FAILED: String = "failed"
}

/**
 * Tokens from a token endpoint.
 *
 * @property accessToken The access token.
 * @property refreshToken The refresh token, when one was issued.
 * @property expiresAt When the access token expires, null when the server did not say.
 * @property scope The scopes granted, when the server said.
 */
class McpOAuthTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAt: Instant?,
    val scope: String?,
) {
    override fun toString(): String = "McpOAuthTokens([REDACTED], expiresAt=$expiresAt, scope=$scope)"
}

/**
 * What an authorization server's metadata says (RFC 8414, OpenID Connect discovery), validated by the adapter.
 *
 * @property issuer Its issuer, identical to the one the metadata was fetched for.
 * @property authorizationEndpoint Where a person signs in; null for a server that only issues tokens.
 * @property tokenEndpoint Where codes, refresh tokens and client credentials are exchanged.
 * @property registrationEndpoint Dynamic client registration (RFC 7591), when offered.
 * @property revocationEndpoint Token revocation (RFC 7009), when offered.
 * @property scopesSupported The scopes it lists.
 * @property codeChallengeMethods The PKCE methods it lists.
 * @property tokenAuthMethods The client authentication methods of its token endpoint.
 * @property clientIdMetadataDocumentSupported Whether it accepts a client ID metadata document.
 * @property issParameterSupported Whether it sends `iss` in its authorization responses (RFC 9207).
 */
data class McpAuthorizationServer(
    val issuer: String,
    val authorizationEndpoint: String?,
    val tokenEndpoint: String,
    val registrationEndpoint: String?,
    val revocationEndpoint: String?,
    val scopesSupported: List<String>,
    val codeChallengeMethods: List<String>,
    val tokenAuthMethods: List<String>,
    val clientIdMetadataDocumentSupported: Boolean,
    val issParameterSupported: Boolean,
)

/**
 * Discovery for one MCP endpoint (RFC 9728 then RFC 8414).
 *
 * @property resource The resource to name in every request.
 * @property challengeScope The scopes the server's `401` challenge asked for.
 * @property scopesSupported The scopes its resource metadata lists.
 * @property server Its authorization server.
 */
data class McpResourceDiscovery(
    val resource: String,
    val challengeScope: String?,
    val scopesSupported: List<String>,
    val server: McpAuthorizationServer,
)

/** How a client identity was obtained, stored with the tokens it obtained. */
enum class McpClientRegistration(val wire: String) {
    /** The administrator's client ID (and secret) on the server. */
    PRESET("preset"),

    /** Ostrom's client ID metadata document: the client ID is its URL. */
    METADATA("metadata"),

    /** Dynamic client registration (RFC 7591), kept per server and issuer. */
    DYNAMIC("dynamic"),
    ;

    /** Lookup by wire value. */
    companion object {
        /** The registration named [wire], or null. */
        fun of(wire: String): McpClientRegistration? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A client identity with an authorization server.
 *
 * @property clientId Its ID.
 * @property secret Its secret; null for a public client.
 * @property auth How it authenticates to the token endpoint.
 * @property registration How it was obtained.
 */
class McpOAuthClient(
    val clientId: String,
    val secret: String?,
    val auth: McpClientAuth,
    val registration: McpClientRegistration,
) {
    override fun toString(): String = "McpOAuthClient($clientId, ${registration.wire}, ${auth.wire}, " +
        "secret=${if (secret == null) "none" else "[REDACTED]"})"
}

/**
 * A client bound to the issuer it was registered with or first used with.
 *
 * @property issuer The issuer.
 * @property client The client.
 */
class McpRegisteredClient(val issuer: String, val client: McpOAuthClient)

/** A token endpoint's answer: tokens, or a definitive refusal with its OAuth `error` code (never its description). */
sealed interface McpTokenResult {
    /** @property tokens The tokens issued. */
    class Issued(val tokens: McpOAuthTokens) : McpTokenResult

    /** @property error The OAuth `error` code, when it is a plain token, else `error`. */
    class Rejected(val error: String) : McpTokenResult
}

/**
 * The Bearer challenge of an upstream refusal.
 *
 * @property status 401 or 403.
 * @property error Its `error` parameter.
 * @property scope Its `scope` parameter.
 * @property resourceMetadata Its `resource_metadata` parameter.
 */
data class McpBearerChallenge(val status: Int, val error: String?, val scope: String?, val resourceMetadata: String?)

/**
 * The OAuth side of the network: discovery, registration, token, revocation. Every URL must be HTTPS and pass the
 * relay's address checks, answers are bounded, and no response body ever reaches an error message.
 */
interface McpOAuthPort {
    /**
     * Discovers the authorization server of an MCP endpoint.
     *
     * @throws McpOAuthException `mcp_oauth_discovery` when it cannot be discovered, `mcp_oauth_unreachable` when a
     *   server does not answer.
     */
    suspend fun discover(endpoint: String): McpResourceDiscovery

    /** Dynamic client registration (RFC 7591) with [redirectUri] as the only redirect URI. */
    suspend fun register(server: McpAuthorizationServer, redirectUri: String, clientName: String): McpOAuthClient

    /** Throws when the token endpoint could not answer; [McpTokenResult.Rejected] only for an OAuth error answer. */
    suspend fun token(tokenEndpoint: String, client: McpOAuthClient, parameters: Map<String, String>): McpTokenResult

    /** RFC 7009, best effort: never throws for the server's answer. */
    suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String)
}

/**
 * Whose tokens an operation uses: the member's own for a per-member server ([subjectId] the member, [assignedAt] the
 * assignment the tokens must have been made for), the server's single connection for a shared one ([subjectId] and
 * [assignedAt] null). [ownerId] is the owner of a personal server, who connects it.
 *
 * @property orgId The organization.
 * @property serverId The server.
 * @property serverName Its name.
 * @property endpoint Its HTTPS endpoint.
 * @property settings Its OAuth setup.
 * @property subjectId The member, for a per-member server.
 * @property assignedAt The member's assignment time, for a per-member server.
 * @property ownerId The owner of a personal server.
 */
data class McpOAuthBinding(
    val orgId: Uuid,
    val serverId: Uuid,
    val serverName: String,
    val endpoint: String,
    val settings: McpOAuthSettings,
    val subjectId: Uuid? = null,
    val assignedAt: Instant? = null,
    val ownerId: Uuid? = null,
) {
    /** Whether one connection serves everyone assigned. */
    val shared: Boolean get() = subjectId == null

    /** Whether it is a service account. */
    val clientCredentials: Boolean get() = settings.grant == McpOAuthGrant.CLIENT_CREDENTIALS

    /** Its tokens' key. */
    val key: McpOAuthKey get() = McpOAuthKey(orgId, serverId, subjectId, assignedAt)
}

/**
 * Which stored tokens: a server and a subject, with the assignment they belong to.
 *
 * @property orgId The organization.
 * @property serverId The server.
 * @property subjectId The member of a per-member server, null for a shared one.
 * @property assignedAt The per-member assignment the tokens belong to, null for a shared server.
 */
data class McpOAuthKey(val orgId: Uuid, val serverId: Uuid, val subjectId: Uuid?, val assignedAt: Instant?)

/**
 * Where tokens came from, stored with them so a refresh goes to the same issuer, endpoint and client.
 *
 * @property issuer The issuer, null for a token endpoint an administrator named.
 * @property clientId The client.
 * @property registration How the client was obtained.
 * @property clientAuth How it authenticates.
 * @property tokenEndpoint The token endpoint.
 * @property revocationEndpoint The revocation endpoint, when offered.
 * @property resource The resource the tokens were issued for.
 */
data class McpTokenOrigin(
    val issuer: String?,
    val clientId: String,
    val registration: McpClientRegistration,
    val clientAuth: McpClientAuth,
    val tokenEndpoint: String,
    val revocationEndpoint: String?,
    val resource: String,
)

/**
 * A pending authorization: what the callback needs to finish it.
 *
 * @property id The SHA-256 of `state`, never `state` itself.
 * @property memberId The member who started it.
 * @property key Whose tokens it obtains.
 * @property origin The issuer and client it was started with.
 * @property issRequired Whether the issuer advertises `iss` (then it must come back).
 * @property redirectUri The redirect URI sent.
 * @property scope The scopes asked for.
 * @property verifier The PKCE verifier.
 * @property browserHash The SHA-256 of the browser session that started it.
 * @property expiresAt Ten minutes after it started.
 */
@Suppress("LongParameterList") // Everything the callback checks and sends, stored at the start.
class McpOAuthFlow(
    val id: String,
    val memberId: Uuid,
    val key: McpOAuthKey,
    val origin: McpTokenOrigin,
    val issRequired: Boolean,
    val redirectUri: String,
    val scope: String?,
    val verifier: String,
    val browserHash: String,
    val expiresAt: Instant,
) {
    override fun toString(): String = "McpOAuthFlow(${key.serverId}, subject=${key.subjectId}, [REDACTED])"
}

/**
 * The metadata of one connection: never a token.
 *
 * @property serverId The server.
 * @property subjectId The member of a per-member server, null for a shared one.
 * @property state Its state ([McpConnectionStates]).
 * @property failure The last failure code.
 * @property scope The scopes granted.
 * @property requiredScope The scopes a `403 insufficient_scope` asked for since.
 * @property expiresAt When the access token expires.
 * @property refreshable Whether a refresh token is stored.
 * @property connectedAt When it was connected.
 * @property assignedAt The assignment it was made for.
 */
data class McpConnection(
    val serverId: Uuid,
    val subjectId: Uuid?,
    val state: String,
    val failure: String?,
    val scope: String?,
    val requiredScope: String?,
    val expiresAt: Instant?,
    val refreshable: Boolean,
    val connectedAt: Instant,
    val assignedAt: Instant?,
)

/** The current token of a connection, or the right to refresh it (see [McpOAuthRepository.claim]). */
sealed interface McpTokenClaim {
    /** No tokens for this assignment. */
    data object NotConnected : McpTokenClaim

    /**
     * Stored but no longer usable: [state] is expired or failed. [ended] names why when this very claim ended it (a
     * token that no longer opens, nothing left to refresh with), so that the end is journaled once.
     */
    class Unusable(val state: String, val ended: String? = null) : McpTokenClaim

    /** Another replica is refreshing; ask again shortly. */
    data object Wait : McpTokenClaim

    /** A token to use. */
    class Ready(val accessToken: String, val origin: McpTokenOrigin) : McpTokenClaim {
        override fun toString(): String = "Ready([REDACTED])"
    }

    /** This caller owns the refresh; [startedAt] and [tokenVersion] fence its write. */
    class Refresh(
        val accessToken: String,
        val refreshToken: String?,
        val origin: McpTokenOrigin,
        val scope: String?,
        val tokenVersion: Int,
        val startedAt: Instant,
    ) : McpTokenClaim {
        override fun toString(): String = "Refresh([REDACTED])"
    }
}

/**
 * Tokens to revoke at the authorization server after a disconnection.
 *
 * @property origin Where they came from.
 * @property accessToken The access token.
 * @property refreshToken The refresh token.
 */
class McpRevocable(val origin: McpTokenOrigin, val accessToken: String, val refreshToken: String?) {
    override fun toString(): String = "McpRevocable([REDACTED])"
}

/**
 * The times a claim decides by.
 *
 * @property now The database's time.
 * @property validUntil A token valid past this is used as is.
 * @property usableUntil While another caller refreshes, a token valid past this is still handed out.
 * @property staleAfter A refresh owner silent this long is taken over.
 */
data class McpClaimWindow(
    val now: Instant,
    val validUntil: Instant,
    val usableUntil: Instant,
    val staleAfter: kotlin.time.Duration,
)

/** The browser leg of an authorization: the URL to send the person to and its host. */
class McpAuthorizationStart(val authorizationUrl: String, val host: String) {
    override fun toString(): String = "McpAuthorizationStart($host, [REDACTED])"
}

/** What a connection attempt produced: a browser leg for a sign-in, or nothing more to do for client credentials. */
sealed interface McpConnectResult {
    /** @property start Where to send the person. */
    class Redirect(val start: McpAuthorizationStart) : McpConnectResult

    /** A service account's token was fetched. */
    data object Connected : McpConnectResult
}

/**
 * One OAuth server as the connections page shows it.
 *
 * @property server Its name.
 * @property grant Its grant.
 * @property shared Whether one connection serves everyone assigned.
 * @property personal Whether it is a member's own server.
 * @property manageable Whether the viewer may connect or disconnect it.
 * @property assigned Whether the viewer reaches it; otherwise a shared team server an administrator manages.
 * @property state Its state to show.
 * @property connection Its stored connection.
 */
data class McpConnectionStatus(
    val server: String,
    val grant: McpOAuthGrant,
    val shared: Boolean,
    val personal: Boolean,
    val manageable: Boolean,
    val assigned: Boolean,
    val state: String,
    val connection: McpConnection?,
)

/**
 * The relay's source of upstream OAuth tokens, asked at each operation.
 */
interface McpUpstreamTokens {
    /**
     * The access token to send to [binding]'s server, refreshed first when it expires within a minute.
     *
     * @throws McpUpstreamTokenException when nobody connected it, its tokens are spent, or the authorization server
     *   cannot be reached and no token is left.
     */
    suspend fun token(binding: McpOAuthBinding): String

    /**
     * The upstream refused [token] with [challenge]. On a first 401, returns a refreshed token to retry with once; on
     * a second one ([retried]) or a 403, ends or annotates the connection and throws.
     *
     * @throws McpUpstreamTokenException always, except to retry.
     */
    suspend fun rejected(
        binding: McpOAuthBinding,
        token: String,
        challenge: McpBearerChallenge,
        retried: Boolean,
    ): String
}

/**
 * Why no token could be had for an operation. The message is the agent's.
 *
 * @property message What the agent is told.
 * @property authorizationRequired Whether someone must connect the server (a tool error naming where; a JSON-RPC
 *   `-32010` on `tools/list`), rather than a transient failure.
 */
class McpUpstreamTokenException(override val message: String, val authorizationRequired: Boolean) : Exception(message)

/**
 * Who asks to connect or disconnect: a person of the organization.
 *
 * @property orgId The organization.
 * @property memberId The member.
 * @property admin Whether they administer it.
 * @property browserSession The browser session they act from (hashed into a flow), null for another credential.
 */
data class McpOAuthActor(val orgId: Uuid, val memberId: Uuid, val admin: Boolean, val browserSession: String?)

/**
 * A finished sign-in.
 *
 * @property orgId The organization of the flow.
 * @property server The server's name.
 */
data class McpAuthorizationDone(val orgId: Uuid, val server: String)
