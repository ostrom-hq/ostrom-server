// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.kernel.http.bodyLimit
import run.ostrom.server.runners.domain.AgentMessageAuthor
import run.ostrom.server.runners.domain.AgentMessagesNotServedException
import run.ostrom.server.runners.domain.SessionAgents

/** A message of at most 16 000 characters with its few fields, encoded (TeamCode's 96 KiB). */
private const val AGENT_MESSAGE_BYTES = 96L * 1024

/**
 * `POST /api/v1/cloud/sessions/{id}/agent-messages` (`runners.cloud.agentmessages.v1`): a session writes to another
 * session of its organization. A session's agent token writes from its session ([SessionAgents]); a person's
 * credential with `cloud:write` names one of their sessions. 404 without the automations module's waits.
 *
 * @param dependencies The use cases.
 */
internal fun Route.agentMessageRoutes(dependencies: CloudSessionsRoutesDependencies) = with(dependencies) {
    bodyLimit(AGENT_MESSAGE_BYTES) {
        post<CloudSessionsApi.Id.AgentMessages> { params ->
            val principal = call.requirePrincipal()
            val send = sendAgentMessage ?: throw AgentMessagesNotServedException()
            val author = if (principal.kind == PrincipalKind.AGENT) {
                val agent = sessionAgents.resolve(principal)
                AgentMessageAuthor(agent.caller, principal, agent.sessionId)
            } else {
                AgentMessageAuthor(orgResolver.callerOf(principal, CLOUD_WRITE), principal, null)
            }
            val request = call.receive<SendAgentMessageRequest>()
            val sent = send(author, params.parent.id, request.toDomain())
            call.respond(HttpStatusCode.Accepted, sent.toResponse())
        }
    }
}
