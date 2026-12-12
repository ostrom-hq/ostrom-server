// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.kernel

import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class SessionDevicesTest {
    @Test
    fun aSessionsOwnerKeepsItsOrganizationMemberAndDevice() {
        val org = Uuid.random()
        val device = Uuid.random()
        val owner = SessionOwner(org, "member", device)
        assertEquals(listOf(org, "member", device), with(owner) { listOf(orgId, memberId, deviceId) })
        val count = HostedSessionCount(running = 2, paused = 1)
        assertEquals(listOf(2, 1), listOf(count.running, count.paused))
    }
}
