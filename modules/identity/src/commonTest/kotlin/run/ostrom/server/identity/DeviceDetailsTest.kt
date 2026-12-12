// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity

import kotlinx.coroutines.test.runTest
import run.ostrom.core.api.models.DeviceDetails
import run.ostrom.server.identity.domain.AddDeviceDetailsUseCaseImpl
import run.ostrom.server.identity.domain.DeviceDetail
import run.ostrom.server.identity.domain.DevicesCredentialScopeException
import run.ostrom.server.identity.domain.ListDevicesUseCase
import run.ostrom.server.identity.domain.ListSessionOwnerDevicesUseCaseImpl
import run.ostrom.server.identity.domain.InvalidDeviceDetailException
import run.ostrom.server.identity.domain.ListedDevices
import run.ostrom.server.identity.domain.SignedInDevice
import run.ostrom.server.identity.fakes.InMemoryApiTokensRepository
import run.ostrom.server.identity.fakes.InMemoryDevicesRepository
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.kernel.sessions.SessionOwner
import run.ostrom.server.kernel.sessions.HostedSessionCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/** `devices.details.v1` in memory: `include` read as the contract names it, the details without the runners module. */
class DeviceDetailsTest {
    private val repository = InMemoryDevicesRepository(InMemoryApiTokensRepository())
    private val device = SignedInDevice(Uuid.random(), "Laptop")

    @Test
    fun includeTakesTheContractsDetailsCommaSeparatedOrRepeated() {
        assertEquals(DeviceDetails.ALL, DeviceDetail.entries.map { it.wire })
        assertEquals(DeviceDetail.entries.toSet(), DeviceDetail.parse(listOf("folders, sessions", "", "folders")))
        assertEquals(emptySet(), DeviceDetail.parse(emptyList()))
        val refused = assertFailsWith<InvalidDeviceDetailException> { DeviceDetail.parse(listOf("folders,labels")) }
        assertEquals("invalid_query", refused.type)
    }

    @Test
    fun withoutTheOrgsModuleNoAgentTokensOwnerIsFound() = runTest {
        val sessions = object : SessionDevices {
            override suspend fun owner(principal: AuthenticatedPrincipal) =
                SessionOwner(Uuid.random(), Uuid.random().toString(), null)

            override suspend fun hosted(orgId: Uuid, deviceIds: Collection<Uuid>) =
                emptyMap<Uuid, HostedSessionCount>()
        }
        val list = object : ListDevicesUseCase {
            override suspend fun invoke(userId: Uuid, member: OrgPrincipal?, callerToken: Uuid?) = listOf(device)
        }
        val owners = ListSessionOwnerDevicesUseCaseImpl(sessions, null, list)
        val agent = AuthenticatedPrincipal("run", PrincipalKind.AGENT, emptySet())
        assertFailsWith<DevicesCredentialScopeException> { owners(agent) }
    }

    @Test
    fun withoutTheRunnersModuleADeviceHostsNoSession() = runTest {
        repository.published[device.id] = listOf(DaemonFolder("a", "alpha"))
        val listed = ListedDevices(listOf(device)) { error("No organization is read without the sessions") }
        val detailed = AddDeviceDetailsUseCaseImpl(repository, null)(listed, DeviceDetail.entries.toSet()).single()
        assertEquals(listOf(DaemonFolder("a", "alpha")), detailed.folders)
        assertEquals(HostedSessionCount(0, 0), detailed.hostedSessions)
    }
}
