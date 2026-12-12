// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.koin.dsl.module
import run.ostrom.server.kernel.auth.AgentMember
import run.ostrom.server.kernel.auth.AgentMembers
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.OrgRole
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.kernel.auth.TokenAuthenticator
import run.ostrom.server.kernel.config.ConfigSource
import run.ostrom.server.kernel.config.MapConfigSource
import run.ostrom.server.kernel.settings.InstanceSettings
import run.ostrom.server.testing.TestInstanceSettings
import run.ostrom.server.runners.domain.SESSIONS_SESSION_SCOPE
import run.ostrom.server.runners.fakes.ORG_A_ALLOWED
import run.ostrom.server.runners.fakes.TestOrgResolver
import run.ostrom.server.automations.AutomationsModule
import run.ostrom.server.automations.domain.WaitResolver
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.automations.domain.WaitsRepository
import run.ostrom.server.runners.domain.CloudConversationStore
import run.ostrom.server.runners.domain.CloudInput
import run.ostrom.server.runners.domain.CloudInputKind
import run.ostrom.server.runners.domain.CloudInputStatus
import run.ostrom.server.runners.domain.NewInput
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionMode
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.ALICE
import run.ostrom.server.runners.fakes.BOB
import run.ostrom.server.runners.fakes.CAROL
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.fakes.testIdentities
import run.ostrom.server.runners.presentation.AgentMessage
import run.ostrom.server.runners.presentation.SendAgentMessageRequest
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Messages between sessions against a real PostgreSQL: the route, the queue, the sender's wait, the isolation. */
class AgentMessagesPostgresTest {
    @Test
    fun aMemberWritesFromTheirSessionToAnotherMembersAndWaitsForTheReply() =
        serverTest(listOf(AutomationsModule, RunnersModule), testIdentities) { server ->
            val repository = server.koin.get<CloudSessionsRepository>()
            fun conversation(owner: String, org: Uuid = ORG_A) =
                session(SessionState.RUNNING, orgId = org, ownerId = owner).copy(mode = SessionMode.CONVERSATION)
            val mine = conversation(ALICE.toString()).also { repository.createWithinCap(it, 10) }
            val theirs = conversation(BOB.toString()).also { repository.createWithinCap(it, 10) }
            val elsewhere = conversation(CAROL.toString(), ORG_B).also { repository.createWithinCap(it, 10) }

            suspend fun post(to: Uuid, request: SendAgentMessageRequest, token: String = "alice") =
                server.client.post("/api/v1/cloud/sessions/$to/agent-messages") {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(request)
                }

            val asked = post(theirs.id, SendAgentMessageRequest("Ready?", mine.id.toString(), expectReply = true))
            assertEquals(HttpStatusCode.Accepted, asked.status, asked.bodyAsText())
            val message = asked.body<AgentMessage>()
            assertEquals(message.messageId, message.waitId)
            val wait = server.koin.get<WaitsRepository>().get(ORG_A, Uuid.parse(message.messageId))!!
            assertEquals(WaitResolver.SESSION, wait.resolver, "Stored and read back as a session wait")
            assertEquals(mine.id.toString(), wait.sessionId)
            val queued = server.koin.get<CloudConversationStore>().inputs(ORG_A, theirs.id, null, 10).inputs
            assertTrue(queued.single().text!!.startsWith("[Ostrom session message]"))

            val reply = post(mine.id, SendAgentMessageRequest("Yes", theirs.id.toString(), message.messageId), "bob")
            assertEquals(message.messageId, reply.body<AgentMessage>().repliedTo)
            val resolved = server.koin.get<WaitsRepository>().get(ORG_A, wait.id)!!
            assertEquals(WaitStatus.RESOLVED, resolved.status)

            // Another organization's session is not found; the person needs `cloud:write`; no credential is 401.
            val crossed = post(elsewhere.id, SendAgentMessageRequest("hi", mine.id.toString()))
            assertEquals(HttpStatusCode.NotFound, crossed.status)
            val closed = post(theirs.id, SendAgentMessageRequest("hi", mine.id.toString()), "carol")
            assertEquals(HttpStatusCode.Forbidden, closed.status, "Cloud sessions are closed to org B")
            val reader = post(theirs.id, SendAgentMessageRequest("hi", mine.id.toString()), "reader")
            assertEquals(HttpStatusCode.Forbidden, reader.status, "cloud:read only")
            val anonymous = server.client.post("/api/v1/cloud/sessions/${theirs.id}/agent-messages") {
                contentType(ContentType.Application.Json)
                setBody(SendAgentMessageRequest("hi"))
            }
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
            val invalid = post(theirs.id, SendAgentMessageRequest(" ", mine.id.toString()))
            assertTrue("invalid_message" in invalid.bodyAsText())
        }

    @Test
    fun aSessionsAgentTokenWritesFromItsOwnSession() =
        serverTest(listOf(AutomationsModule, RunnersModule), agentIdentities) { server ->
            val repository = server.koin.get<CloudSessionsRepository>()
            val mine = session(SessionState.RUNNING, ownerId = BOB.toString())
                .copy(id = agentSession, mode = SessionMode.CONVERSATION)
            repository.createWithinCap(mine, 10)
            val theirs = session(SessionState.RUNNING, ownerId = ALICE.toString()).copy(mode = SessionMode.CONVERSATION)
            repository.createWithinCap(theirs, 10)

            val sent = server.client.post("/api/v1/cloud/sessions/${theirs.id}/agent-messages") {
                bearerAuth("agent")
                contentType(ContentType.Application.Json)
                setBody(SendAgentMessageRequest("From my session"))
            }

            assertEquals(HttpStatusCode.Accepted, sent.status, sent.bodyAsText())
            assertEquals(theirs.id.toString(), sent.body<AgentMessage>().sessionId)
        }

    /** The test identities with a session's agent token, read as Bob's session [agentSession]. */
    private val agentSession = Uuid.parse("00000000-0000-0000-0000-0000000a9e47")
    private val agentIdentities = module {
        single<PrincipalOrgResolver> { TestOrgResolver }
        single<ConfigSource> { MapConfigSource(emptyMap()) }
        single<InstanceSettings> { TestInstanceSettings(ORG_A_ALLOWED) }
        single<TokenAuthenticator> {
            object : TokenAuthenticator {
                override suspend fun authenticate(token: String): AuthenticatedPrincipal? =
                    AuthenticatedPrincipal(
                        "bob",
                        PrincipalKind.AGENT,
                        setOf("agent:session", SESSIONS_SESSION_SCOPE),
                        "agent-token",
                    ).takeIf { token == "agent" }
            }
        }
        single<AgentMembers> {
            object : AgentMembers {
                override suspend fun resolve(principal: AuthenticatedPrincipal, orgId: Uuid?) =
                    AgentMember(OrgPrincipal(ORG_A, BOB, OrgRole.MEMBER), "lch_x", agentSession.toString())
            }
        }
    }

    @Test
    fun withoutTheAutomationsModuleNoMessageIsRelayed() = serverTest(listOf(RunnersModule), testIdentities) { server ->
        val refused = server.client.post("/api/v1/cloud/sessions/${Uuid.random()}/agent-messages") {
            bearerAuth("alice")
            contentType(ContentType.Application.Json)
            setBody(SendAgentMessageRequest("hi"))
        }
        assertEquals(HttpStatusCode.NotFound, refused.status)
    }

    @Test
    fun aLocalSessionsQueuedMessagesAreTakenOnceOldestFirstInsideTheirOrganization() =
        serverTest(listOf(RunnersModule)) { server ->
            val repository = server.koin.get<CloudSessionsRepository>()
            val store = server.koin.get<CloudConversationStore>()
            val conversation = server.koin.get<run.ostrom.server.runners.domain.CloudConversationService>()
            val local = session(SessionState.RUNNING, ownerId = BOB.toString())
                .copy(mode = SessionMode.CONVERSATION, kind = SessionKind.LOCAL, launchId = "lch_" + "a".repeat(32))
            repository.createWithinCap(local, 10)
            conversation.queueAgentMessage(local, "first", "agent-message-1")
            conversation.queueAgentMessage(local, "second", "agent-message-2")
            conversation.queueAgentMessage(local, "first", "agent-message-1")

            assertEquals(emptyList(), store.takeQueuedMessages(ORG_B, local.id, 10, Clock.System.now()))
            assertEquals(listOf("first"), store.takeQueuedMessages(ORG_A, local.id, 1, Clock.System.now()))
            assertEquals(listOf("second"), store.takeQueuedMessages(ORG_A, local.id, 10, Clock.System.now()))
            assertEquals(emptyList(), store.takeQueuedMessages(ORG_A, local.id, 10, Clock.System.now()))
            // A message of files alone has no text: handed over as an empty line.
            val filesOnly = CloudInput(
                id = Uuid.random(), orgId = ORG_A, sessionId = local.id, kind = CloudInputKind.MESSAGE,
                status = CloudInputStatus.QUEUED, authorId = BOB.toString(), credentialId = null, text = null,
                wake = false, clientKey = null, requestDigest = null, createdAt = Clock.System.now(),
            )
            store.insertInput(NewInput(filesOnly, null), 10)
            assertEquals(listOf(""), store.takeQueuedMessages(ORG_A, local.id, 10, Clock.System.now()))
        }
}
