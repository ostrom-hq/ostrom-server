// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity

import kotlinx.coroutines.test.runTest
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.kernel.sessions.SessionOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class IdentityFeaturesTest {
    @Test
    fun itsFeaturesNeedNoConfiguration() = runTest {
        val koin = koinApplication {}.koin
        assertEquals(setOf("audit.v1", "devices.v1", "servicekeys.scopes.v1"), IdentityModule.features(koin))
    }

    @Test
    fun theDevicesDetailsAreAnnouncedOnceTheSessionsAreRead() = runTest {
        val sessions = object : SessionDevices {
            override suspend fun owner(principal: AuthenticatedPrincipal) = SessionOwner(Uuid.random(), "m", null)

            override suspend fun hosted(orgId: Uuid, deviceIds: Collection<Uuid>) = emptyMap<Uuid, HostedSessionCount>()
        }
        val koin = koinApplication { modules(module { single<SessionDevices> { sessions } }) }.koin
        assertTrue("devices.details.v1" in IdentityModule.features(koin))
    }
}
