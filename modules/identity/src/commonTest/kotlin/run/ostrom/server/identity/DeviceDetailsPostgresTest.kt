// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity

import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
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
import org.koin.dsl.module
import run.ostrom.server.identity.domain.IdentityProvider
import run.ostrom.server.identity.domain.IssueAgentTokenUseCase
import run.ostrom.server.identity.domain.ResolveUserUseCase
import run.ostrom.server.identity.domain.StartWebSessionUseCase
import run.ostrom.server.identity.domain.StartedSession
import run.ostrom.server.identity.domain.User
import run.ostrom.server.identity.domain.VerifiedIdentity
import run.ostrom.server.identity.presentation.AnswerDeviceRequest
import run.ostrom.server.identity.presentation.AuthTokenResponse
import run.ostrom.server.identity.presentation.DeviceCodeRequest
import run.ostrom.server.identity.presentation.DeviceCodeResponse
import run.ostrom.server.identity.presentation.DeviceFolderResponse
import run.ostrom.server.identity.presentation.DeviceTokenRequest
import run.ostrom.server.identity.presentation.DevicesResponse
import run.ostrom.server.identity.presentation.HostedSessionsResponse
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.kernel.auth.DeviceDaemons
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.OrgRole
import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.kernel.sessions.SessionOwner
import run.ostrom.server.testing.TestServer
import run.ostrom.server.testing.serverTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/**
 * `devices.details.v1` end to end on real PostgreSQL: `?include=folders,sessions` on the person's list and on an
 * owner's view of a member's, a session's agent token listing its owner's devices, and the other organization's
 * people never reading them. The sessions side is the runners module's [SessionDevices], faked here.
 */
class DeviceDetailsPostgresTest {
    private val org = Uuid.parse("00000000-0000-4000-8000-00000000000a")
    private val otherOrg = Uuid.parse("00000000-0000-4000-8000-00000000000b")
    private val roles = mutableMapOf<String, Pair<Uuid, OrgRole>>()
    private val memberIds = mutableMapOf<String, Uuid>()
    private val owners = mutableMapOf<String, SessionOwner>()
    private val countedIn = mutableListOf<Uuid>()
    private var hostedCounts = emptyMap<Uuid, HostedSessionCount>()

    private val overrides = module {
        single<PrincipalOrgResolver> {
            object : PrincipalOrgResolver {
                override suspend fun resolve(principal: AuthenticatedPrincipal, orgId: Uuid?): OrgPrincipal? =
                    roles[principal.subjectId]?.takeIf { orgId == null || it.first == orgId }?.let { (member, role) ->
                        OrgPrincipal(member, memberIds.getValue(principal.subjectId), role)
                    }
            }
        }
        single<MemberDirectory> {
            object : MemberDirectory {
                override suspend fun isActiveMember(orgId: Uuid, memberId: String) = userIdOf(orgId, memberId) != null

                override suspend fun userIdOf(orgId: Uuid, memberId: String): Uuid? =
                    memberIds.entries.firstOrNull { it.value.toString() == memberId }?.key?.let(Uuid::parse)
                        ?.takeIf { roles[it.toString()]?.first == orgId }

                override suspend fun hasUser(orgId: Uuid, userId: Uuid) = roles[userId.toString()]?.first == orgId
            }
        }
        single<SessionDevices> {
            object : SessionDevices {
                override suspend fun owner(principal: AuthenticatedPrincipal): SessionOwner =
                    owners[principal.subjectId]
                        ?: throw OstromException(ErrorKind.FORBIDDEN, "No session.", "credential_scope")

                override suspend fun hosted(orgId: Uuid, deviceIds: Collection<Uuid>) =
                    hostedCounts.filterKeys { it in deviceIds }.also { countedIn += orgId }
            }
        }
    }

    private class Person(val user: User, val session: StartedSession, val memberId: Uuid)

    private suspend fun TestServer.person(subject: String, orgId: Uuid?, role: OrgRole = OrgRole.MEMBER): Person {
        val user = koin.get<ResolveUserUseCase>()(
            VerifiedIdentity(IdentityProvider.GITHUB, subject, "$subject@example.com", true, subject),
        )
        val memberId = Uuid.random()
        memberIds[user.id.toString()] = memberId
        orgId?.let { roles[user.id.toString()] = it to role }
        return Person(user, koin.get<StartWebSessionUseCase>()(user.id), memberId)
    }

    private fun HttpRequestBuilder.json(body: Any) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    /** `ostrom login` from [installation]: start, approve in the browser, poll. */
    private suspend fun TestServer.cliToken(person: Person, installation: String, name: String): String {
        val started = client.post("/api/v1/auth/device") {
            json(DeviceCodeRequest("host", null, installation, name, "macos", "15.1"))
        }.body<DeviceCodeResponse>()
        client.post("/api/v1/auth/device/answer") {
            browserSession(person.session.secret, person.session.csrfToken)
            json(AnswerDeviceRequest(started.userCode, true))
        }
        val token = client.post("/api/v1/auth/device/token") { json(DeviceTokenRequest(started.deviceCode)) }
        return token.body<AuthTokenResponse>().token
    }

    private suspend fun TestServer.devices(token: String, query: String = "", path: String = DEVICES): HttpResponse =
        client.get("$path$query") { bearerAuth(token) }

    @Test
    fun theListAddsEachDevicesFoldersAndHostedSessionsOnRequest() =
        serverTest(listOf(IdentityModule), overrides) { server ->
            val ada = server.person("ada", org)
            val token = server.cliToken(ada, LAPTOP, "Laptop")
            server.cliToken(ada, DESKTOP, "Desktop")
            val listed = server.devices(token).body<DevicesResponse>().items
            val laptop = Uuid.parse(listed.single { it.name == "Laptop" }.id)
            val desktop = Uuid.parse(listed.single { it.name == "Desktop" }.id)
            val folders = listOf(DaemonFolder("b", "beta", "~/b"), DaemonFolder("a", "alpha"))
            server.koin.get<DeviceDaemons>().publish(laptop, folders)
            hostedCounts = mapOf(laptop to HostedSessionCount(2, 1))

            assertTrue(listed.all { it.folders == null && it.sessions == null }, "Details only on request")
            val detailed = server.devices(token, "?include=folders,sessions").body<DevicesResponse>().items
                .associateBy { it.name }
            assertEquals(
                listOf(DeviceFolderResponse("b", "beta", "~/b"), DeviceFolderResponse("a", "alpha")),
                detailed.getValue("Laptop").folders,
            )
            assertEquals(HostedSessionsResponse(2, 1), detailed.getValue("Laptop").sessions)
            assertEquals(emptyList(), detailed.getValue("Desktop").folders, "A device that published nothing")
            assertEquals(HostedSessionsResponse(0, 0), detailed.getValue("Desktop").sessions)
            assertEquals(listOf(org), countedIn, "Counted in the caller's organization, in one read")
            val repeated = server.devices(token, "?include=folders&include=%20").body<DevicesResponse>().items
            assertTrue(repeated.all { it.folders != null && it.sessions == null }, "Only what is asked")
            assertEquals(listOf(org), countedIn)
            assertEquals(desktop.toString(), detailed.getValue("Desktop").id)
            val named = server.client.get("$DEVICES?include=sessions") {
                bearerAuth(token)
                header("Ostrom-Org", org.toString())
            }.body<DevicesResponse>().items
            assertEquals(HostedSessionsResponse(2, 1), named.single { it.name == "Laptop" }.sessions)
            assertEquals(listOf(org, org), countedIn, "The organization the request names")

            for (query in listOf("?include=labels", "?include=folders,sessions,x")) {
                val refused = server.devices(token, query)
                assertEquals(HttpStatusCode.BadRequest, refused.status, query)
                assertTrue("invalid_query" in refused.bodyAsText(), query)
            }
            assertEquals(HttpStatusCode.Unauthorized, server.client.get("$DEVICES?include=folders").status)
        }

    @Test
    fun aSessionsAgentTokenListsItsOwnersDevicesWithTheOneItRunsOnAsCurrent() =
        serverTest(listOf(IdentityModule), overrides) { server ->
            val ada = server.person("ada", org)
            val token = server.cliToken(ada, LAPTOP, "Laptop")
            server.cliToken(ada, DESKTOP, "Desktop")
            val items = server.devices(token).body<DevicesResponse>().items
            val laptop = Uuid.parse(items.single { it.name == "Laptop" }.id)
            hostedCounts = mapOf(laptop to HostedSessionCount(1, 0))
            val issue = server.koin.get<IssueAgentTokenUseCase>()
            suspend fun agent(session: String) = issue(ada.user.id, org, session, 1.hours).secret
            owners["run-remote"] = SessionOwner(org, ada.memberId.toString(), laptop)
            owners["run-cloud"] = SessionOwner(org, ada.memberId.toString(), null)
            owners["run-left"] = SessionOwner(org, Uuid.random().toString(), null)

            val seen = server.devices(agent("run-remote"), "?include=sessions").body<DevicesResponse>().items
            assertEquals(listOf("Laptop"), seen.filter { it.current == true }.map { it.name })
            assertEquals(setOf("Laptop", "Desktop"), seen.map { it.name }.toSet())
            assertEquals(HostedSessionsResponse(1, 0), seen.single { it.name == "Laptop" }.sessions)
            assertEquals(listOf(org), countedIn, "The session's organization")
            val cloud = server.devices(agent("run-cloud")).body<DevicesResponse>().items
            assertTrue(cloud.none { it.current == true }, "A cloud session runs on no device")
            for (session in listOf("run-old", "run-left")) {
                val refused = server.devices(agent(session))
                assertEquals(HttpStatusCode.Forbidden, refused.status, session)
                assertTrue("credential_scope" in refused.bodyAsText(), session)
            }
            val unknown = server.devices(agent("run-remote"), "?include=nope")
            assertEquals(HttpStatusCode.BadRequest, unknown.status)
        }

    @Test
    fun anOwnerReadsAMembersDetailsAndAnotherOrganizationNothing() =
        serverTest(listOf(IdentityModule), overrides) { server ->
            val ada = server.person("ada", org)
            val bea = server.person("bea", org, OrgRole.OWNER)
            val carl = server.person("carl", otherOrg, OrgRole.OWNER)
            val nobody = server.person("nobody", null)
            val token = server.cliToken(ada, LAPTOP, "Laptop")
            val laptop = Uuid.parse(server.devices(token).body<DevicesResponse>().items.single().id)
            server.koin.get<DeviceDaemons>().publish(laptop, listOf(DaemonFolder("a", "alpha")))
            val members = "/api/v1/members/${ada.memberId}/devices"

            val read = server.client.get("$members?include=folders,sessions") {
                browserSession(bea.session.secret, bea.session.csrfToken)
                header("Ostrom-Org", org.toString())
            }.body<DevicesResponse>().items.single()
            assertEquals(listOf("a"), read.folders?.map { it.id })
            assertEquals(HostedSessionsResponse(0, 0), read.sessions)
            val refused = server.client.get("$members?include=x") {
                browserSession(bea.session.secret, bea.session.csrfToken)
                header("Ostrom-Org", org.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            val other = server.client.get("$members?include=folders") {
                browserSession(carl.session.secret, carl.session.csrfToken)
                header("Ostrom-Org", org.toString())
            }
            assertEquals(HttpStatusCode.NotFound, other.status, "Another organization's owner")
            val carls = server.client.get("$DEVICES?include=folders,sessions") {
                browserSession(carl.session.secret, carl.session.csrfToken)
            }.body<DevicesResponse>().items
            assertEquals(emptyList(), carls, "Never another person's devices")

            // A person in no organization lists their folders; the hosted sessions need one (404 otherwise).
            server.cliToken(nobody, DESKTOP, "Desktop")
            val alone = server.client.get("$DEVICES?include=folders") {
                browserSession(nobody.session.secret, nobody.session.csrfToken)
            }
            assertEquals(HttpStatusCode.OK, alone.status)
            val counted = server.client.get("$DEVICES?include=sessions") {
                browserSession(nobody.session.secret, nobody.session.csrfToken)
            }
            assertEquals(HttpStatusCode.NotFound, counted.status)
            assertNull(server.devices(token).body<DevicesResponse>().items.single().folders)
        }

    private companion object {
        const val DEVICES = "/api/v1/devices"
        const val LAPTOP = "6f1c0c3e-9a40-4a39-8e0e-2b1f3f8a1a11"
        const val DESKTOP = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed"
    }
}
