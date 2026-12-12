// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import kotlinx.coroutines.test.runTest
import run.ostrom.server.automations.domain.AgentMessages
import run.ostrom.server.automations.domain.AgentReplyWaits
import run.ostrom.server.automations.domain.ReplyWaitRequest
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitAnswer
import run.ostrom.server.automations.domain.WaitRef
import run.ostrom.server.automations.domain.WaitResolver
import run.ostrom.server.automations.domain.WaitSpec
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.automations.domain.WaitTimer
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration.Companion.seconds
import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.runners.domain.AGENT_MESSAGES_CREDENTIAL
import run.ostrom.server.runners.domain.AgentMessageAuthor
import run.ostrom.server.runners.domain.AgentMessageRateLimit
import run.ostrom.server.runners.domain.AgentMessageRequest
import run.ostrom.server.runners.domain.Caller
import run.ostrom.server.runners.domain.CloudConversationServiceImpl
import run.ostrom.server.runners.domain.CloudInputStatus
import run.ostrom.server.runners.domain.CloudPlan
import run.ostrom.server.runners.domain.CloudSession
import run.ostrom.server.runners.domain.CloudSessionWake
import run.ostrom.server.runners.domain.CloudSessionsClosedException
import run.ostrom.server.runners.domain.DesiredState
import run.ostrom.server.runners.domain.SendAgentMessageUseCaseImpl
import run.ostrom.server.runners.domain.SessionAgent
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.SessionCredentialScopeException
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionMode
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.domain.WakeCloudSessionUseCase
import run.ostrom.server.runners.fakes.FakeConversationStore
import run.ostrom.server.runners.fakes.FixedPlans
import run.ostrom.server.runners.fakes.InMemoryCloudSessionsRepository
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.SettableClock
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.infrastructure.RunnersSessionInbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** Messages between sessions (TeamCode `AgentMessageService`): the rules, the delivery, the reply and its wait. */
class AgentMessageTest {
    private val alice = Uuid.parse("00000000-0000-0000-0000-00000000a11c")
    private val bob = Uuid.parse("00000000-0000-0000-0000-000000000b0b")
    private val sessions = InMemoryCloudSessionsRepository()
    private val store = FakeConversationStore(sessions)
    private val clock = SettableClock()
    private val woken = mutableListOf<Uuid>()
    private val wake = object : WakeCloudSessionUseCase {
        override suspend fun invoke(orgId: Uuid, sessionId: String, waitId: Uuid) = error("Not a wait")

        override suspend fun forMessage(orgId: Uuid, sessionId: Uuid, inputId: Uuid): CloudSessionWake {
            woken += sessionId
            return CloudSessionWake.RESUMED
        }
    }
    private val conversation = CloudConversationServiceImpl(store, sessions, wake, OrgAuditTrail { }, clock)
    private val waitEvents = mutableListOf<String>()
    private val replies = Replies(waitEvents)
    private val audit = mutableListOf<OrgAuditRecord>()
    private val plans = FixedPlans()
    private var active = true
    private val members = object : MemberDirectory {
        override suspend fun isActiveMember(orgId: Uuid, memberId: String) = active
    }
    private val logins = object : MemberLogins {
        override suspend fun idsOf(orgId: Uuid, logins: Collection<String>) = emptyMap<String, Uuid>()

        override suspend fun loginsOf(orgId: Uuid, memberIds: Collection<Uuid>) =
            memberIds.filter { it == alice || it == bob }.associateWith { if (it == alice) "alice" else "bob" }
    }
    private var ids = 0
    private val send = SendAgentMessageUseCaseImpl(
        plans, sessions, conversation, replies, members, logins, OrgAuditTrail { audit += it },
        AgentMessageRateLimit(clock, perWindow = 3),
        newId = { Uuid.parse("00000000-0000-0000-0000-00000000000${++ids}") },
    )
    private val agentToken = AuthenticatedPrincipal("alice", PrincipalKind.AGENT, emptySet(), "tok")

    private fun live(owner: Uuid, kind: SessionKind = SessionKind.CLOUD, name: String = "task"): CloudSession =
        session(SessionState.RUNNING, ownerId = owner.toString()).copy(mode = SessionMode.CONVERSATION, kind = kind)
            .copy(name = name).also(sessions::put)

    private fun agentOf(session: CloudSession) =
        AgentMessageAuthor(Caller(ORG_A, session.ownerId, false), agentToken, session.id)

    @Test
    fun aMessageIsQueuedOnTheOtherSessionAsItsOwnersInputAndAudited() = runTest {
        val mine = live(alice, name = "Build")
        val theirs = live(bob)

        val sent = send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("Is main green?"))

        assertEquals(theirs.id.toString(), sent.sessionId)
        assertNull(sent.waitId)
        val input = store.inputs.single()
        assertEquals(bob.toString(), input.authorId, "Queued as the owner's input")
        assertEquals(AGENT_MESSAGES_CREDENTIAL, input.credentialId)
        assertEquals(AgentMessages.clientKey(sent.messageId), input.clientKey)
        assertTrue(input.text!!.startsWith("[Ostrom session message]\nfrom: alice\nsession: \"Build\" (${mine.id})"))
        assertTrue(input.wake)
        val record = audit.single()
        assertEquals("cloud.session.agent_message", record.event)
        assertEquals(theirs.id.toString(), record.subjectId)
        assertFalse(record.details.values.any { "main green" in it }, "Never the text")
        assertEquals(emptyList(), woken, "A running session is not woken")
    }

    @Test
    fun aPausedRecipientIsWokenAndALocalOneOnlyQueued() = runTest {
        val mine = live(alice)
        val paused = live(bob).copy(state = SessionState.PAUSED, desiredState = DesiredState.PAUSED)
        sessions.put(paused)
        send(agentOf(mine), paused.id.toString(), AgentMessageRequest("wake up"))
        assertEquals(listOf(paused.id), woken)

        val local = live(bob, SessionKind.LOCAL).copy(state = SessionState.PAUSED, desiredState = DesiredState.PAUSED)
        sessions.put(local)
        send(agentOf(mine), local.id.toString(), AgentMessageRequest("read me"))
        assertEquals(listOf(paused.id), woken, "Its launch reads it")
        assertFalse(store.inputs.last().wake)

        // The launch's wake hands it over once, and nothing for a cloud session's runner, which reads its queue.
        val inbox = RunnersSessionInbox(Agents(mapOf("local" to local, "cloud" to paused)), sessions, store, clock)
        val principal = AuthenticatedPrincipal("bob", PrincipalKind.AGENT, emptySet(), "local")
        assertTrue(inbox.take(principal, 10).single().endsWith("use send_message to session ${mine.id}."))
        assertEquals(emptyList(), inbox.take(principal, 10))
        assertEquals(CloudInputStatus.CONSUMED, store.inputs.last().status)
        assertEquals(emptyList(), inbox.take(principal.copy(credentialId = "cloud"), 10))
        assertEquals(emptyList(), inbox.take(principal.copy(credentialId = "none"), 10), "No session, no inbox")
        assertEquals(emptyList(), inbox.take(principal.copy(credentialId = "gone"), 10), "A deleted session")
    }

    @Test
    fun aQuestionWaitsForItsReplyWhichWakesTheSender() = runTest {
        val mine = live(alice, name = "Asker")
        val theirs = live(bob, name = "Answerer")

        val question = send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("Ready?", expectReply = true))
        val waitId = assertNotNull(question.waitId)
        assertEquals(waitId, question.messageId)
        val asked = store.inputs.single().text!!
        assertTrue("reply with send_message to session ${mine.id} and replyTo $waitId" in asked)

        val answer = send(agentOf(theirs), mine.id.toString(), AgentMessageRequest("Yes", replyTo = waitId))
        assertEquals(waitId, answer.repliedTo)
        assertFalse(answer.replyClosed)
        assertEquals(1, store.inputs.size, "The reply resolves the wait, never queued")
        val resolved = replies.waits.getValue(Uuid.parse(waitId))
        assertEquals(WaitStatus.RESOLVED, resolved.status)
        assertEquals(bob.toString(), resolved.answer?.author)
        assertEquals(listOf("created", "resolved"), waitEvents)

        val late = send(agentOf(theirs), mine.id.toString(), AgentMessageRequest("Still yes", replyTo = waitId))
        assertTrue(late.replyClosed, "A question already closed: delivered as a message")
        assertNull(late.repliedTo)
        assertTrue("note: the question this answers had already closed" in store.inputs.last().text!!)
    }

    @Test
    fun aRetryWithTheSameClientMessageIdKeepsItsId() = runTest {
        val mine = live(alice)
        val theirs = live(bob)
        val first = send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("once", clientMessageId = "a.b:c"))
        val again = send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("once", clientMessageId = "a.b:c"))
        assertEquals(first.messageId, again.messageId)
        val fresh = send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("x"))
        assertEquals("00000000-0000-0000-0000-000000000001", fresh.messageId)
    }

    @Test
    fun aPersonWritesFromOneOfTheirSessions() = runTest {
        val mine = live(alice)
        val theirs = live(bob)
        val person = AgentMessageAuthor(Caller(ORG_A, alice.toString(), false), agentToken, null)
        val sent = send(person, theirs.id.toString(), AgentMessageRequest("hi", fromSessionId = mine.id.toString()))
        assertEquals(theirs.id.toString(), sent.sessionId)
        refused("invalid_message") { send(person, theirs.id.toString(), AgentMessageRequest("hi")) }
        refused("not_found") { send(person, theirs.id.toString(), AgentMessageRequest("hi", fromSessionId = "x")) }
        refused("not_found", "No such session") {
            send(person, theirs.id.toString(), AgentMessageRequest("hi", fromSessionId = Uuid.random().toString()))
        }
        refused("not_found", "Not theirs") {
            send(person, mine.id.toString(), AgentMessageRequest("hi", fromSessionId = theirs.id.toString()))
        }
    }

    @Test
    fun everyRefusalHasTeamCodesKey() = runTest {
        val mine = live(alice)
        val theirs = live(bob)
        val me = agentOf(mine)
        val to = theirs.id.toString()
        refused("invalid_message") { send(me, to, AgentMessageRequest(" ")) }
        refused("invalid_message") { send(me, to, AgentMessageRequest("x".repeat(16_001))) }
        refused("invalid_message") { send(me, to, AgentMessageRequest("bell\u0007")) }
        send(me, to, AgentMessageRequest("tab\there\r\nand a new line"))
        refused("invalid_message") { send(me, to, AgentMessageRequest("x", timeoutSeconds = 59)) }
        refused("invalid_message") { send(me, to, AgentMessageRequest("x", timeoutSeconds = 604_801)) }
        refused("invalid_message") { send(me, to, AgentMessageRequest("x", clientMessageId = "no spaces")) }
        refused("not_found") { send(me, "nope", AgentMessageRequest("x")) }
        refused("not_found") { send(me, Uuid.random().toString(), AgentMessageRequest("x")) }
        refused("not_found") { send(me, to, AgentMessageRequest("x", replyTo = "nope")) }
        refused("not_found", "Another session named") {
            send(me, to, AgentMessageRequest("x", fromSessionId = theirs.id.toString()))
        }
        refused("invalid_target") { send(me, mine.id.toString(), AgentMessageRequest("x")) }
        refused("invalid_reply") { send(me, to, AgentMessageRequest("x", replyTo = Uuid.random().toString())) }
        val third = live(alice)
        val toThird = send(agentOf(theirs), third.id.toString(), AgentMessageRequest("?", expectReply = true))
        refused("invalid_reply", "Asked of another session") {
            send(me, to, AgentMessageRequest("x", replyTo = toThird.waitId))
        }
        val toMe = send(agentOf(third), mine.id.toString(), AgentMessageRequest("?", expectReply = true))
        refused("invalid_reply", "Asked by another session") {
            send(me, to, AgentMessageRequest("x", replyTo = toMe.waitId))
        }
        sessions.put(theirs.copy(state = SessionState.TRANSFERRING))
        refused("session_transferring") { send(me, to, AgentMessageRequest("x")) }
        sessions.put(theirs.copy(desiredState = DesiredState.TERMINATED))
        refused("session_ended") { send(me, to, AgentMessageRequest("x")) }
        sessions.put(theirs)
        active = false
        refused("recipient_unavailable") { send(me, to, AgentMessageRequest("x")) }
        active = true
        sessions.put(mine.copy(state = SessionState.FAILED))
        refused("session_ended", "The sender's") { send(me, to, AgentMessageRequest("x")) }
        sessions.put(mine)
        plans.plan = CloudPlan.FREE.copy(available = false)
        assertFailsWith<CloudSessionsClosedException> { send(me, to, AgentMessageRequest("x")) }
    }

    @Test
    fun aMessageToATerminalSessionLeavesNoWaitOpen() = runTest {
        val mine = live(alice)
        val terminal = live(bob).copy(mode = SessionMode.TERMINAL).also(sessions::put)
        refused("terminal_session") {
            send(agentOf(mine), terminal.id.toString(), AgentMessageRequest("x", expectReply = true))
        }
        assertEquals(WaitStatus.CANCELLED, replies.waits.values.single().status)
        refused("terminal_session", "Nothing to cancel") {
            send(agentOf(mine), terminal.id.toString(), AgentMessageRequest("x"))
        }
    }

    @Test
    fun aSessionSendsAtMostItsLimitInAnHour() = runTest {
        val mine = live(alice)
        val theirs = live(bob)
        repeat(3) { send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("m$it")) }
        refused("agent_message_rate_limit") { send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("x")) }
        clock.now += 1.hours + 1.minutes
        send(agentOf(mine), theirs.id.toString(), AgentMessageRequest("again"))
        val bounded = AgentMessageRateLimit(clock, perWindow = 1, maxKeys = 1)
        bounded.check(mine.id)
        bounded.check(theirs.id)
        bounded.check(mine.id)
    }

    @Test
    fun withoutTheOrgsModuleEveryOwnerIsActiveAndAMemberWithoutLoginIsNamedById() = runTest {
        val mine = live(alice).copy(ownerId = "legacy").also(sessions::put)
        val theirs = live(bob)
        val bare = SendAgentMessageUseCaseImpl(
            plans, sessions, conversation, replies, null, null, OrgAuditTrail { }, AgentMessageRateLimit(clock),
        )
        val legacy = AgentMessageAuthor(Caller(ORG_A, "legacy", false), agentToken, mine.id)
        bare(legacy, theirs.id.toString(), AgentMessageRequest("hi"))
        assertTrue("from: legacy" in store.inputs.last().text!!)
        val carol = Uuid.random()
        val carols = live(carol)
        bare(agentOf(carols), theirs.id.toString(), AgentMessageRequest("hi"))
        assertTrue("from: $carol" in store.inputs.last().text!!, "No login without the orgs module")
        send(agentOf(carols), theirs.id.toString(), AgentMessageRequest("hi"))
        assertTrue("from: $carol" in store.inputs.last().text!!, "A member whose login is unknown")
    }

    private suspend fun refused(type: String, why: String = type, block: suspend () -> Unit) {
        val error = assertFailsWith<OstromException>(why) { block() }
        assertEquals(type, error.type, why)
    }

    /** Agent tokens read as sessions, by credential; any other is refused. */
    private class Agents(private val byCredential: Map<String, CloudSession>) : SessionAgents {
        override suspend fun resolve(principal: AuthenticatedPrincipal): SessionAgent {
            if (principal.credentialId == "gone") return SessionAgent(Caller(ORG_A, "bob", false), Uuid.random())
            val session = byCredential[principal.credentialId] ?: throw SessionCredentialScopeException("none")
            return SessionAgent(Caller(session.orgId, session.ownerId, false), session.id)
        }
    }

    /** The automations module's senders' waits, in memory. */
    private inner class Replies(private val seen: MutableList<String>) : AgentReplyWaits {
        val waits = linkedMapOf<Uuid, Wait>()

        override suspend fun open(request: ReplyWaitRequest): Wait {
            val wait = Wait(
                id = Uuid.random(),
                orgId = request.orgId,
                kind = "timed",
                status = WaitStatus.OPEN,
                sessionId = request.senderSessionId,
                runId = null,
                assignee = request.memberId,
                createdBy = request.memberId,
                question = WaitSpec(
                    "Reply",
                    refs = listOf(WaitRef(AgentMessages.SESSION_REF, request.targetSessionId)),
                ),
                answer = null,
                createdAt = clock.now,
                resolvedAt = null,
                idempotencyKey = null,
                timer = WaitTimer(WaitResolver.SESSION, clock.now + request.timeoutSeconds.seconds),
            )
            waits[wait.id] = wait
            seen += "created"
            return wait
        }

        override suspend fun find(orgId: Uuid, id: Uuid): Wait? = waits[id]

        override suspend fun reply(orgId: Uuid, id: Uuid, values: Map<String, JsonElement>, author: String): Wait? {
            val open = waits[id]?.takeIf { it.status == WaitStatus.OPEN } ?: return null
            seen += "resolved"
            val answer = WaitAnswer(AgentMessages.REPLIED, values, author, clock.now)
            return open.copy(status = WaitStatus.RESOLVED, answer = answer).also { waits[id] = it }
        }

        override suspend fun cancel(orgId: Uuid, id: Uuid) {
            waits[id]?.let { waits[id] = it.copy(status = WaitStatus.CANCELLED) }
        }
    }
}
