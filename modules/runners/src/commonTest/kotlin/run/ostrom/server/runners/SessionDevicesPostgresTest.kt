// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.count
import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.DIRECTORY_STATES
import run.ostrom.server.runners.domain.RemoteHost
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.infrastructure.RunnersSessionsTable
import run.ostrom.server.runners.infrastructure.sessionHostedCounts
import run.ostrom.server.testing.plan
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** The hosted sessions of `GET /api/v1/devices?include=sessions` against a real PostgreSQL: one grouped read. */
class SessionDevicesPostgresTest {
    private val laptop = Uuid.parse("00000000-0000-4000-8000-0000000001a9")
    private val desktop = Uuid.parse("00000000-0000-4000-8000-0000000001d5")

    @Test
    fun theHostedSessionsAreCountedInTheirOrganizationOnly() = serverTest(listOf(RunnersModule)) { server ->
        val repository = server.koin.get<CloudSessionsRepository>()
        suspend fun hosted(device: Uuid, state: SessionState, orgId: Uuid = ORG_A) = repository.createWithinCap(
            session(state, orgId = orgId).copy(host = RemoteHost(device, "ostrom", RemoteSessionRules.ASK, "f1")),
            100,
        )
        hosted(laptop, SessionState.RUNNING)
        hosted(laptop, SessionState.RESUMING)
        hosted(laptop, SessionState.PAUSED)
        hosted(laptop, SessionState.TERMINATED)
        hosted(desktop, SessionState.PAUSED)
        hosted(laptop, SessionState.RUNNING, orgId = ORG_B)
        repository.createWithinCap(session(SessionState.RUNNING), 100)

        val devices = server.koin.get<SessionDevices>()
        val idle = Uuid.random()
        assertEquals(
            mapOf(
                laptop to HostedSessionCount(2, 1),
                desktop to HostedSessionCount(0, 1),
                idle to HostedSessionCount(0, 0),
            ),
            devices.hosted(ORG_A, listOf(laptop, desktop, idle)),
        )
        assertEquals(mapOf(laptop to HostedSessionCount(1, 0)), devices.hosted(ORG_B, listOf(laptop)))
        assertEquals(emptyList(), repository.hostedCounts(ORG_A, emptyList(), DIRECTORY_STATES), "No read for none")
    }

    @Test
    fun theCountReadsItsIndexNeverTheTable() = serverTest(listOf(RunnersModule)) { server ->
        // Fixtures only: thousands of sessions of other organizations and devices, and the statistics.
        // No `::` cast and no colon at all: the driver would read `:x` as a named parameter.
        val fixtures = server.database
        fixtures.superuserOutsideTransaction(
            "INSERT INTO runners_sessions (id, org_id, owner_id, name, agent, state, desired_state, epoch, " +
                "generation, idle_timeout_minutes, max_run_minutes, restricted_egress, created_at, updated_at, " +
                "kind, host_device_id) SELECT gen_random_uuid(), CASE WHEN i % 50 = 0 THEN CAST('$ORG_A' AS uuid) " +
                "ELSE CAST(md5('org' || (i % 40)) AS uuid) END, 'dev', 's' || i, 'claude-code', " +
                "CASE WHEN i % 3 = 0 THEN 'paused' WHEN i % 3 = 1 THEN 'running' ELSE 'terminated' END, " +
                "'running', 1, 1, 30, 240, false, now(), now(), 'remote', CASE WHEN i % 7 = 0 THEN NULL " +
                "WHEN i % 10 = 0 THEN CAST('$laptop' AS uuid) ELSE CAST(md5('device' || (i % 500)) AS uuid) END " +
                "FROM generate_series(1, 20000) AS i",
        )
        fixtures.superuserOutsideTransaction("VACUUM ANALYZE runners_sessions")

        val count = RunnersSessionsTable.state.count()
        val plan = server.koin.get<JdbcDatabase>().inOrg(ORG_A) {
            plan { sessionHostedCounts(ORG_A, listOf(laptop, desktop), DIRECTORY_STATES, count) }
        }
        SystemFileSystem.createDirectories(Path("build/reports/explain"))
        SystemFileSystem.sink(Path("build/reports/explain/runners-hosted-sessions.txt")).buffered()
            .use { it.writeString(plan) }
        assertFalse("Seq Scan on runners_sessions" in plan, "The count scans the table:\n$plan")
        assertTrue("runners_sessions_host_state" in plan, "The count skips its index:\n$plan")
    }
}
