// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import run.ostrom.server.automations.domain.AskedWait
import run.ostrom.server.automations.domain.StartRequestWait
import run.ostrom.server.automations.domain.StartRequestWaits
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitAction
import run.ostrom.server.automations.domain.WaitAnswer
import run.ostrom.server.automations.domain.WaitField
import run.ostrom.server.automations.domain.WaitFieldType
import run.ostrom.server.automations.domain.WaitSpec
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.kernel.auth.DeviceDaemons
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.auth.OwnedDevice
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.runners.domain.AgentKind
import run.ostrom.server.runners.domain.Caller
import run.ostrom.server.runners.domain.CloudConversationServiceImpl
import run.ostrom.server.runners.domain.CloudSession
import run.ostrom.server.runners.domain.CloudSessionNotFoundException
import run.ostrom.server.runners.domain.CloudSessionWake
import run.ostrom.server.runners.domain.CreateRemoteSessionUseCaseImpl
import run.ostrom.server.runners.domain.DesiredState
import run.ostrom.server.runners.domain.PermissionBypass
import run.ostrom.server.runners.domain.RemoteHost
import run.ostrom.server.runners.domain.SessionAgent
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionMode
import run.ostrom.server.runners.domain.SessionStartOutcome
import run.ostrom.server.runners.domain.SessionStartRequest
import run.ostrom.server.runners.domain.SessionStartsImpl
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.domain.WakeCloudSessionUseCase
import run.ostrom.server.runners.fakes.ALICE
import run.ostrom.server.runners.fakes.ALICE_USER
import run.ostrom.server.runners.fakes.BOB
import run.ostrom.server.runners.fakes.BOB_LAPTOP
import run.ostrom.server.runners.fakes.DESKTOP
import run.ostrom.server.runners.fakes.FakeConversationStore
import run.ostrom.server.runners.fakes.FakeDeviceDaemons
import run.ostrom.server.runners.fakes.FakeSignedInDevices
import run.ostrom.server.runners.fakes.InMemoryCloudSessionsRepository
import run.ostrom.server.runners.fakes.LAPTOP
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.SettableClock
import run.ostrom.server.runners.fakes.session
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Sessions started by a session (TeamCode's `SessionStarts`): the request, the owner's wait and its answer. */
class SessionStartsTest {
    private val repository = InMemoryCloudSessionsRepository()
    private val clock = SettableClock()
    private val daemons = FakeDeviceDaemons()
    private var cancelDevices = false
    private val devices = object : DeviceDaemons by daemons {
        override suspend fun owned(userId: Uuid, deviceId: Uuid, now: Instant): OwnedDevice? {
            if (cancelDevices) throw CancellationException("stopped")
            return daemons.owned(userId, deviceId, now)
        }
    }
    private val create = CreateRemoteSessionUseCaseImpl(repository, FakeSignedInDevices(), { 60 }, clock, daemons)
    private val wake = object : WakeCloudSessionUseCase {
        override suspend fun invoke(orgId: Uuid, sessionId: String, waitId: Uuid) = error("Not a wait")

        override suspend fun forMessage(orgId: Uuid, sessionId: Uuid, inputId: Uuid) = CloudSessionWake.RESUMED
    }
    private val conversation =
        CloudConversationServiceImpl(FakeConversationStore(repository), repository, wake, OrgAuditTrail { }, clock)
    private val asked = mutableListOf<StartRequestWait>()
    private var replayed = false
    private val waits = StartRequestWaits { request ->
        asked += request
        AskedWait(wait(request.question, Uuid.parse(request.sessionId)), replayed)
    }
    private var active = true
    private var userId: Uuid? = ALICE_USER
    private val members = object : MemberDirectory {
        override suspend fun isActiveMember(orgId: Uuid, memberId: String) = active

        override suspend fun userIdOf(orgId: Uuid, memberId: String): Uuid? = userId
    }
    private val logins = mutableMapOf(ALICE to "alice")
    private val memberLogins = object : MemberLogins {
        override suspend fun loginsOf(orgId: Uuid, memberIds: Collection<Uuid>) =
            logins.filterKeys { it in memberIds }

        override suspend fun idsOf(orgId: Uuid, logins: Collection<String>) = emptyMap<String, Uuid>()
    }
    private var parentId = Uuid.random()
    private val agents = object : SessionAgents {
        override suspend fun resolve(principal: AuthenticatedPrincipal) =
            SessionAgent(Caller(ORG_A, ALICE.toString()), parentId)
    }
    private val starts =
        SessionStartsImpl(agents, repository, create, conversation, waits, devices, members, memberLogins, clock)
    private val token = AuthenticatedPrincipal("alice", PrincipalKind.AGENT, setOf("sessions:session"))
    private val folder = DaemonFolder("f1", "ostrom", "~/git/ostrom")
    private val ask = SessionStartRequest(null, "claude", null, null, null, "Fix the tests", null, null)

    /** Alice's remote session on her laptop, in folder `f1`, asking before each tool use. */
    private suspend fun parent(
        mode: String = "ask",
        kind: SessionKind = SessionKind.REMOTE,
        host: RemoteHost? = RemoteHost(LAPTOP, "ostrom", mode, folderId = "f1"),
        change: (CloudSession) -> CloudSession = { it },
    ): CloudSession {
        val session = session(SessionState.RUNNING, ownerId = ALICE.toString())
            .copy(name = "planner", kind = kind, host = host, mode = SessionMode.CONVERSATION, model = "opus")
            .let(change)
        repository.createWithinCap(session, 100)
        parentId = session.id
        return session
    }

    private suspend fun online(device: Uuid = LAPTOP, folders: List<DaemonFolder> = listOf(folder)) {
        daemons.publish(device, folders)
        daemons.touch(device, "1.0.0", emptyList(), clock.now())
    }

    private fun wait(question: WaitSpec, session: Uuid?, answer: WaitAnswer? = null) = Wait(
        id = Uuid.parse("00000000-0000-0000-0000-00000000a175"),
        orgId = ORG_A,
        kind = "human_request",
        status = if (answer == null) WaitStatus.OPEN else WaitStatus.RESOLVED,
        sessionId = session?.toString(),
        runId = null,
        assignee = ALICE.toString(),
        createdBy = ALICE.toString(),
        question = question,
        answer = answer,
        createdAt = clock.now(),
        resolvedAt = null,
        idempotencyKey = null,
    )

    private fun answered(action: String, vararg values: Pair<String, JsonElement>, session: Uuid? = parentId) =
        wait(asked.last().question, session, WaitAnswer(action, values.toMap(), ALICE.toString(), clock.now()))

    private suspend fun refusal(type: String, request: SessionStartRequest = ask) {
        val refused = assertFailsWith<OstromException> { starts(token, request, "k") }
        assertEquals(type, refused.type, refused.message)
    }

    @Test
    fun theOwnerIsAskedWithWhatWillBeStarted() = runTest {
        parent()
        online()

        val outcome = starts(token, ask, "k-1")

        assertIs<SessionStartOutcome.AwaitingApproval>(outcome)
        assertFalse(outcome.replayed)
        val request = asked.single()
        assertEquals(ALICE.toString(), request.memberId)
        assertEquals(parentId.toString(), request.sessionId)
        assertEquals("k-1", request.key)
        val question = request.question
        assertEquals("Start \"ostrom\" on Alice's laptop?", question.title)
        val fields = question.fields.associateBy { it.id }
        assertEquals(listOf("name", "message", "start_device", "start_folder", "agent", "model", "permission_mode"),
            question.fields.map { it.id })
        assertEquals(JsonPrimitive(LAPTOP.toString()), fields.getValue("start_device").default)
        assertEquals("~/git/ostrom", fields.getValue("start_folder").help)
        assertEquals(JsonPrimitive("opus"), fields.getValue("model").default, "The asking session's, same agent")
        assertEquals(listOf("ask"), fields.getValue("permission_mode").options, "At most the asking session's")
        assertEquals(listOf("refuse", "approve", "approve_always"), question.actions.map { it.id })
        assertTrue(SessionStartsImpl.isStart(wait(question, parentId)))
        assertEquals(parentId.toString(), question.refs.single().id)

        replayed = true
        assertTrue((starts(token, ask, "k-1") as SessionStartOutcome.AwaitingApproval).replayed)
    }

    @Test
    fun anApprovalStartsTheSessionOnceAsTheOwner() = runTest {
        parent()
        online()
        starts(token, ask.copy(name = "child", model = "sonnet", labels = mapOf("task" to "1")), "k-1")

        val line = starts.answered(answered("approve", "name" to JsonPrimitive("renamed")))

        val created = repository.sessions.values.single { it.id != parentId }
        // TeamCode's approval keeps only the label naming the asking session.
        assertEquals(mapOf("ostrom.parent" to parentId.toString()), repository.labelled[created.id])
        assertEquals(
            "started session \"renamed\" (${created.id}) on Alice's laptop. Write to it with send_message.",
            line,
        )
        assertEquals(LAPTOP, created.host?.deviceId)
        assertEquals("f1", created.host?.folderId)
        assertEquals("sonnet", created.model)
        assertEquals("ask", created.host?.permissionMode)
        assertEquals(SessionStartsImpl.CREDENTIAL, created.createdBy?.credentialId)
        val prompt = assertNotNull(created.prompt)
        assertTrue(prompt.startsWith("Fix the tests\n\n---\nThis session was started at the request of session"))
        assertTrue("\"planner\" ($parentId) of alice." in prompt, prompt)
        assertNull(repository.sessions.getValue(parentId).permissionBypass, "Approved once only")

        // The same answer again (the server stopped before it kept the line): the same session.
        assertEquals(line, starts.answered(answered("approve", "name" to JsonPrimitive("renamed"))))
        assertEquals(2, repository.sessions.size)
    }

    @Test
    fun approvingForGoodTurnsTheBypassOnAndLaterRequestsStartAtOnce() = runTest {
        parent()
        online()
        starts(token, ask, "k-1")

        val line = starts.answered(answered("approve_always"))

        assertTrue(line!!.contains("; your later start requests are approved without asking. "), line)
        assertNotNull(repository.sessions.getValue(parentId).permissionBypass)
        val labelled = ask.copy(labels = mapOf("task" to "1"))
        val started = assertIs<SessionStartOutcome.Started>(starts(token, labelled, "k-2"))
        assertFalse(started.creation.replayed)
        // Started at once: the request's labels, and the asking session's (TeamCode's teamcode.parent).
        assertEquals(
            mapOf("ostrom.parent" to parentId.toString(), "task" to "1"),
            repository.labelled[started.creation.session.id],
        )
        assertNull(started.creation.session.permissionBypass, "A started session never inherits it")
        val again = assertIs<SessionStartOutcome.Started>(starts(token, labelled, "k-2"))
        assertTrue(again.creation.replayed)
        assertEquals(started.creation.session.id, again.creation.session.id)
    }

    @Test
    fun aRefusalOrAWaitNotAnsweredDoesNothing() = runTest {
        parent()
        online()
        starts(token, ask, "k-1")

        assertNull(starts.answered(answered("refuse")))
        assertNull(starts.answered(wait(asked.last().question, parentId)))
        assertEquals(1, repository.sessions.size)
    }

    @Test
    fun theRequestDefaultsToTheAskingSessionsDeviceAndFolder() = runTest {
        parent()
        online()
        online(DESKTOP, listOf(DaemonFolder("f2", "web", null)))

        starts(token, ask.copy(deviceId = LAPTOP.toString(), agent = "codex"), "k-1")
        val same = asked.last().question.fields.associateBy { it.id }
        assertEquals(JsonPrimitive("f1"), same.getValue("start_folder").default, "Its own device: its folder")
        assertNull(same.getValue("model").default, "Another agent: its default model")

        starts(token, ask.copy(deviceId = DESKTOP.toString(), folderId = "f2", name = "web"), "k-2")
        assertEquals("Start \"web\" on Alice's laptop?", asked.last().question.title)
        assertEquals("web", asked.last().question.fields.single { it.id == "start_folder" }.help, "No label")
    }

    @Test
    fun aRequestIsRefusedWithTeamCodesKeys() = runTest {
        online()
        parent()
        refusal("invalid_folder", ask.copy(deviceId = DESKTOP.toString()))
        refusal("permission_mode_above_parent", ask.copy(permissionMode = "bypass"))
        refusal("invalid_permission_mode", ask.copy(permissionMode = "auto"))
        refusal("invalid_message", ask.copy(message = null))
        refusal("invalid_message", ask.copy(message = " "))
        refusal("invalid_message", ask.copy(message = "a".repeat(SessionStartsImpl.MAX_MESSAGE + 1)))
        refusal("invalid_agent", ask.copy(agent = "gemini"))
        refusal("device_not_found", ask.copy(deviceId = BOB_LAPTOP.toString(), folderId = "f1"))
        refusal("device_offline", ask.copy(deviceId = DESKTOP.toString(), folderId = "f1"))
        refusal("folder_not_published", ask.copy(folderId = "f9"))
        parent(host = RemoteHost(null, "ostrom", "ask", folderId = "f1"))
        refusal("invalid_device")
        parent(host = RemoteHost(LAPTOP, "ostrom", "ask"))
        refusal("invalid_folder")
        parent(kind = SessionKind.CLOUD, host = null)
        refusal("invalid_device")
        refusal("invalid_folder", ask.copy(deviceId = LAPTOP.toString()))
        active = false
        refusal("invalid_effective_member")
        active = true
        userId = null
        refusal("invalid_effective_member")
        parent { it.copy(state = SessionState.TERMINATED) }
        refusal("session_not_running")
        parent { it.copy(desiredState = DesiredState.TERMINATED) }
        refusal("session_not_running")
        parent { it.copy(ownerId = BOB.toString()) }
        assertFailsWith<CloudSessionNotFoundException> { starts(token, ask, "k") }
        parentId = Uuid.random()
        assertFailsWith<CloudSessionNotFoundException> { starts(token, ask, "k") }
    }

    @Test
    fun aChildNeverRunsWithMoreThanTheAskingSession() = runTest {
        fun ceiling(kind: SessionKind, host: RemoteHost? = null) =
            SessionStartsImpl.ceiling(session().copy(kind = kind, host = host))
        assertEquals("bypass", ceiling(SessionKind.CLOUD))
        assertEquals("ask", ceiling(SessionKind.LOCAL))
        assertEquals("ask", ceiling(SessionKind.REMOTE))
        assertEquals("bypass", ceiling(SessionKind.REMOTE, RemoteHost(LAPTOP, "x", "bypass")))

        parent(mode = "bypass")
        online()
        starts(token, ask, "k-1")
        val modes = asked.last().question.fields.single { it.id == "permission_mode" }.options
        assertEquals(listOf("ask", "bypass"), modes)
    }

    @Test
    fun anAnswerThatCannotBeHonouredSaysWhy() = runTest {
        parent()
        online()
        starts(token, ask, "k-1")
        fun failed(line: String?, type: String) = assertTrue(line!!.endsWith("($type)"), line)

        failed(starts.answered(answered("approve", "permission_mode" to JsonPrimitive("bypass"))),
            "permission_mode_above_parent")
        failed(starts.answered(answered("approve", "message" to JsonPrimitive(" "))), "invalid_message")
        failed(starts.answered(answered("approve", session = null)), "not_found")
        failed(starts.answered(answered("approve", session = Uuid.random())), "not_found")
        repository.sessions[parentId] = repository.sessions.getValue(parentId).copy(ownerId = BOB.toString())
        failed(starts.answered(answered("approve")), "not_found")
        repository.sessions[parentId] = repository.sessions.getValue(parentId).copy(ownerId = ALICE.toString())
        daemons.offline(LAPTOP)
        assertEquals(
            "the session could not be started: Alice's laptop is offline: its Ostrom daemon is not connected. " +
                "Start it on the device, or choose another one. (device_offline)",
            starts.answered(answered("approve")),
        )
        cancelDevices = true
        assertFailsWith<CancellationException> { starts.answered(answered("approve")) }
    }

    @Test
    fun aWaitShapedByOtherMeansIsReadFromItsDefaultsAndChecked() = runTest {
        parent()
        online()
        val bare = WaitSpec(
            "Start?",
            fields = listOf(
                WaitField("start_device", WaitFieldType.CHOICE, "Device", options = listOf(LAPTOP.toString())),
                WaitField("start_folder", WaitFieldType.CHOICE, "Folder", options = listOf("f1")),
                WaitField("permission_mode", WaitFieldType.CHOICE, "Mode", default = JsonPrimitive("ask"),
                    options = listOf("ask")),
                WaitField("message", WaitFieldType.TEXT, "Message", default = JsonPrimitive("Hi")),
            ),
            actions = listOf(
                WaitAction("refuse", "No"),
                WaitAction("approve", "Yes"),
                WaitAction("approve_always", "Always"),
            ),
        )
        assertTrue(starts.reacts(wait(bare, parentId)))
        val answer = { values: Map<String, JsonElement> ->
            wait(bare, parentId, WaitAnswer("approve", values, ALICE.toString(), clock.now()))
        }
        val noDevice = starts.answered(answer(mapOf("start_folder" to JsonPrimitive("f1"))))
        assertTrue(noDevice!!.endsWith("(invalid_device)"), noDevice)
        val noFolder = starts.answered(answer(mapOf("start_device" to JsonPrimitive(LAPTOP.toString()))))
        assertTrue(noFolder!!.endsWith("(invalid_folder)"), noFolder)
        logins.clear()
        val values = mapOf(
            "start_device" to JsonPrimitive(LAPTOP.toString()),
            "start_folder" to JsonPrimitive("f1"),
            "name" to JsonArray(listOf(JsonPrimitive("x"))),
        )
        assertTrue(starts.answered(answer(values))!!.startsWith("started session \"Started by planner\""))
        val created = repository.sessions.values.single { it.id != parentId }
        assertEquals("claude", created.agent.wire, "The asking session's agent")
        assertTrue(created.prompt!!.contains(" of ${ALICE}."), "Named by id without a login")

        assertFalse(SessionStartsImpl.isStart(wait(bare, null)))
        assertFalse(SessionStartsImpl.isStart(wait(bare.copy(fields = bare.fields.drop(1)), parentId)))
        assertFalse(SessionStartsImpl.isStart(wait(bare.copy(fields = bare.fields.take(1)), parentId)))
        assertFalse(SessionStartsImpl.isStart(wait(bare.copy(actions = bare.actions.take(2)), parentId)))
    }

    @Test
    fun withoutTheDevicesOrTheMembersNoSessionStarts() = runTest {
        parent()
        online()
        val deviceless =
            SessionStartsImpl(agents, repository, create, conversation, waits, null, members, memberLogins, clock)
        val refused = assertFailsWith<OstromException> { deviceless(token, ask, "k") }
        assertEquals("device_target_unsupported", refused.type)
        val memberless =
            SessionStartsImpl(agents, repository, create, conversation, waits, devices, null, memberLogins, clock)
        assertEquals("invalid_effective_member", assertFailsWith<OstromException> { memberless(token, ask, "k") }.type)
    }

    @Test
    fun aParentWithAStandingApprovalStillChecksItsDevice() = runTest {
        parent { it.copy(permissionBypass = PermissionBypass(ALICE.toString(), null, clock.now())) }
        refusal("device_offline")
        assertEquals(1, repository.sessions.size)
        assertEquals(AgentKind.CLAUDE, repository.sessions.getValue(parentId).agent)
    }
}
