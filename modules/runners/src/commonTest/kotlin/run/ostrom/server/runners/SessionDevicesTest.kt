// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import kotlinx.coroutines.test.runTest
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionOwner
import run.ostrom.server.runners.domain.Caller
import run.ostrom.server.runners.domain.RemoteHost
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.SessionAgent
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.SessionCredentialScopeException
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.InMemoryCloudSessionsRepository
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.infrastructure.RunnersSessionDevices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/** `devices.details.v1`'s sessions side: an agent token read as its owner and device, and the hosted counts. */
class SessionDevicesTest {
    private val laptop = Uuid.parse("00000000-0000-0000-0000-0000000001a9")
    private val desktop = Uuid.parse("00000000-0000-0000-0000-0000000001d5")
    private val repository = InMemoryCloudSessionsRepository()

    private fun hostedOn(device: Uuid, state: SessionState, orgId: Uuid = ORG_A) =
        session(state, orgId = orgId).copy(host = RemoteHost(device, "ostrom", RemoteSessionRules.ASK, "f1"))
            .also { repository.sessions[it.id] = it }

    private fun agents(sessionId: Uuid) = object : SessionAgents {
        override suspend fun resolve(principal: AuthenticatedPrincipal): SessionAgent {
            if (principal.subjectId == "old") throw SessionCredentialScopeException("No scope.")
            return SessionAgent(Caller(ORG_A, "bob", false), sessionId)
        }
    }

    private val agent = AuthenticatedPrincipal("agent", PrincipalKind.AGENT, emptySet())

    @Test
    fun anAgentTokenIsItsSessionsOwnerOnTheDeviceItRunsOn() = runTest {
        val remote = hostedOn(laptop, SessionState.RUNNING)
        val owner = RunnersSessionDevices(agents(remote.id), repository).owner(agent)
        assertEquals(SessionOwner(ORG_A, "bob", laptop), owner)
        val cloud = session(SessionState.RUNNING).also { repository.sessions[it.id] = it }
        assertEquals(null, RunnersSessionDevices(agents(cloud.id), repository).owner(agent).deviceId, "A cloud session")
        assertEquals(null, RunnersSessionDevices(agents(Uuid.random()), repository).owner(agent).deviceId, "Gone")
        assertFailsWith<SessionCredentialScopeException> {
            RunnersSessionDevices(agents(remote.id), repository).owner(agent.copy(subjectId = "old"))
        }
    }

    @Test
    fun theHostedSessionsAreCountedPerDeviceInTheOrganizationPausedApart() = runTest {
        hostedOn(laptop, SessionState.RUNNING)
        hostedOn(laptop, SessionState.CREATING)
        hostedOn(laptop, SessionState.PAUSED)
        hostedOn(laptop, SessionState.TERMINATED)
        hostedOn(laptop, SessionState.TRANSFERRING)
        hostedOn(laptop, SessionState.RUNNING, orgId = ORG_B)
        val devices = RunnersSessionDevices(agents(Uuid.random()), repository)
        assertEquals(
            mapOf(laptop to HostedSessionCount(2, 1), desktop to HostedSessionCount(0, 0)),
            devices.hosted(ORG_A, listOf(laptop, desktop)),
        )
        assertEquals(mapOf(laptop to HostedSessionCount(1, 0)), devices.hosted(ORG_B, listOf(laptop)))
        assertEquals(emptyMap(), devices.hosted(ORG_A, emptyList()))
    }
}
