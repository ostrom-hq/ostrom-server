// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations

import run.ostrom.server.automations.domain.AnswerWaitUseCase
import run.ostrom.server.kernel.sessions.CloudSessionWakes
import run.ostrom.server.kernel.sessions.PendingWaitAnswers
import run.ostrom.server.automations.fakes.RecordingWakes
import run.ostrom.server.automations.domain.AskWait
import run.ostrom.server.automations.domain.AskWaitUseCase
import run.ostrom.server.automations.domain.CreateOutcome
import run.ostrom.server.automations.domain.InvalidAssigneeException
import run.ostrom.server.automations.domain.SecretsUnavailableException
import run.ostrom.server.automations.domain.TimedWaitsRepository
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitAction
import run.ostrom.server.automations.domain.WaitAnswer
import run.ostrom.server.automations.domain.WaitEvents
import run.ostrom.server.automations.domain.WaitField
import run.ostrom.server.automations.domain.WaitFieldType
import run.ostrom.server.automations.domain.WaitFilter
import run.ostrom.server.automations.domain.WaitSecret
import run.ostrom.server.automations.domain.WaitSecretSessions
import run.ostrom.server.automations.domain.WaitSessionNotFoundException
import run.ostrom.server.automations.domain.WaitSpec
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.automations.domain.WaitsRepository
import run.ostrom.server.automations.fakes.ALICE
import run.ostrom.server.automations.fakes.BOB
import run.ostrom.server.automations.fakes.ORG_A
import run.ostrom.server.automations.fakes.ORG_B
import run.ostrom.server.automations.fakes.RecordingEvents
import run.ostrom.server.automations.fakes.RecordingOrgEvents
import run.ostrom.server.automations.fakes.alice
import run.ostrom.server.automations.fakes.bob
import run.ostrom.server.automations.fakes.testIdentities
import run.ostrom.server.automations.infrastructure.NoMemberLogins
import run.ostrom.server.automations.infrastructure.WaitsRepositoryImpl
import run.ostrom.server.automations.presentation.AnswerWaitRequest
import run.ostrom.server.automations.presentation.CreateWaitRequest
import run.ostrom.server.automations.presentation.WaitResponse
import run.ostrom.server.automations.presentation.WaitsResponse
import run.ostrom.server.automations.infrastructure.AutomationsWaitSecrets
import run.ostrom.server.automations.infrastructure.AutomationsWaits
import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.kernel.events.OrgEventPublisher
import run.ostrom.server.kernel.events.OrgEventType
import run.ostrom.server.kernel.events.WaitSummaries
import run.ostrom.server.kernel.events.WaitSummary
import run.ostrom.server.kernel.http.ApiError
import run.ostrom.server.kernel.sessions.SessionEndListener
import run.ostrom.server.secrets.domain.SecretCipher
import run.ostrom.server.secrets.infrastructure.AesGcmSecretCipher
import run.ostrom.server.testing.serverTest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.koin.dsl.module
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Against a real PostgreSQL: the repository's SQL and the routes. */
class WaitsPostgresTest {
    private val t0 = Instant.parse("2026-10-30T10:00:00Z")
    private val question = WaitSpec(
        "Review",
        body = "**Plan**",
        fields = listOf(WaitField("feedback", WaitFieldType.TEXT, "Feedback")),
        actions = listOf(WaitAction("approve", "Approve")),
    )

    private fun wait(
        session: String? = "s1",
        createdBy: String = BOB.toString(),
        key: String? = null,
        at: Instant = t0,
        org: Uuid = ORG_A,
    ) = Wait(Uuid.random(), org, "human_request", WaitStatus.OPEN, session, "r1", ALICE.toString(), createdBy, question,
        null, at, null, key)

    @Test
    fun theRepositoryStoresLimitsAndResolvesWaits() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val first = wait(key = "k1")
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(first, 2))
        assertEquals(first, repository.get(ORG_A, first.id))
        assertNull(repository.get(ORG_B, first.id))
        assertEquals(first, repository.findByIdempotencyKey(ORG_A, BOB.toString(), "k1"))
        assertNull(repository.findByIdempotencyKey(ORG_A, ALICE.toString(), "k1"))
        assertEquals(CreateOutcome.DUPLICATE, repository.createWithinLimit(wait(key = "k1"), 2))
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait(at = t0 + 1.minutes), 2))
        assertEquals(CreateOutcome.AT_LIMIT, repository.createWithinLimit(wait(), 2))
        val alone = wait(session = null, at = t0 + 2.minutes)
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(alone, 1))
        assertEquals(CreateOutcome.AT_LIMIT, repository.createWithinLimit(wait(session = null), 1))
        val other = wait(session = null, createdBy = "x", at = t0 - 1.minutes)
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(other, 1))
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait(org = ORG_B), 1))

        val values = mapOf("feedback" to JsonPrimitive("ok"), "n" to JsonPrimitive(2))
        val answer = WaitAnswer("approve", values, ALICE.toString(), t0 + 3.minutes)
        val resolved = repository.resolve(ORG_A, first.id, answer)
        val expected = first.copy(status = WaitStatus.RESOLVED, answer = answer, resolvedAt = answer.answeredAt)
        assertEquals(expected, resolved)
        assertNull(repository.resolve(ORG_A, first.id, answer))
        assertNull(repository.cancel(ORG_A, first.id, t0))
        val cancelled = repository.cancel(ORG_A, alone.id, t0 + 4.minutes)
        assertEquals(WaitStatus.CANCELLED, cancelled?.status)
        assertEquals(t0 + 4.minutes, cancelled?.resolvedAt)
        assertNull(cancelled?.answer)

        val all = repository.list(WaitFilter(ORG_A), null, 10)
        assertEquals(listOf(alone.id, first.id, other.id), all.map { it.id }.filter { it != all[1].id })
        assertEquals(all.drop(1), repository.list(WaitFilter(ORG_A), alone.id, 10))
        assertEquals(listOf(all[1].id), repository.list(open("s1"), null, 10).map { it.id })
        assertEquals(listOf(other.id), repository.list(WaitFilter(ORG_A, involving = "x"), null, 10).map { it.id })
        assertEquals(listOf(other.id), repository.list(WaitFilter(ORG_A, createdBy = "x"), null, 10).map { it.id })
        assertEquals(emptyList(), repository.list(WaitFilter(ORG_A, createdBy = ALICE.toString()), null, 10))
        assertEquals(4, repository.list(WaitFilter(ORG_A, assignee = ALICE.toString(), runId = "r1"), null, 10).size)
        assertEquals(emptyList(), repository.list(WaitFilter(ORG_A, assignee = "x"), null, 10))
    }

    @Test
    fun theNotificationRouterReadsTheWaitsTheJournalNamesInTheirOrganizationOnly() =
        serverTest(listOf(AutomationsModule)) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val summaries = server.koin.get<WaitSummaries>()
            val asked = wait()
            val answered = wait(session = null, at = t0 + 1.minutes)
            val elsewhere = wait(org = ORG_B)
            for (each in listOf(asked, answered, elsewhere)) {
                assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(each, 5))
            }
            repository.resolve(ORG_A, answered.id, WaitAnswer("approve", emptyMap(), ALICE.toString(), t0))
            val ids = setOf(asked.id, answered.id, elsewhere.id).map { it.toString() }.toSet() + "not-a-wait"
            val read = summaries.of(ORG_A, ids).sortedBy { it.open }
            val alice = ALICE.toString()
            assertEquals(
                listOf(
                    WaitSummary(answered.id.toString(), alice, null, "human_request", "human", false, "Review"),
                    WaitSummary(asked.id.toString(), alice, "s1", "human_request", "human", true, "Review"),
                ),
                read,
            )
            assertEquals(emptyList(), summaries.of(ORG_A, emptySet()))
        }

    @Test
    fun eachWaitAskedAnsweredOrWithdrawnIsHeardOnTheFeed() {
        val feed = RecordingOrgEvents()
        serverTest(listOf(AutomationsModule), module { single<OrgEventPublisher> { feed } }) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val asked = wait(key = "e1")
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(asked, 5))
            val again = repository.createWithinLimit(wait(key = "e1"), 5)
            assertEquals(CreateOutcome.DUPLICATE, again, "A duplicate is not heard")
            val alone = wait(session = null).copy(assignee = "agent:x")
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(alone, 5))
            val values = mapOf("feedback" to JsonPrimitive("secret words"))
            repository.resolve(ORG_A, asked.id, WaitAnswer("approve", values, ALICE.toString(), t0))
            val twice = repository.resolve(ORG_A, asked.id, WaitAnswer("approve", emptyMap(), ALICE.toString(), t0))
            assertNull(twice, "Once")
            repository.cancel(ORG_A, alone.id, t0)
            val ended = wait(session = "s9")
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(ended, 5))
            repository.cancelOpenOfSessions(ORG_A, listOf("s9"), t0)

            assertEquals(
                listOf(
                    OrgEventType.WAIT_CREATED to asked.id,
                    OrgEventType.WAIT_CREATED to alone.id,
                    OrgEventType.WAIT_RESOLVED to asked.id,
                    OrgEventType.WAIT_CANCELLED to alone.id,
                    OrgEventType.WAIT_CREATED to ended.id,
                    OrgEventType.WAIT_CANCELLED to ended.id,
                ),
                feed.published.map { (_, event) -> event.type to Uuid.parse(event.subjectId) },
            )
            assertEquals(setOf(ORG_A), feed.published.map { it.first }.toSet())
            val (created, otherAssignee, resolved) = feed.published.map { it.second }
            assertEquals(ALICE, created.memberId, "The assignee's event")
            assertEquals(
                mapOf(
                    "waitId" to asked.id.toString(),
                    "sessionId" to "s1",
                    "waitKind" to "human_request",
                    "assigneeId" to ALICE.toString(),
                ),
                created.data.mapValues { it.value.jsonPrimitive.content },
            )
            assertNull(otherAssignee.memberId, "An assignee that is not a member id")
            assertNull(otherAssignee.data["sessionId"])
            assertEquals("approve", resolved.data["action"]?.jsonPrimitive?.content)
            assertFalse("secret words" in resolved.data.toString(), "Never the answer's values")
        }
    }

    @Test
    fun aListingNamesTheSessionsItReads() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val first = wait(session = "s-1", at = t0)
        val reopened = wait(session = "s-1~r2", at = t0 + 1.minutes)
        val resumed = wait(session = "s-1~r3", at = t0 + 2.minutes)
        for (wait in listOf(first, reopened, resumed)) {
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait, 5))
        }

        val listed = repository.list(WaitFilter(ORG_A, sessionIds = listOf("s-1", "s-1~r2")), null, 10).map { it.id }
        assertEquals(listOf(reopened.id, first.id), listed, "Only the sessions named")
        val one = repository.list(WaitFilter(ORG_A, sessionIds = listOf("s-1~r3")), null, 10).map { it.id }
        assertEquals(listOf(resumed.id), one)
        assertEquals(emptyList(), repository.list(WaitFilter(ORG_A, sessionIds = listOf("s-1~r")), null, 10))

        // The limit counts the sessions named with the wait's own: a launch's segments, not another launch's.
        val launch = listOf("s-1", "s-1~r2")
        assertEquals(CreateOutcome.AT_LIMIT, repository.createWithinLimit(wait(session = "s-1~r2"), 2, launch))
        assertEquals(CreateOutcome.AT_LIMIT, repository.createWithinLimit(wait(session = "s-1~r4"), 2, launch))
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait(session = "s-1~r4"), 2, listOf("s-1~r4")))
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait(session = "s-1~r3"), 2))
    }

    @Test
    fun aSessionThatEndsCancelsItsOpenWaitsInOneUpdate() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val first = wait(session = "s-1")
        val reopened = wait(session = "s-1~r2", at = t0 + 1.minutes)
        val answered = wait(session = "s-1~r2", at = t0 + 2.minutes)
        val other = wait(session = "s-2")
        val elsewhere = wait(session = "s-1", org = ORG_B)
        for (wait in listOf(first, reopened, answered, other, elsewhere)) repository.createWithinLimit(wait, 5)
        repository.resolve(ORG_A, answered.id, WaitAnswer("approve", emptyMap(), ALICE.toString(), t0))

        server.koin.get<SessionEndListener>().ended(ORG_A, listOf("s-1", "s-1~r2"))
        val cancelled = repository.list(WaitFilter(ORG_A, status = WaitStatus.CANCELLED), null, 10)
        assertEquals(setOf(first.id, reopened.id), cancelled.map { it.id }.toSet())
        assertTrue(cancelled.all { it.resolvedAt != null && it.answer == null })
        assertEquals(WaitStatus.RESOLVED, repository.get(ORG_A, answered.id)?.status)
        assertEquals(WaitStatus.OPEN, repository.get(ORG_A, other.id)?.status)
        assertEquals(WaitStatus.OPEN, repository.get(ORG_B, elsewhere.id)?.status)
        assertEquals(emptyList(), repository.cancelOpenOfSessions(ORG_A, listOf("s-1", "s-1~r2"), t0), "Once")
    }

    @Test
    fun anAnswerInASessionIsTakenOnceOldestFirst() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val first = wait(session = "s-1")
        val second = wait(session = "s-1~r2", at = t0 + 1.minutes)
        val alone = wait(session = null)
        val elsewhere = wait(session = "s-1", org = ORG_B)
        for (wait in listOf(first, second, alone, elsewhere)) repository.createWithinLimit(wait, 5)
        val segments = listOf("s-1", "s-1~r2")
        assertTrue(repository.hasOpen(ORG_A, segments))
        assertEquals(emptyList(), repository.takeAnswered(ORG_A, segments, 10))

        fun answer(at: Instant) = WaitAnswer("approve", emptyMap(), ALICE.toString(), at)
        repository.resolve(ORG_A, second.id, answer(t0 + 2.minutes))
        repository.resolve(ORG_A, first.id, answer(t0 + 3.minutes))
        repository.resolve(ORG_A, alone.id, answer(t0 + 1.minutes))
        repository.resolve(ORG_B, elsewhere.id, answer(t0 + 1.minutes))
        assertFalse(repository.hasOpen(ORG_A, segments))
        assertEquals(listOf(second.id), repository.takeAnswered(ORG_A, segments, 1).map { it.id }, "Oldest answer")
        assertEquals(listOf(first.id), repository.takeAnswered(ORG_A, segments, 10).map { it.id })
        assertEquals(emptyList(), repository.takeAnswered(ORG_A, segments, 10), "Once")
        assertEquals(listOf(elsewhere.id), repository.takeAnswered(ORG_B, segments, 10).map { it.id })
    }

    @Test
    fun anAnswerTheServerReactsToIsHandedOverOnceItsLineIsKept() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val asked = wait(session = "s-1")
        val elsewhere = wait(session = "s-1", org = ORG_B)
        for (wait in listOf(asked, elsewhere)) repository.createWithinLimit(wait, 5)
        val answer = WaitAnswer("approve", emptyMap(), ALICE.toString(), t0 + 1.minutes)
        assertEquals(null, repository.react(ORG_A, asked.id, "too early"), "Open: nothing to react to")

        repository.resolve(ORG_A, asked.id, answer, wake = false)
        assertEquals(emptyList(), repository.takeAnswered(ORG_A, listOf("s-1"), 10), "Not before its line")
        assertEquals(null, repository.react(ORG_B, asked.id, "crossed"), "Another organization's")
        assertEquals("started", repository.react(ORG_A, asked.id, "started")?.outcome)
        assertEquals(null, repository.react(ORG_A, asked.id, "again"), "Kept once")
        val taken = repository.takeAnswered(ORG_A, listOf("s-1"), 10).single()
        assertEquals("started", taken.outcome)
        assertEquals(null, repository.get(ORG_B, elsewhere.id)?.outcome)
    }

    @Test
    fun anAnswerNotHandedOverIsPendingForItsSessionSinceItsResolution() =
        serverTest(listOf(AutomationsModule)) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val pending = server.koin.get<PendingWaitAnswers>()
            val asked = wait(session = "c-1")
            repository.createWithinLimit(asked, 5)
            assertFalse(pending.answeredSince(ORG_A, "c-1", t0), "Open, not answered")
            repository.resolve(ORG_A, asked.id, WaitAnswer("approve", emptyMap(), ALICE.toString(), t0 + 2.minutes))

            assertTrue(pending.answeredSince(ORG_A, "c-1", t0 + 1.minutes))
            assertFalse(pending.answeredSince(ORG_A, "c-1", t0 + 2.minutes), "Resolved before the execution started")
            assertFalse(pending.answeredSince(ORG_B, "c-1", t0), "Another organization's")
            assertFalse(pending.answeredSince(ORG_A, "c-2", t0), "Another session's")
            repository.takeAnswered(ORG_A, listOf("c-1"), 10)
            assertFalse(pending.answeredSince(ORG_A, "c-1", t0), "Handed over")
        }

    private fun open(session: String) = WaitFilter(ORG_A, status = WaitStatus.OPEN, sessionId = session)

    @Test
    fun withoutAMemberDirectoryAWaitIsOnlyAskedOfItsAsker() = serverTest(listOf(AutomationsModule)) { server ->
        val ask = server.koin.get<AskWaitUseCase>()
        val toAlice = AskWait(question, assignee = ALICE.toString())
        assertFailsWith<InvalidAssigneeException> { ask.ask(bob, toAlice, null) }
        val own = ask.ask(bob, AskWait(question), null).wait
        val answers = server.koin.get<AnswerWaitUseCase>()
        assertEquals(WaitStatus.RESOLVED, answers.answer(bob, own.id, "approve", emptyMap()).status)
        val other = ask.ask(bob, AskWait(question), null).wait
        assertEquals(WaitStatus.CANCELLED, answers.cancel(bob, other.id).status)
        // Nor by username, nor in a session: without the orgs and sessions modules no one is named nor known.
        assertFailsWith<InvalidAssigneeException> { ask.ask(bob, AskWait(question, assignee = "alice"), null) }
        assertFailsWith<WaitSessionNotFoundException> { ask.ask(bob, AskWait(question, sessionId = "s1"), null) }
        assertEquals(emptyMap(), NoMemberLogins.loginsOf(ORG_A, listOf(BOB)))
    }

    private suspend fun HttpClient.ask(token: String, request: CreateWaitRequest, key: String? = null): HttpResponse =
        post("/api/v1/waits") {
            bearerAuth(token)
            if (key != null) header("Idempotency-Key", key)
            contentType(ContentType.Application.Json)
            setBody(request)
        }

    private suspend fun HttpClient.answer(token: String, id: String, request: AnswerWaitRequest): HttpResponse =
        post("/api/v1/waits/$id/answer") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(request)
        }

    @Test
    fun anAnswerWakesItsSessionOnceAndACancelNone() {
        val wakes = RecordingWakes()
        val overrides = module {
            includes(testIdentities)
            single<CloudSessionWakes> { wakes }
        }
        serverTest(listOf(AutomationsModule), overrides) { server ->
            val client = server.client
            val asked = CreateWaitRequest(question, sessionId = "s1", assignee = ALICE.toString())
            val wait = client.ask("agent", asked).body<WaitResponse>()
            val cancelled = client.ask("agent", asked).body<WaitResponse>()
            val approve = AnswerWaitRequest("approve", mapOf("feedback" to JsonPrimitive("Go")))
            assertEquals(HttpStatusCode.OK, client.answer("alice", wait.id, approve).status)
            assertEquals(HttpStatusCode.OK, client.answer("alice", wait.id, approve).status, "The same answer again")
            client.post("/api/v1/waits/${cancelled.id}/cancel") { bearerAuth("agent") }
            assertEquals(listOf("s1" to Uuid.parse(wait.id)), wakes.woken)
        }
    }

    @Test
    fun theApiAsksListsAnswersAndCancels() {
        val events = RecordingEvents()
        val overrides = module {
            includes(testIdentities)
            single<WaitEvents> { events }
        }
        serverTest(listOf(AutomationsModule), overrides) { server ->
            // A session's end tells the bound events of what it cancels (none here).
            server.koin.get<SessionEndListener>().ended(ORG_A, listOf("s-none"))
            assertTrue(events.seen.isEmpty())
            val client = server.client
            val request = CreateWaitRequest(question, sessionId = "s1", assignee = ALICE.toString())
            val created = client.ask("agent", request, key = "k1")
            assertEquals(HttpStatusCode.Created, created.status)
            val wait = created.body<WaitResponse>()
            assertEquals("open", wait.status)
            assertEquals(BOB.toString(), wait.createdBy)
            val replay = client.ask("agent", request, key = "k1")
            assertEquals(HttpStatusCode.OK, replay.status)
            assertEquals("true", replay.headers["Idempotency-Replayed"])
            assertEquals(wait, replay.body<WaitResponse>())

            val mine = client.get("/api/v1/waits?mine=true") { bearerAuth("alice") }.body<WaitsResponse>()
            assertEquals(listOf(wait.id), mine.items.map { it.id })
            assertNull(mine.next)
            val asked = client.get("/api/v1/waits?sessionId=s1&limit=1") { bearerAuth("reader") }.body<WaitsResponse>()
            assertEquals(listOf(wait.id), asked.items.map { it.id })
            assertEquals(wait, client.get("/api/v1/waits/${wait.id}") { bearerAuth("alice") }.body<WaitResponse>())

            assertEquals(HttpStatusCode.Forbidden, client.answer("agent", wait.id, AnswerWaitRequest("approve")).status)
            val approve = AnswerWaitRequest("approve")
            assertEquals(HttpStatusCode.Forbidden, client.answer("writer", wait.id, approve).status)
            assertEquals(HttpStatusCode.Forbidden, client.answer("davekey", wait.id, approve).status)
            // S2-52: a personal token holding waits:write is still not a person answering.
            val byToken = client.answer("alicekey", wait.id, approve)
            assertEquals(HttpStatusCode.Forbidden, byToken.status)
            assertEquals("forbidden", byToken.body<ApiError>().error.type)
            assertEquals(HttpStatusCode.BadRequest, client.answer("alice", wait.id, AnswerWaitRequest("reject")).status)
            val values = mapOf("feedback" to JsonPrimitive("Go"))
            val answered = client.answer("alice", wait.id, AnswerWaitRequest("approve", values))
            assertEquals(HttpStatusCode.OK, answered.status)
            val resolved = answered.body<WaitResponse>()
            assertEquals("resolved", resolved.status)
            assertEquals("Go", resolved.answer?.values?.get("feedback")?.let { (it as JsonPrimitive).content })
            assertEquals(ALICE.toString(), resolved.answer?.author)
            assertEquals(resolved, client.answer("aliceapp", wait.id, AnswerWaitRequest("approve", values)).body())
            assertEquals(HttpStatusCode.Conflict, client.answer("dave", wait.id, AnswerWaitRequest("approve")).status)

            val other = client.ask("bob", CreateWaitRequest(question)).body<WaitResponse>()
            assertEquals(BOB.toString(), other.assignee)
            val cancel = client.post("/api/v1/waits/${other.id}/cancel") { bearerAuth("agent") }
            assertEquals("cancelled", cancel.body<WaitResponse>().status)
            val again = client.post("/api/v1/waits/${other.id}/cancel") { bearerAuth("bob") }
            assertEquals(HttpStatusCode.Conflict, again.status)
            val history = client.get("/api/v1/waits?status=all&limit=1") { bearerAuth("bob") }.body<WaitsResponse>()
            assertEquals(listOf(other.id), history.items.map { it.id })
            assertEquals(other.id, history.next)
            val rest = client.get("/api/v1/waits?status=all&before=${history.next}") { bearerAuth("bob") }
            assertEquals(listOf(wait.id), rest.body<WaitsResponse>().items.map { it.id })
            assertEquals(listOf("created", "resolved", "created", "cancelled"), events.seen.map { it.first })
        }
    }

    @Test
    fun anotherOrganizationsWaitsAreNeitherSeenNorWritten() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(wait(), 10))
        val jdbc = server.koin.get<JdbcDatabase>()
        val waits = AutomationsWaits
        suspend fun count(org: Uuid) = jdbc.inOrg(org) { waits.selectAll().count() }
        assertEquals(1L, count(ORG_A))
        // No WHERE org_id: the policy alone hides organization A's waits.
        assertEquals(0L, count(ORG_B))
        // A write for another organization is refused.
        assertFailsWith<Exception> {
            jdbc.inOrg(ORG_B) {
                waits.insert {
                    it[waits.id] = Uuid.random()
                    it[waits.orgId] = ORG_A
                    it[waits.kind] = "k"
                    it[waits.status] = "open"
                    it[waits.assignee] = "a"
                    it[waits.createdBy] = "b"
                    it[waits.question] = "{}"
                    it[waits.createdAt] = t0
                }
            }
        }
        // B's update reaches none of A's waits.
        val touched = jdbc.inOrg(ORG_B) { waits.update { it[waits.status] = "cancelled" } }
        assertEquals(0, touched)
    }

    @Test
    fun refusalsMapToStatuses() = serverTest(listOf(AutomationsModule), testIdentities) { server ->
        val client = server.client
        val wait = client.ask("bob", CreateWaitRequest(question)).body<WaitResponse>()
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/waits").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/waits") { bearerAuth("cloud") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.ask("reader", CreateWaitRequest(question)).status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/waits") { bearerAuth("nobody") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/waits/${wait.id}") { bearerAuth("alice") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/waits/${wait.id}") { bearerAuth("carol") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/waits/nope") { bearerAuth("bob") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/waits?before=nope") { bearerAuth("bob") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/waits?status=done") { bearerAuth("bob") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/waits?assignee=all") { bearerAuth("bob") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/waits?assignee=all") { bearerAuth("dave") }.status)
        val stranger = CreateWaitRequest(question, assignee = "00000000-0000-0000-0000-000000000000")
        assertEquals(HttpStatusCode.BadRequest, client.ask("bob", stranger).status)
        assertEquals(HttpStatusCode.BadRequest, client.ask("bob", CreateWaitRequest(question.copy(title = ""))).status)
        assertEquals(HttpStatusCode.BadRequest, client.ask("bob", CreateWaitRequest(question), key = "a b").status)
        val malformed = client.post("/api/v1/waits") {
            bearerAuth("bob")
            contentType(ContentType.Application.Json)
            setBody("""{"question":{"title":"x","fields":[{"id":"a","type":"slider","label":"S"}]}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
    }

    private val sentinel = "S3NTINEL-pa55w0rd-sql"
    private val secretQuestion = WaitSpec(
        "Access",
        fields = listOf(WaitField("shop_password", WaitFieldType.SECRET, "Password", oneTime = true)),
    )

    private fun secret(name: String, at: Instant, oneTime: Boolean = false, value: String = sentinel) =
        WaitSecret("OSTROM_WAIT_$name", name.lowercase(), value, oneTime, at + 24.hours)

    @Test
    fun aSecretIsSealedAtRestServedToItsOwnerOnceAndPurged() {
        val cipher = module {
            single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) }
            single<WaitSecretSessions> { WaitSecretSessions { _, _ -> "claude" } }
        }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val timed = server.koin.get<TimedWaitsRepository>()
            val asked = wait().copy(question = secretQuestion)
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(asked, 5))
            val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            val secrets = listOf(secret("SHOP_PASSWORD", t0, oneTime = true), secret("API_KEY", t0, value = "key-1"))
            assertEquals(answer, repository.resolve(ORG_A, asked.id, answer, secrets)?.answer)
            // At rest: sealed, bound to the session, and invisible to another organization.
            val jdbc = server.koin.get<JdbcDatabase>()
            val secretRows = AutomationsWaitSecrets
            val stored = jdbc.inOrg(ORG_A) {
                secretRows.select(secretRows.value, secretRows.ownerId).orderBy(secretRows.envName to SortOrder.ASC)
                    .map { it[secretRows.value] to it[secretRows.ownerId] }
            }
            assertEquals(listOf(BOB.toString(), BOB.toString()), stored.map { it.second })
            assertTrue(stored.none { sentinel in it.first || "key-1" in it.first }, stored.toString())
            assertEquals(0L, jdbc.inOrg(ORG_B) { secretRows.selectAll().count() })
            val owner = BOB.toString()
            assertTrue(repository.serveSecrets(ORG_A, "s1", ALICE.toString(), t0).values.isEmpty())
            assertTrue(repository.serveSecrets(ORG_A, "s2", owner, t0).values.isEmpty())
            val served = repository.serveSecrets(ORG_A, "s1", owner, t0 + 1.minutes)
            val expected = mapOf("OSTROM_WAIT_API_KEY" to "key-1", "OSTROM_WAIT_SHOP_PASSWORD" to sentinel)
            assertEquals(expected, served.values)
            assertEquals(setOf("OSTROM_WAIT_SHOP_PASSWORD"), served.oneTime)
            // The one-time value is gone; the other stays until it expires, then is never served.
            assertEquals(setOf("OSTROM_WAIT_API_KEY"), repository.serveSecrets(ORG_A, "s1", owner, t0).values.keys)
            assertTrue(repository.serveSecrets(ORG_A, "s1", owner, t0 + 25.hours).values.isEmpty())
            assertEquals(0, timed.purgeSecrets(t0 + 1.minutes, 10))
            assertEquals(1, timed.purgeSecrets(t0 + 25.hours, 10))
            assertEquals(0, timed.purgeSecrets(t0 + 25.hours, 10))
        }
    }

    @Test
    fun aSecretOfTheSameNameReplacesTheEarlierOneAndAnAnotherKeyOpensNone() {
        val cipher = module {
            single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) }
            single<WaitSecretSessions> { WaitSecretSessions { _, _ -> "claude" } }
        }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = server.koin.get<WaitsRepository>()
            suspend fun answered(value: String, at: Instant) {
                val asked = wait(at = at).copy(question = secretQuestion)
                repository.createWithinLimit(asked, 5)
                val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), at)
                repository.resolve(ORG_A, asked.id, answer, listOf(secret("SHOP_PASSWORD", at, value = value)))
            }
            answered("one", t0)
            answered("two", t0 + 1.minutes)
            assertEquals(
                mapOf("OSTROM_WAIT_SHOP_PASSWORD" to "two"),
                repository.serveSecrets(ORG_A, "s1", BOB.toString(), t0).values,
            )
            // Another key does not open what this one sealed: nothing is served.
            val otherKey = AesGcmSecretCipher(ByteArray(32) { 1 })
            val other = WaitsRepositoryImpl(server.koin.get(), server.koin.get(), otherKey)
            assertTrue(other.serveSecrets(ORG_A, "s1", BOB.toString(), t0).values.isEmpty())
        }
    }

    @Test
    fun aSecretForNoWaitKeepsNothingAndOneForAWaitWithoutASessionIsRefused() {
        val cipher = module { single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) } }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            assertNull(repository.resolve(ORG_A, Uuid.random(), answer, listOf(secret("SHOP_PASSWORD", t0))))
            val sessionless = wait(session = null).copy(question = secretQuestion)
            assertEquals(CreateOutcome.CREATED, repository.createWithinLimit(sessionless, 5))
            assertFailsWith<IllegalStateException> {
                repository.resolve(ORG_A, sessionless.id, answer, listOf(secret("SHOP_PASSWORD", t0)))
            }
            assertEquals(WaitStatus.OPEN, repository.get(ORG_A, sessionless.id)?.status)
            // With a key, an answer without a secret seals nothing.
            val plain = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            assertEquals(WaitStatus.RESOLVED, repository.resolve(ORG_A, sessionless.id, plain)?.status)
        }
    }

    @Test
    fun aOneTimeSecretIsServedByTheReplicaThatDeletesItsRowOnly() {
        val cipher = module {
            single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) }
            single<WaitSecretSessions> { WaitSecretSessions { _, _ -> "claude" } }
        }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val asked = wait().copy(question = secretQuestion)
            repository.createWithinLimit(asked, 5)
            val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            repository.resolve(ORG_A, asked.id, answer, listOf(secret("SHOP_PASSWORD", t0, oneTime = true)))
            val owner = BOB.toString()
            val served = (1..4).map { repository.serveSecrets(ORG_A, "s1", owner, t0 + 1.minutes) }
            assertEquals(1, served.count { it.values.isNotEmpty() }, "Served once, whoever asks first")
        }
    }

    @Test
    fun consumersAtOnceShareNoOneTimeSecretAndEachGetsTheOthers() {
        val cipher = module {
            single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) }
            single<WaitSecretSessions> { WaitSecretSessions { _, _ -> "claude" } }
        }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = server.koin.get<WaitsRepository>()
            val asked = wait().copy(question = secretQuestion)
            repository.createWithinLimit(asked, 5)
            val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            val secrets = listOf(secret("SHOP_PASSWORD", t0, oneTime = true), secret("API_KEY", t0))
            repository.resolve(ORG_A, asked.id, answer, secrets)
            val owner = BOB.toString()
            // Four consumers on four connections at once: the claim's locks make them take turns.
            val served = coroutineScope {
                (1..4).map {
                    async(Dispatchers.IO) { repository.serveSecrets(ORG_A, "s1", owner, t0 + 1.minutes) }
                }.awaitAll()
            }
            val once = served.filter { "OSTROM_WAIT_SHOP_PASSWORD" in it.values }
            assertEquals(1, once.size, "The one-time secret is served once")
            assertEquals(setOf("OSTROM_WAIT_SHOP_PASSWORD"), once.single().oneTime)
            assertTrue(served.all { it.values["OSTROM_WAIT_API_KEY"] == sentinel }, "The kept one, to each")
        }
    }

    @Test
    fun aSessionWithMoreSecretsThanAPageGetsThemAll() {
        val cipher = module {
            single<SecretCipher> { AesGcmSecretCipher(ByteArray(32) { 9 }) }
            single<WaitSecretSessions> { WaitSecretSessions { _, _ -> "claude" } }
        }
        serverTest(listOf(AutomationsModule), cipher) { server ->
            val repository = WaitsRepositoryImpl(server.koin.get(), server.koin.get(), server.koin.get(), 2)
            val asked = wait().copy(question = secretQuestion)
            repository.createWithinLimit(asked, 5)
            val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
            val secrets = listOf("A", "B", "C", "D", "E").map { secret(it, t0, oneTime = it in setOf("B", "E")) }
            repository.resolve(ORG_A, asked.id, answer, secrets)
            val owner = BOB.toString()
            // Three pages of two: none left out, the one-time ones of every page consumed.
            val first = repository.serveSecrets(ORG_A, "s1", owner, t0 + 1.minutes)
            assertEquals(listOf("A", "B", "C", "D", "E").map { "OSTROM_WAIT_$it" }.toSet(), first.values.keys)
            assertEquals(setOf("OSTROM_WAIT_B", "OSTROM_WAIT_E"), first.oneTime)
            val second = repository.serveSecrets(ORG_A, "s1", owner, t0 + 1.minutes)
            assertEquals(setOf("OSTROM_WAIT_A", "OSTROM_WAIT_C", "OSTROM_WAIT_D"), second.values.keys)
        }
    }

    @Test
    fun withoutAKeyNoSecretIsKeptAndTheWaitStaysOpen() = serverTest(listOf(AutomationsModule)) { server ->
        val repository = server.koin.get<WaitsRepository>()
        val asked = wait().copy(question = secretQuestion)
        repository.createWithinLimit(asked, 5)
        val answer = WaitAnswer("done", mapOf("shop_password" to JsonPrimitive("provided")), BOB.toString(), t0)
        assertFailsWith<SecretsUnavailableException> {
            repository.resolve(ORG_A, asked.id, answer, listOf(secret("SHOP_PASSWORD", t0)))
        }
        assertEquals(WaitStatus.OPEN, repository.get(ORG_A, asked.id)?.status)
        assertTrue(repository.serveSecrets(ORG_A, "s1", BOB.toString(), t0).values.isEmpty())
        // An answer without a secret needs no key.
        assertEquals(WaitStatus.RESOLVED, repository.resolve(ORG_A, asked.id, answer)?.status)
    }
}
