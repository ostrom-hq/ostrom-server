// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.infrastructure

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.sessions.SessionInbox
import run.ostrom.server.runners.domain.CloudConversationStore
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.SessionCredentialScopeException
import run.ostrom.server.runners.domain.SessionKind
import kotlin.time.Clock

/**
 * [SessionInbox] on the sessions' input queue: the messages queued on the local session an `ostrom <agent>` launch
 * runs in. A cloud or remote session's runner reads its queue itself, so nothing is handed over here for one.
 *
 * @param agents Reads an agent token as its session.
 * @param sessions The sessions.
 * @param store The input queue.
 * @param clock The time.
 */
class RunnersSessionInbox(
    private val agents: SessionAgents,
    private val sessions: CloudSessionsRepository,
    private val store: CloudConversationStore,
    private val clock: Clock,
) : SessionInbox {
    override suspend fun take(principal: AuthenticatedPrincipal, limit: Int): List<String> {
        // A token that runs in no session (or predates `sessions:session`) has no inbox: its waits are still handed.
        val agent = try {
            agents.resolve(principal)
        } catch (_: SessionCredentialScopeException) {
            return emptyList()
        }
        val session = sessions.get(agent.caller.orgId, agent.sessionId)?.takeIf { it.kind == SessionKind.LOCAL }
        return session?.let { store.takeQueuedMessages(it.orgId, it.id, limit, clock.now()) }.orEmpty()
    }
}
