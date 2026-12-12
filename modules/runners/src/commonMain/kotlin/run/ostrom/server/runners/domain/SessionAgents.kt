// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import run.ostrom.server.kernel.auth.AgentMembers
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import kotlin.uuid.Uuid

/**
 * The scope with which a session's agent reads the directory, writes to other sessions and asks to start one
 * (TeamCode's `sessions` scope of the execution credential). An agent token is issued with it; one issued before it
 * existed is refused (`credential_scope`) until its session starts again.
 */
const val SESSIONS_SESSION_SCOPE = "sessions:session"

/**
 * A session's agent: the member its launch acts for, and the session it runs in.
 *
 * @property caller The member who launched it, never an administrator here.
 * @property sessionId Its session: the cloud session of a cloud session's launch, the local session of an
 *   `ostrom <agent>` launch.
 */
data class SessionAgent(val caller: Caller, val sessionId: Uuid)

/** A credential that may not act as a session's agent: 403 `credential_scope`, TeamCode's. */
class SessionCredentialScopeException(message: String) :
    OstromException(ErrorKind.FORBIDDEN, message, "credential_scope")

/** Reads an agent token as the session it runs in. */
interface SessionAgents {
    /**
     * Resolves an agent token ([PrincipalKind.AGENT]) into its session.
     *
     * @param principal The principal.
     *
     * @return The agent.
     *
     * @throws SessionCredentialScopeException When the principal is no agent token, holds no [SESSIONS_SESSION_SCOPE],
     *   its launch is no longer live, or it runs in no session of the organization.
     */
    suspend fun resolve(principal: AuthenticatedPrincipal): SessionAgent
}

/**
 * [SessionAgents] on the launches module's reading of an agent token ([AgentMembers], the one the gates, the waits
 * and the artifacts use) and the sessions: a cloud session's launch runs in its cloud session, an `ostrom <agent>`
 * launch in the local session opened for it. Without the launches module, no agent token is anyone here.
 *
 * @param agents Reads an agent token, or null when no module binds it.
 * @param repository The sessions, for a launch's local session.
 */
class SessionAgentsImpl(
    private val agents: AgentMembers?,
    private val repository: CloudSessionsRepository,
) : SessionAgents {
    override suspend fun resolve(principal: AuthenticatedPrincipal): SessionAgent {
        if (principal.kind != PrincipalKind.AGENT) throw SessionCredentialScopeException(NOT_AN_AGENT)
        if (SESSIONS_SESSION_SCOPE !in principal.scopes) throw SessionCredentialScopeException(MISSING_SCOPE)
        val agent = agents?.resolve(principal, null) ?: throw SessionCredentialScopeException(NOT_LIVE)
        val orgId = agent.member.orgId
        val sessionId = agent.cloudSessionId?.let(Uuid::parseOrNull)
            ?: repository.findLocal(orgId, agent.launchId)?.id
            ?: throw SessionCredentialScopeException(NO_SESSION)
        return SessionAgent(Caller(orgId, agent.member.memberId.toString(), false), sessionId)
    }

    private companion object {
        const val NOT_AN_AGENT = "Only a session's agent token acts as its session."
        const val MISSING_SCOPE =
            "This agent token predates messages between sessions: start the session again for one that has them."
        const val NOT_LIVE = "This agent token's launch is no longer live."
        const val NO_SESSION = "This agent token runs in no session of the organization."
    }
}
