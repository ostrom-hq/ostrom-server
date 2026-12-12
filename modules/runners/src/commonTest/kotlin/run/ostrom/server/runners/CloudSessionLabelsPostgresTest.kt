// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.jdbc.selectAll
import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.fakes.testIdentities
import run.ostrom.server.runners.infrastructure.RunnersSessionLabels
import run.ostrom.server.runners.infrastructure.sessionLabels
import run.ostrom.server.runners.infrastructure.sessionList
import run.ostrom.server.runners.presentation.CloudSessionResponse
import run.ostrom.server.runners.presentation.CloudSessionsResponse
import run.ostrom.server.runners.presentation.CreateCloudSessionRequest
import run.ostrom.server.testing.plan
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Labels on cloud sessions (`runners.cloud.labels.v1`, TeamCode's `cloud_session_labels`) against a real PostgreSQL:
 * given at creation, returned by every answer, filtered by `label`, part of the idempotency digest whatever their
 * order, and confined to their organization.
 */
class CloudSessionLabelsPostgresTest {
    private val labels = mapOf("orchestrator.task" to "1234", "team" to "a=b")

    private suspend fun HttpClient.create(request: CreateCloudSessionRequest, key: String? = null) =
        post("/api/v1/cloud/sessions") {
            bearerAuth("alice")
            if (key != null) header("Idempotency-Key", key)
            contentType(ContentType.Application.Json)
            setBody(request)
        }

    private suspend fun HttpClient.list(query: String) =
        get("/api/v1/cloud/sessions?$query") { bearerAuth("alice") }

    private suspend fun HttpResponse.assertRefused(type: String) {
        assertEquals(HttpStatusCode.BadRequest, status, bodyAsText())
        assertTrue("\"$type\"" in bodyAsText(), bodyAsText())
    }

    @Test
    fun aSessionKeepsItsLabelsInEveryAnswerAndTheListFiltersOnThem() =
        serverTest(listOf(RunnersModule), testIdentities) { server ->
            val http = server.client
            val created = http.create(CreateCloudSessionRequest(agent = "codex", name = "Labelled", labels = labels))
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val session = created.body<CloudSessionResponse>()
            assertEquals(labels, session.labels)
            val plain = http.create(CreateCloudSessionRequest(agent = "codex", name = "Plain"))
                .body<CloudSessionResponse>()
            assertNull(plain.labels, "No labels, none shown")

            val read = http.get("/api/v1/cloud/sessions/${session.id}") { bearerAuth("alice") }
            assertEquals(labels, read.body<CloudSessionResponse>().labels)
            val paused = http.post("/api/v1/cloud/sessions/${session.id}/pause") { bearerAuth("alice") }
            assertEquals(labels, paused.body<CloudSessionResponse>().labels, "A write's answer reads them too")

            suspend fun listed(query: String) = http.list(query).body<CloudSessionsResponse>().items.map { it.id }
            assertEquals(listOf(plain.id, session.id), listed("limit=10"))
            assertEquals(listOf(session.id), listed("label=orchestrator.task=1234"))
            // The value is what follows the first `=`, and every label must match.
            assertEquals(listOf(session.id), listed("label=orchestrator.task=1234&label=team=a%3Db"))
            assertEquals(emptyList(), listed("label=orchestrator.task=1234&label=team=a"))
            assertEquals(emptyList(), listed("label=orchestrator.task=12345"))
            assertEquals(
                labels,
                http.list("label=team=a%3Db").body<CloudSessionsResponse>().items.single().labels,
            )

            http.list("label=orchestrator.task").assertRefused("invalid_label")
            http.list((1..17).joinToString("&") { "label=k$it=v" }).assertRefused("invalid_label")
            // The directory shows no label: it takes no label filter either.
            http.list("scope=org&label=team=a").assertRefused("invalid_query")
        }

    @Test
    fun malformedLabelsAreRefusedAsTeamCodes() = serverTest(listOf(RunnersModule), testIdentities) { server ->
        val http = server.client
        val refused = listOf(
            (1..17).associate { "k$it" to "v" },
            mapOf("Task" to "1"),
            mapOf("task-" to "1"),
            mapOf("a".repeat(64) to "1"),
            mapOf("task" to "v".repeat(257)),
            mapOf("task" to "a\nb"),
        )
        for (bad in refused) {
            http.create(CreateCloudSessionRequest(agent = "codex", labels = bad)).assertRefused("invalid_label")
        }
        val edge = (1..15).associate { "k$it" to "v" } + ("a".repeat(63) to "v".repeat(256))
        val accepted = http.create(CreateCloudSessionRequest(agent = "codex", labels = edge))
        assertEquals(HttpStatusCode.Created, accepted.status, accepted.bodyAsText())
        assertEquals(edge, accepted.body<CloudSessionResponse>().labels)
    }

    @Test
    fun theIdempotencyDigestSortsTheLabels() = serverTest(listOf(RunnersModule), testIdentities) { server ->
        val http = server.client
        fun request(labels: Map<String, String>) = CreateCloudSessionRequest(agent = "codex", labels = labels)
        val first = http.create(request(mapOf("a" to "1", "b" to "2")), "k1")
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val reordered = http.create(request(mapOf("b" to "2", "a" to "1")), "k1")
        assertEquals(HttpStatusCode.Accepted, reordered.status, reordered.bodyAsText())
        assertEquals("true", reordered.headers["Idempotency-Replayed"])
        assertEquals(first.body<CloudSessionResponse>().id, reordered.body<CloudSessionResponse>().id)
        val other = http.create(request(mapOf("a" to "1")), "k1")
        assertEquals(HttpStatusCode.UnprocessableEntity, other.status, other.bodyAsText())
        assertTrue("idempotency_conflict" in other.bodyAsText())
    }

    @Test
    fun anotherOrganizationNeitherSeesNorFiltersOnTheLabels() = serverTest(listOf(RunnersModule)) { server ->
        val repository = server.koin.get<CloudSessionsRepository>()
        val ofA = session().copy(labels = labels)
        val ofB = session(orgId = ORG_B).copy(labels = labels)
        repository.createWithinCap(ofA, 10)
        repository.createWithinCap(ofB, 10)
        val cloud = setOf(SessionKind.CLOUD)

        suspend fun listed(orgId: Uuid) =
            repository.list(orgId, "alice", null, 10, cloud, emptySet(), labels).map { it.id }
        assertEquals(listOf(ofA.id), listed(ORG_A))
        assertEquals(listOf(ofB.id), listed(ORG_B))
        assertEquals(mapOf(ofA.id to labels), repository.labels(ORG_A, listOf(ofA.id, ofB.id)))
        assertEquals(emptyMap(), repository.labels(ORG_B, listOf(ofA.id)))
        assertEquals(emptyMap(), repository.labels(ORG_A, emptyList()), "No read for none")
        // Row-level security: the table shows the organization's rows only.
        val database = server.koin.get<JdbcDatabase>()
        val seen = database.inOrg(ORG_B) {
            RunnersSessionLabels.selectAll().map { it[RunnersSessionLabels.sessionId] }.toSet()
        }
        assertEquals(setOf(ofB.id), seen)
        // The session's own reads leave the labels out: only answers read them.
        assertEquals(emptyMap(), repository.get(ORG_A, ofA.id)?.labels)
    }

    @Test
    fun theFilterAndTheAnswersReadTheLabelsIndexesNeverTheTable() = serverTest(listOf(RunnersModule)) { server ->
        // Fixtures only: thousands of labelled sessions of 40 organizations, and the statistics.
        // No `::` cast and no colon at all: the driver would read `:x` as a named parameter.
        val fixtures = server.database
        fixtures.superuserOutsideTransaction(
            "INSERT INTO runners_sessions (id, org_id, owner_id, name, agent, state, desired_state, epoch, " +
                "generation, idle_timeout_minutes, max_run_minutes, restricted_egress, created_at, updated_at, " +
                "kind) SELECT CAST(md5('session' || i) AS uuid), CASE WHEN i % 40 = 0 THEN CAST('$ORG_A' AS uuid) " +
                "ELSE CAST(md5('org' || (i % 40)) AS uuid) END, 'alice', 's' || i, 'claude', 'paused', 'paused', " +
                "1, 1, 30, 240, false, now(), now(), 'cloud' FROM generate_series(1, 20000) AS i",
            "INSERT INTO runners_session_labels (session_id, org_id, label_key, label_value) SELECT id, org_id, " +
                "'task', 't' || (abs(hashtext(name)) % 2000) FROM runners_sessions",
            "INSERT INTO runners_session_labels (session_id, org_id, label_key, label_value) SELECT id, org_id, " +
                "'team', 'payments' FROM runners_sessions",
        )
        fixtures.superuserOutsideTransaction(
            "VACUUM ANALYZE runners_sessions",
            "VACUUM ANALYZE runners_session_labels",
        )

        val database = server.koin.get<JdbcDatabase>()
        val cloud = setOf(SessionKind.CLOUD)
        val filter = mapOf("task" to "t7", "team" to "payments")
        val filtered = database.inOrg(ORG_A) {
            plan { sessionList(ORG_A, "alice", null, 20, cloud, emptySet(), filter) }
        }
        val ids = (1..20).map { Uuid.random() }
        val answered = database.inOrg(ORG_A) { plan { sessionLabels(ORG_A, ids) } }
        SystemFileSystem.createDirectories(Path("build/reports/explain"))
        SystemFileSystem.sink(Path("build/reports/explain/runners-session-labels.txt")).buffered()
            .use { it.writeString("-- filter\n$filtered\n\n-- answer\n$answered") }
        assertFalse("Seq Scan on runners_session_labels" in filtered, "The filter scans the labels:\n$filtered")
        assertTrue("runners_session_labels_lookup" in filtered, "The filter skips its index:\n$filtered")
        assertFalse("Seq Scan on runners_session_labels" in answered, "The answer scans the labels:\n$answered")
    }
}
