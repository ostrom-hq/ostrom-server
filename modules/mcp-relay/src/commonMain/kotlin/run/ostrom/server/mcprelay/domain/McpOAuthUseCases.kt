// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.domain

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.secrets.domain.Caller

/** The caller's OAuth servers and, for an administrator, every shared team server with OAuth (`mcp.oauth.v1`). */
interface ListMcpConnectionsUseCase {
    /** Lists them: the caller's first, by name. */
    suspend operator fun invoke(actor: McpOAuthActor): List<McpConnectionStatus>
}

/** Connects an OAuth server: a sign-in to start in the browser, or a service account's token fetched at once. */
interface ConnectMcpServerUseCase {
    /** Connects [server]. @throws McpOAuthException When the caller may not, or the flow cannot start. */
    suspend operator fun invoke(actor: McpOAuthActor, server: String): McpConnectResult
}

/** Disconnects an OAuth server, revoking its tokens at the authorization server, best effort. */
interface DisconnectMcpServerUseCase {
    /**
     * Disconnects [server].
     *
     * @return Whether it had a connection.
     * @throws McpOAuthException When the caller may not.
     */
    suspend operator fun invoke(actor: McpOAuthActor, server: String): Boolean
}

/** Finishes a sign-in: the authorization server's redirect back. */
interface CompleteMcpAuthorizationUseCase {
    /**
     * Finishes it.
     *
     * @param session The browser session the redirect came with.
     * @param current The person of that session in the flow's organization, as it knows them now.
     * @return The organization and the server's name.
     */
    @Suppress("LongParameterList") // The redirect's four parameters, the browser session and the person.
    suspend operator fun invoke(
        state: String?,
        code: String?,
        iss: String?,
        error: String?,
        session: String?,
        current: suspend (kotlin.uuid.Uuid) -> Caller?,
    ): McpAuthorizationDone
}

/** [ListMcpConnectionsUseCase] through [McpOAuthService]. */
class ListMcpConnectionsUseCaseImpl(private val oauth: McpOAuthService) : ListMcpConnectionsUseCase {
    override suspend fun invoke(actor: McpOAuthActor): List<McpConnectionStatus> = oauth.statuses(actor)
}

/** [ConnectMcpServerUseCase] through [McpOAuthService]. */
class ConnectMcpServerUseCaseImpl(private val oauth: McpOAuthService) : ConnectMcpServerUseCase {
    override suspend fun invoke(actor: McpOAuthActor, server: String): McpConnectResult = oauth.connect(actor, server)
}

/** [DisconnectMcpServerUseCase] through [McpOAuthService]. */
class DisconnectMcpServerUseCaseImpl(private val oauth: McpOAuthService) : DisconnectMcpServerUseCase {
    override suspend fun invoke(actor: McpOAuthActor, server: String): Boolean = oauth.disconnect(actor, server)
}

/** [CompleteMcpAuthorizationUseCase] through [McpOAuthService]. */
class CompleteMcpAuthorizationUseCaseImpl(private val oauth: McpOAuthService) : CompleteMcpAuthorizationUseCase {
    override suspend fun invoke(
        state: String?,
        code: String?,
        iss: String?,
        error: String?,
        session: String?,
        current: suspend (kotlin.uuid.Uuid) -> Caller?,
    ): McpAuthorizationDone = oauth.complete(state, code, iss, error, session, current)
}

/**
 * [McpOAuthJournal] on the organization's audit log: `mcp.oauth.reconnect_required`, written by the relay (a service,
 * not a person), its subject the server, with the reason and, for a per-member server, the member. Never a token.
 *
 * @param audit The organization's audit log.
 */
class McpOAuthAuditJournal(private val audit: OrgAuditTrail) : McpOAuthJournal {
    override suspend fun reconnectRequired(binding: McpOAuthBinding, reason: String) {
        val details = listOfNotNull("reason" to reason, binding.subjectId?.let { "member" to it.toString() }).toMap()
        audit.record(OrgAuditRecord(binding.orgId, MCP_RELAY_ACTOR, EVENT, "mcp_server", binding.serverName, details))
    }

    /** The event. */
    companion object {
        /** The event's name. */
        const val EVENT: String = "mcp.oauth.reconnect_required"
    }
}

/** Who writes the relay's own journal entries: the relay, a service and not a person. */
val MCP_RELAY_ACTOR: AuthenticatedPrincipal = AuthenticatedPrincipal("mcp-relay", PrincipalKind.SERVICE, emptySet())
