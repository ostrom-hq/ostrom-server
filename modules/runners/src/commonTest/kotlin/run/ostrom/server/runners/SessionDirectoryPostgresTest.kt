// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.koin.dsl.module
import run.ostrom.server.kernel.auth.AgentMember
import run.ostrom.server.kernel.auth.AgentMembers
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.OrgRole
import run.ostrom.server.kernel.auth.PrincipalChannel
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.kernel.auth.TokenAuthenticator
import run.ostrom.server.kernel.config.ConfigSource
import run.ostrom.server.kernel.config.MapConfigSource
import run.ostrom.server.kernel.settings.InstanceSettings
import run.ostrom.server.testing.TestInstanceSettings
import run.ostrom.server.runners.domain.CloudSessionsRepository
import run.ostrom.server.runners.domain.DIRECTORY_STATES
import run.ostrom.server.runners.domain.SESSIONS_SESSION_SCOPE
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.ALICE
import run.ostrom.server.runners.fakes.BOB
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import run.ostrom.server.runners.fakes.ORG_A_ALLOWED
import run.ostrom.server.runners.fakes.TestOrgResolver
import run.ostrom.server.runners.presentation.CloudSessionDirectoryPage
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The organization's directory (`?scope=org`) against a real PostgreSQL: its reads and its route. */
class SessionDirectoryPostgresTest {
    private val t0 = Instant.parse("2026-12-01T10:00:00Z")
    private val cloudSession = Uuid.parse("00000000-0000-0000-0000-00000000c10d")

    /** The test identities, and agent tokens read as their launch: a new one, and one issued before the scope. */
    private val identities = module {
        single<PrincipalOrgResolver> { TestOrgResolver }
        single<ConfigSource> { MapConfigSource(emptyMap()) }
        single<InstanceSettings> { TestInstanceSettings(ORG_A_ALLOWED) }
        single<TokenAuthenticator> {
            object : TokenAuthenticator {
                override suspend fun authenticate(token: String): AuthenticatedPrincipal? = when (token) {
                    "agent" -> agent(setOf("agent:session", SESSIONS_SESSION_SCOPE))
                    "old-agent" -> agent(setOf("agent:session"))
                    "alice", "bob", "carol" -> AuthenticatedPrincipal(
                        token,
                        PrincipalKind.USER,
                        setOf("user:*"),
                        channel = PrincipalChannel.BROWSER,
                    )
                    "reader" -> AuthenticatedPrincipal("alice", PrincipalKind.SERVICE, setOf("cloud:read"))
                    else -> null
                }
            }
        }
        single<AgentMembers> {
            object : AgentMembers {
                override suspend fun resolve(principal: AuthenticatedPrincipal, orgId: Uuid?) =
                    AgentMember(OrgPrincipal(ORG_A, BOB, OrgRole.MEMBER), "lch_x", cloudSession.toString())
            }
        }
    }

    private fun agent(scopes: Set<String>) = AuthenticatedPrincipal("bob", PrincipalKind.AGENT, scopes, "agent-token")

    @Test
    fun theDirectoryReadsOnePagePerLiveStatusMergedNewestFirstInsideItsOrganization() =
        serverTest(listOf(RunnersModule)) { server ->
            val repository = server.koin.get<CloudSessionsRepository>()
            val live = DIRECTORY_STATES.mapIndexed { index, state ->
                session(state, ownerId = if (index % 2 == 0) "alice" else "bob", createdAt = t0 + index.seconds)
                    .also { repository.createWithinCap(it, 100) }
            }
            repository.createWithinCap(session(SessionState.TERMINATED, createdAt = t0 + 10.seconds), 100)
            repository.createWithinCap(session(SessionState.RUNNING, orgId = ORG_B, createdAt = t0), 100)

            val all = repository.directory(ORG_A, null, null, 10, DIRECTORY_STATES)
            assertEquals(live.reversed().map { it.id }, all.map { it.id })
            assertEquals(live.last().name, all.first().name)
            assertEquals(t0 + 4.seconds, all.first().createdAt)
            val page = repository.directory(ORG_A, null, null, 2, DIRECTORY_STATES)
            assertEquals(live.reversed().take(2).map { it.id }, page.map { it.id })
            val after = repository.directory(ORG_A, null, page.last().id, 10, DIRECTORY_STATES)
            assertEquals(live.reversed().drop(2).map { it.id }, after.map { it.id })
            val bobs = repository.directory(ORG_A, "bob", null, 10, DIRECTORY_STATES)
            assertEquals(listOf(live[3].id, live[1].id), bobs.map { it.id })
            assertEquals(emptyList(), repository.directory(ORG_B, null, live.last().id, 10, DIRECTORY_STATES))
        }

    @Test
    fun anyMemberAndASessionsAgentTokenReadTheDirectory() = serverTest(listOf(RunnersModule), identities) { server ->
        val repository = server.koin.get<CloudSessionsRepository>()
        val alices = session(SessionState.RUNNING, ownerId = ALICE.toString(), createdAt = t0)
        repository.createWithinCap(alices, 10)
        val carols = session(SessionState.PAUSED, orgId = ORG_B, ownerId = "carol")
        repository.createWithinCap(carols, 10)

        for (token in listOf("bob", "reader", "agent")) {
            val answer = server.client.get("/api/v1/cloud/sessions?scope=org") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, answer.status, token)
            val page = answer.body<CloudSessionDirectoryPage>()
            assertEquals(listOf(alices.id.toString()), page.items.map { it.id }, token)
            assertEquals(ALICE.toString(), page.items.single().ownerId)
            assertEquals(t0.toString(), page.items.single().createdAt)
            assertNull(page.next)
            assertTrue("status" !in answer.bodyAsText(), "Nothing but what finds a session")
        }
        val own = server.client.get("/api/v1/cloud/sessions?scope=org&owner=${ALICE}&limit=1") { bearerAuth("bob") }
        assertEquals(1, own.body<CloudSessionDirectoryPage>().items.size)
        val older = session(SessionState.PAUSED, ownerId = ALICE.toString(), createdAt = t0 - 1.seconds)
        repository.createWithinCap(older, 10)
        val first = server.client.get("/api/v1/cloud/sessions?scope=org&limit=1") { bearerAuth("bob") }
        assertEquals(alices.id.toString(), first.body<CloudSessionDirectoryPage>().next, "A full page names the next")
        val other = server.client.get("/api/v1/cloud/sessions?scope=org") { bearerAuth("carol") }
        val items = other.body<CloudSessionDirectoryPage>().items
        assertEquals(listOf(carols.id.toString()), items.map { it.id }, "Its own organization's only")
        val mine = server.client.get("/api/v1/cloud/sessions?scope=own") { bearerAuth("bob") }
        assertEquals(HttpStatusCode.OK, mine.status)
    }

    @Test
    fun theDirectoryRefusesFiltersUnknownScopesAndAgentTokensWithoutTheScope() =
        serverTest(listOf(RunnersModule), identities) { server ->
            suspend fun get(query: String, token: String = "bob") =
                server.client.get("/api/v1/cloud/sessions?$query") { bearerAuth(token) }

            val queries = listOf(
                "scope=org&status=running", "scope=org&kind=cloud", "scope=org&label=a", "scope=team",
                "scope=org&scope=org", "scope=org&owner=a&owner=b", "scope=org&owner=not%20a%20login",
            )
            for (query in queries) {
                val refused = get(query)
                assertEquals(HttpStatusCode.BadRequest, refused.status, query)
                assertTrue("invalid_query" in refused.bodyAsText(), query)
            }
            assertEquals(HttpStatusCode.BadRequest, get("scope=org&limit=0").status)
            assertEquals(HttpStatusCode.BadRequest, get("scope=org&before=${Uuid.random()}").status)
            assertEquals(HttpStatusCode.BadRequest, get("scope=org&before=not-an-id").status)
            val old = get("scope=org", "old-agent")
            assertEquals(HttpStatusCode.Forbidden, old.status)
            assertTrue("credential_scope" in old.bodyAsText())
            assertEquals(HttpStatusCode.Forbidden, get("scope=own", "agent").status, "Never an agent's own list")
            assertEquals(HttpStatusCode.Unauthorized, server.client.get("/api/v1/cloud/sessions?scope=org").status)
        }
}
