// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Persistence of the OAuth clients, pending authorizations and tokens of MCP servers (docs/mcp-oauth.md). Tokens,
 * client secrets and verifiers are sealed at rest and bound to their row; every read is in its organization, by
 * primary key or by the keys asked for.
 */
@Suppress("TooManyFunctions") // One port for the module's OAuth storage, as TeamCode's McpOAuthStore.
interface McpOAuthRepository {
    /** The client used with a server's authorization server, bound to its issuer; null when there is none. */
    suspend fun registeredClient(orgId: Uuid, serverId: Uuid): McpRegisteredClient?

    /** Replaces the server's client: one per server, bound to [issuer]. A preset client keeps no secret here. */
    suspend fun saveRegisteredClient(orgId: Uuid, serverId: Uuid, issuer: String, client: McpOAuthClient)

    /** Drops a registered client the authorization server no longer accepts, so the next connection registers again. */
    suspend fun forgetRegisteredClient(orgId: Uuid, serverId: Uuid)

    /**
     * Replaces the member's pending flow for this server and purges the organization's expired ones, so the table keeps
     * only live flows without a job across organizations.
     */
    suspend fun startFlow(flow: McpOAuthFlow, now: Instant)

    /** A pending flow by the SHA-256 of its `state`; null when there is none or it cannot be read. */
    suspend fun flow(orgId: Uuid, id: String): McpOAuthFlow?

    /** Deletes the flow; false when another request already consumed it. */
    suspend fun consumeFlow(orgId: Uuid, id: String): Boolean

    /**
     * Stores the tokens of [key], replacing earlier ones, if it still stands: the server still uses OAuth with the same
     * sharing, and for a per-member server the member's assignment is still the one made at [McpOAuthKey.assignedAt].
     *
     * @throws McpOAuthException `mcp_oauth_assignment_changed` (409) otherwise.
     */
    suspend fun saveTokens(
        key: McpOAuthKey,
        connectedBy: Uuid?,
        origin: McpTokenOrigin,
        tokens: McpOAuthTokens,
        now: Instant,
    )

    /** The connections of these keys, in one read; a per-member row of another assignment is absent. */
    suspend fun connections(orgId: Uuid, keys: Collection<McpOAuthKey>): Map<Pair<Uuid, Uuid?>, McpConnection>

    /**
     * The token when it stays valid past the window's `validUntil`; otherwise the right to refresh it, committed before
     * the authorization server is called so two replicas never spend the same refresh token. An owner silent for the
     * window's `staleAfter` is taken over. While another caller refreshes, a token valid past `usableUntil` is
     * returned. With [rejected], the upstream refused that token: a different stored token is returned, otherwise a
     * refresh. [refetchable] (client credentials) refreshes without a refresh token: the caller fetches a new one.
     */
    suspend fun claim(key: McpOAuthKey, refetchable: Boolean, window: McpClaimWindow, rejected: String?): McpTokenClaim

    /**
     * Saves refreshed tokens if [claim] still owns the refresh. A refresh without a new refresh token keeps the old.
     */
    suspend fun completeRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        tokens: McpOAuthTokens,
        now: Instant,
    ): Boolean

    /**
     * Ends an owned refresh: with a [state], the connection ends; otherwise the tokens stay for a later try.
     *
     * @return Whether the connection ended.
     */
    suspend fun abandonRefresh(
        key: McpOAuthKey,
        claim: McpTokenClaim.Refresh,
        state: String?,
        failure: String?,
    ): Boolean

    /**
     * Ends a connected connection without an owned refresh (a second upstream 401, refused client credentials).
     *
     * @return Whether it was connected and has ended.
     */
    suspend fun end(key: McpOAuthKey, state: String, failure: String): Boolean

    /** Adds the scopes a `403 insufficient_scope` asked for, requested at the next connection (step-up). */
    suspend fun requireScope(key: McpOAuthKey, scope: String)

    /** Deletes the connection and the subject's pending flows; returns its tokens for a best-effort revocation. */
    suspend fun remove(key: McpOAuthKey): McpRevocable?
}

/** Writes the end of a connection nobody asked for to the organization's journal (`mcp.oauth.reconnect_required`). */
fun interface McpOAuthJournal {
    /**
     * Records it: from here the server answers with an authorization error until someone connects it again.
     *
     * @param binding The server and subject.
     * @param reason Why: `refresh_rejected`, `no_refresh_token`, `unauthorized`, `unreadable` or an OAuth error code.
     */
    suspend fun reconnectRequired(binding: McpOAuthBinding, reason: String)
}
