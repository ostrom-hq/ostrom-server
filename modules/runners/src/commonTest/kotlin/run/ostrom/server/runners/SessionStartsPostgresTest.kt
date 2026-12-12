// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonPrimitive
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import run.ostrom.server.automations.AutomationsModule
import run.ostrom.server.automations.domain.NoWaitAnswerReaction
import run.ostrom.server.automations.domain.WaitAnswerReaction
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.automations.domain.WaitsRepository
import run.ostrom.server.automations.presentation.AnswerWaitRequest
import run.ostrom.server.kernel.auth.AgentMember
import run.ostrom.server.kernel.auth.AgentMembers
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.kernel.auth.DeviceDaemons
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.OrgRole
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.kernel.auth.SignedInDevices
import run.ostrom.server.kernel.auth.TokenAuthenticator
import run.ostrom.server.kernel.config.ConfigSource
import run.ostrom.server.kernel.config.MapConfigSource
import run.ostrom.server.kernel.settings.InstanceSettings
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.PermissionBypass
import run.ostrom.server.runners.domain.RemoteHost
import run.ostrom.server.runners.domain.SESSIONS_SESSION_SCOPE
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionMode
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.ALICE
import run.ostrom.server.runners.fakes.ALICE_USER
import run.ostrom.server.runners.fakes.BOB_LAPTOP
import run.ostrom.server.runners.fakes.FakeDeviceDaemons
import run.ostrom.server.runners.fakes.FakeSignedInDevices
import run.ostrom.server.runners.fakes.LAPTOP
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_A_ALLOWED
import run.ostrom.server.runners.fakes.TestOrgResolver
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.fakes.testIdentities
import run.ostrom.server.runners.presentation.CloudSessionApproval
import run.ostrom.server.runners.presentation.CloudSessionResponse
import run.ostrom.server.runners.presentation.CreateCloudSessionRequest
import run.ostrom.server.testing.TestInstanceSettings
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Sessions started by a session against a real PostgreSQL (`runners.cloud.startrequests.v1`): a session's agent token
 * asks, its owner answers the wait, the session is created on their device, and nobody else's organization sees it.
 */
class SessionStartsPostgresTest {
    private val parentId = Uuid.parse("00000000-0000-0000-0000-0000005e5510")
    private val daemons = FakeDeviceDaemons()

    /**
     * The test identities, Alice's session's agent token (`agent`), her devices' daemons and her account; with
     * [logins], the members' logins.
     */
    private fun identities(logins: Boolean = true) = module {
        if (logins) {
            single<MemberLogins> {
                object : MemberLogins {
                    override suspend fun loginsOf(orgId: Uuid, memberIds: Collection<Uuid>) =
                        memberIds.associateWith { "alice" }

                    override suspend fun idsOf(orgId: Uuid, logins: Collection<String>) = emptyMap<String, Uuid>()
                }
            }
        }
        single<PrincipalOrgResolver> { TestOrgResolver }
        single<ConfigSource> { MapConfigSource(emptyMap()) }
        single<InstanceSettings> { TestInstanceSettings(ORG_A_ALLOWED) }
        single<TokenAuthenticator> {
            object : TokenAuthenticator {
                override suspend fun authenticate(token: String): AuthenticatedPrincipal? = when (token) {
                    "agent" -> AuthenticatedPrincipal("alice", PrincipalKind.AGENT, setOf(SESSIONS_SESSION_SCOPE))
                    "agent-cloud" -> AuthenticatedPrincipal("alice", PrincipalKind.AGENT, setOf("cloud:write"))
                    else -> BASE.authenticate(token)
                }
            }
        }
        single<AgentMembers> {
            object : AgentMembers {
                override suspend fun resolve(principal: AuthenticatedPrincipal, orgId: Uuid?) =
                    AgentMember(OrgPrincipal(ORG_A, ALICE, OrgRole.MEMBER), "lch_x", parentId.toString())
            }
        }
        single<MemberDirectory> {
            object : MemberDirectory {
                override suspend fun isActiveMember(orgId: Uuid, memberId: String) = true

                override suspend fun userIdOf(orgId: Uuid, memberId: String): Uuid? =
                    ALICE_USER.takeIf { orgId == ORG_A && memberId == ALICE.toString() }
            }
        }
        single<SignedInDevices> { FakeSignedInDevices() }
        single<DeviceDaemons> { daemons }
    }

    private val ask = CreateCloudSessionRequest(agent = "claude", kind = "remote", prompt = "Fix the flaky test")

    private suspend fun HttpClient.start(
        request: CreateCloudSessionRequest = ask,
        key: String? = "k-1",
        token: String = "agent",
    ): HttpResponse = post("/api/v1/cloud/sessions") {
        bearerAuth(token)
        if (key != null) header("Idempotency-Key", key)
        contentType(ContentType.Application.Json)
        setBody(request)
    }

    private suspend fun HttpResponse.refused(status: HttpStatusCode, type: String) {
        assertEquals(status, this.status, bodyAsText())
        assertTrue("\"$type\"" in bodyAsText(), bodyAsText())
    }

    @Test
    fun aSessionAsksItsOwnerWhoApprovesOnTheirDevice() =
        serverTest(listOf(AutomationsModule, RunnersModule), identities()) { server ->
            val sessions = server.koin.get<CloudSessionsRepository>()
            val parent = session(SessionState.RUNNING, ownerId = ALICE.toString()).copy(
                id = parentId, name = "planner", kind = SessionKind.REMOTE, mode = SessionMode.CONVERSATION,
                host = RemoteHost(LAPTOP, "ostrom", "ask", folderId = "f1"),
            )
            sessions.createWithinCap(parent, 10)
            daemons.publish(LAPTOP, listOf(DaemonFolder("f1", "ostrom", null)))
            daemons.touch(LAPTOP, "1.0.0", emptyList(), Clock.System.now())

            val asked = server.client.start()
            assertEquals(HttpStatusCode.Accepted, asked.status, asked.bodyAsText())
            val approval = asked.body<CloudSessionApproval>()
            assertEquals("awaiting_approval", approval.status)
            assertNull(asked.headers["Idempotency-Replayed"])
            val again = server.client.start()
            assertEquals("true", again.headers["Idempotency-Replayed"])
            assertEquals(approval.waitId, again.body<CloudSessionApproval>().waitId)

            // Another organization's member does not see the wait; its owner answers it.
            val waitId = approval.waitId
            suspend fun answer(token: String) = server.client.post("/api/v1/waits/$waitId/answer") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(AnswerWaitRequest("approve", mapOf("name" to JsonPrimitive("child"))))
            }
            assertEquals(HttpStatusCode.NotFound, answer("carol").status)
            assertEquals(HttpStatusCode.OK, answer("alice").status)

            val wait = server.koin.get<WaitsRepository>().get(ORG_A, Uuid.parse(waitId))!!
            assertEquals(WaitStatus.RESOLVED, wait.status)
            val childId = sessions.hostedOn(LAPTOP).map { it.id }.single { it != parentId }
            val created = sessions.get(ORG_A, childId)!!
            assertEquals("child", created.name)
            assertEquals(LAPTOP, created.host?.deviceId)
            assertEquals(
                "started session \"child\" (${created.id}) on Alice's laptop. Write to it with send_message.",
                wait.outcome,
            )
            val woken = server.koin.get<WaitsRepository>().takeAnswered(ORG_A, listOf(parentId.toString()), 5)
            assertEquals(wait.outcome, woken.single().outcome, "Handed to the asking session with its line")
        }

    @Test
    fun aSessionWhoseToolUsesAreApprovedStartsOneAtOnce() =
        serverTest(listOf(AutomationsModule, RunnersModule), identities()) { server ->
            val sessions = server.koin.get<CloudSessionsRepository>()
            val parent = session(SessionState.RUNNING, ownerId = ALICE.toString()).copy(
                id = parentId, kind = SessionKind.REMOTE, mode = SessionMode.CONVERSATION,
                host = RemoteHost(LAPTOP, "ostrom", "bypass", folderId = "f1"),
                permissionBypass = PermissionBypass(ALICE.toString(), null, Clock.System.now()),
            )
            sessions.createWithinCap(parent, 10)
            daemons.publish(LAPTOP, listOf(DaemonFolder("f1", "ostrom", null)))
            daemons.touch(LAPTOP, "1.0.0", emptyList(), Clock.System.now())

            val started = server.client.start(ask.copy(permissionMode = "bypass"))
            assertEquals(HttpStatusCode.Created, started.status, started.bodyAsText())
            val session = started.body<CloudSessionResponse>()
            assertEquals("remote", session.kind)
            val again = server.client.start(ask.copy(permissionMode = "bypass"))
            assertEquals(HttpStatusCode.Accepted, again.status)
            assertEquals("true", again.headers["Idempotency-Replayed"])
            assertEquals(session.id, again.body<CloudSessionResponse>().id)
        }

    @Test
    fun aRequestThatDoesNotFitIsRefused() =
        serverTest(listOf(AutomationsModule, RunnersModule), identities(logins = false)) { server ->
            val sessions = server.koin.get<CloudSessionsRepository>()
            val parent = session(SessionState.RUNNING, ownerId = ALICE.toString()).copy(
                id = parentId, kind = SessionKind.REMOTE, mode = SessionMode.CONVERSATION,
                host = RemoteHost(LAPTOP, "ostrom", "ask", folderId = "f1"),
            )
            sessions.createWithinCap(parent, 10)

            server.client.start(key = null).refused(HttpStatusCode.BadRequest, "idempotency_key_required")
            server.client.start(key = "a b").refused(HttpStatusCode.BadRequest, "invalid_request")
            server.client.start(ask.copy(directoryName = "x")).refused(HttpStatusCode.BadRequest, "invalid_session")
            server.client.start(ask.copy(resumeSessionId = "x")).refused(HttpStatusCode.BadRequest, "invalid_session")
            server.client.start(ask.copy(repo = "o/r")).refused(HttpStatusCode.BadRequest, "invalid_session")
            server.client.post("/api/v1/cloud/sessions") {
                bearerAuth("agent")
                header("Idempotency-Key", "k")
                header("Ostrom-On-Behalf-Of", "bob")
                contentType(ContentType.Application.Json)
                setBody(ask)
            }.refused(HttpStatusCode.BadRequest, "invalid_session")
            server.client.start(ask.copy(permissionMode = "bypass"))
                .refused(HttpStatusCode.Forbidden, "permission_mode_above_parent")
            server.client.start(ask.copy(deviceId = BOB_LAPTOP.toString(), folderId = "f1"))
                .refused(HttpStatusCode.NotFound, "device_not_found")
            server.client.start().refused(HttpStatusCode.Conflict, "device_offline")
            // Another kind from an agent token goes the usual way: the member's own creation.
            server.client.start(ask.copy(kind = "other"), token = "agent-cloud")
                .refused(HttpStatusCode.BadRequest, "invalid_kind")
            server.client.start(ask.copy(kind = "cloud")).refused(HttpStatusCode.Forbidden, "forbidden")
        }

    @Test
    fun withoutTheWaitsNoSessionStartsAnother() = serverTest(listOf(RunnersModule), identities()) { server ->
        server.client.start().refused(HttpStatusCode.Forbidden, "credential_scope")
        assertEquals(NoWaitAnswerReaction, server.koin.get<WaitAnswerReaction>(), "Nothing to react to")
    }

    private companion object {
        val BASE: TokenAuthenticator = koinApplication { modules(testIdentities) }.koin.get()
    }
}
