// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.infrastructure

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.kernel.sessions.SessionOwner
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.DIRECTORY_STATES
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.SessionState
import kotlin.uuid.Uuid

/**
 * [SessionDevices] on the sessions: an agent token is read as its session ([SessionAgents]), whose remote host is
 * its device, and the hosted sessions are counted among the live statuses the directory lists ([DIRECTORY_STATES]),
 * paused apart (TeamCode's `SqlDeviceService.devices`).
 *
 * @param agents Reads an agent token as its session.
 * @param sessions The sessions.
 */
class RunnersSessionDevices(
    private val agents: SessionAgents,
    private val sessions: CloudSessionsRepository,
) : SessionDevices {
    override suspend fun owner(principal: AuthenticatedPrincipal): SessionOwner {
        val agent = agents.resolve(principal)
        val orgId = agent.caller.orgId
        val session = sessions.get(orgId, agent.sessionId)
        return SessionOwner(orgId, agent.caller.memberId, session?.host?.deviceId)
    }

    override suspend fun hosted(orgId: Uuid, deviceIds: Collection<Uuid>): Map<Uuid, HostedSessionCount> {
        val rows = sessions.hostedCounts(orgId, deviceIds, DIRECTORY_STATES)
        return deviceIds.associateWith { device ->
            val own = rows.filter { it.deviceId == device }
            HostedSessionCount(
                running = own.filter { it.state != SessionState.PAUSED }.sumOf { it.count },
                paused = own.filter { it.state == SessionState.PAUSED }.sumOf { it.count },
            )
        }
    }
}
