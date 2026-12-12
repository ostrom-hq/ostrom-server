// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners

import kotlinx.coroutines.test.runTest
import run.ostrom.server.kernel.auth.AgentMember
import run.ostrom.server.kernel.auth.AgentMembers
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.OrgRole
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.InvalidPageException
import run.ostrom.server.runners.domain.Caller
import run.ostrom.server.runners.domain.InvalidCloudSessionRequestException
import run.ostrom.server.runners.domain.ListSessionDirectoryUseCaseImpl
import run.ostrom.server.runners.domain.RemoteSessionException
import run.ostrom.server.runners.domain.SESSIONS_SESSION_SCOPE
import run.ostrom.server.runners.domain.SessionAgentsImpl
import run.ostrom.server.runners.domain.SessionCredentialScopeException
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.fakes.ALICE
import run.ostrom.server.runners.fakes.BOB
import run.ostrom.server.runners.fakes.InMemoryCloudSessionsRepository
import run.ostrom.server.runners.fakes.ORG_A
import run.ostrom.server.runners.fakes.ORG_B
import run.ostrom.server.runners.fakes.session
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SessionDirectoryTest {
    private val repository = InMemoryCloudSessionsRepository()
    private val logins = Logins(mapOf(ALICE to "alice", BOB to "bob"))
    private val directory = ListSessionDirectoryUseCaseImpl(repository, logins)
    private val caller = Caller(ORG_A, BOB.toString(), false)
    private val t0 = Instant.parse("2026-12-01T10:00:00Z")

    private fun add(state: SessionState, owner: Uuid = ALICE, at: Int = 0, org: Uuid = ORG_A) =
        session(state, orgId = org, ownerId = owner.toString(), createdAt = t0 + at.seconds)
            .also { repository.sessions[it.id] = it }

    @Test
    fun everyMembersLiveSessionsAreListedNewestFirstWithTheirOwnersLogin() = runTest {
        val running = add(SessionState.RUNNING, at = 1)
        val paused = add(SessionState.PAUSED, owner = BOB, at = 2)
        add(SessionState.TERMINATED, at = 3)
        add(SessionState.FAILED, at = 4)
        add(SessionState.RUNNING, at = 5, org = ORG_B)

        val page = directory(caller, null, null, null)

        assertEquals(listOf(paused.id, running.id), page.entries.map { it.id })
        assertEquals(listOf("bob", "alice"), page.entries.map { it.ownerLogin })
        assertEquals(listOf(t0 + 2.seconds, t0 + 1.seconds), page.entries.map { it.createdAt })
        assertNull(page.next, "The last page has no next")
    }

    @Test
    fun aFullPageIsFollowedByTheNextOnlyWhenMoreWereRead() = runTest {
        val sessions = (0 until 3).map { add(SessionState.RUNNING, at = it) }

        val first = directory(caller, null, null, 2)
        assertEquals(listOf(sessions[2].id, sessions[1].id), first.entries.map { it.id })
        assertEquals(sessions[1].id, first.next)
        val second = directory(caller, null, first.next, 2)
        assertEquals(listOf(sessions[0].id), second.entries.map { it.id })
        assertNull(second.next)
        assertNull(directory(caller, null, null, 3).next, "Exactly a page: nothing follows")
        val past = directory(caller, null, sessions[0].id, 2)
        assertEquals(emptyList(), past.entries, "Nothing is older than the oldest")
        assertNull(past.next)
    }

    @Test
    fun oneOwnerIsNamedByMemberIdOrLoginInAnyCase() = runTest {
        add(SessionState.RUNNING, owner = ALICE)
        val bobs = add(SessionState.PAUSED, owner = BOB)

        assertEquals(listOf(bobs.id), directory(caller, BOB.toString(), null, null).entries.map { it.id })
        assertEquals(listOf(bobs.id), directory(caller, "Bob", null, null).entries.map { it.id })
        assertEquals(emptyList(), directory(caller, "nobody", null, null).entries, "A login nobody has lists nothing")
        assertEquals(emptyList(), directory(caller, Uuid.random().toString(), null, null).entries)
    }

    @Test
    fun aMalformedOwnerALimitOutOfBoundsAndAnUnknownCursorAreRefused() = runTest {
        val refused = assertFailsWith<RemoteSessionException> { directory(caller, "not a login!", null, null) }
        assertEquals("invalid_query", refused.type)
        assertFailsWith<InvalidCloudSessionRequestException> { directory(caller, null, null, 0) }
        assertFailsWith<InvalidCloudSessionRequestException> { directory(caller, null, null, 51) }
        assertFailsWith<InvalidPageException> { directory(caller, null, Uuid.random(), null) }
        assertFailsWith<InvalidPageException>("Whoever the owner") { directory(caller, "nobody", Uuid.random(), null) }
        val elsewhere = add(SessionState.RUNNING, org = ORG_B)
        assertFailsWith<InvalidPageException>("Another organization's") { directory(caller, null, elsewhere.id, null) }
    }

    @Test
    fun anOwnerWhoseLoginCannotBeReadIsListedWithoutIt() = runTest {
        val stranger = add(SessionState.RUNNING, owner = Uuid.random())
        val legacy = session(SessionState.RUNNING, ownerId = "legacy", createdAt = t0 - 1.seconds)
        repository.sessions[legacy.id] = legacy

        val page = directory(caller, null, null, null)

        assertEquals(listOf(stranger.id, legacy.id), page.entries.map { it.id })
        assertEquals(listOf(null, null), page.entries.map { it.ownerLogin })
    }

    @Test
    fun aPageWithoutAMemberIdReadsNoLogin() = runTest {
        assertEquals(emptyList(), directory(caller, null, null, null).entries)
        val legacy = session(SessionState.RUNNING, ownerId = "legacy")
        repository.sessions[legacy.id] = legacy
        assertEquals(listOf(null), directory(caller, null, null, null).entries.map { it.ownerLogin })
        assertEquals(0, logins.reads)
    }

    @Test
    fun aSessionsAgentTokenIsItsCloudSessionOrItsLaunchsLocalSession() = runTest {
        val cloud = Uuid.random()
        val local = session(SessionState.RUNNING).copy(launchId = "lch_local").also { repository.sessions[it.id] = it }
        val agents = Agents(
            mapOf(
                "cloud" to AgentMember(OrgPrincipal(ORG_A, ALICE, OrgRole.ADMIN), "lch_cloud", cloud.toString()),
                "local" to AgentMember(OrgPrincipal(ORG_A, ALICE, OrgRole.ADMIN), "lch_local"),
                "garbled" to AgentMember(OrgPrincipal(ORG_A, ALICE, OrgRole.ADMIN), "lch_local", "not-a-session"),
                "none" to AgentMember(OrgPrincipal(ORG_A, ALICE, OrgRole.MEMBER), "lch_none"),
            ),
        )
        val resolver = SessionAgentsImpl(agents, repository)

        val inCloud = resolver.resolve(agent("cloud"))
        assertEquals(cloud, inCloud.sessionId)
        assertEquals(Caller(ORG_A, ALICE.toString(), false), inCloud.caller, "Never an administrator as an agent")
        assertEquals(local.id, resolver.resolve(agent("local")).sessionId)
        assertEquals(local.id, resolver.resolve(agent("garbled")).sessionId, "A cloud id that is no id: its launch")
        assertFailsWith<SessionCredentialScopeException>("No session") { resolver.resolve(agent("none")) }
        assertFailsWith<SessionCredentialScopeException>("Launch ended") { resolver.resolve(agent("ended")) }
        val old = agent("cloud").copy(scopes = setOf("agent:session"))
        val refused = assertFailsWith<SessionCredentialScopeException>("Issued before") { resolver.resolve(old) }
        assertEquals("credential_scope", refused.type)
        val person = AuthenticatedPrincipal("alice", PrincipalKind.USER, setOf(SESSIONS_SESSION_SCOPE))
        assertFailsWith<SessionCredentialScopeException>("A person") { resolver.resolve(person) }
        assertFailsWith<SessionCredentialScopeException>("Without the launches module") {
            SessionAgentsImpl(null, repository).resolve(agent("cloud"))
        }
    }

    private fun agent(id: String) =
        AuthenticatedPrincipal(id, PrincipalKind.AGENT, setOf("agent:session", SESSIONS_SESSION_SCOPE), id)

    /** The launches module's reading of an agent token, by credential. */
    private class Agents(private val members: Map<String, AgentMember>) : AgentMembers {
        override suspend fun resolve(principal: AuthenticatedPrincipal, orgId: Uuid?): AgentMember? =
            members[principal.credentialId]
    }

    /** The members' logins, counting the reads of logins. */
    private class Logins(private val byId: Map<Uuid, String>) : MemberLogins {
        var reads = 0

        override suspend fun idsOf(orgId: Uuid, logins: Collection<String>): Map<String, Uuid> =
            logins.mapNotNull { login -> byId.entries.firstOrNull { it.value == login }?.let { login to it.key } }
                .toMap()

        override suspend fun loginsOf(orgId: Uuid, memberIds: Collection<Uuid>): Map<Uuid, String> {
            reads++
            return memberIds.mapNotNull { id -> byId[id]?.let { id to it } }.toMap()
        }
    }
}
