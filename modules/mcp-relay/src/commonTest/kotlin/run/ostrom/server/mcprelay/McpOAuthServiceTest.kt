// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.mcprelay.domain.CompleteMcpAuthorizationUseCaseImpl
import run.ostrom.server.mcprelay.domain.ConnectMcpServerUseCaseImpl
import run.ostrom.server.mcprelay.domain.DisconnectMcpServerUseCaseImpl
import run.ostrom.server.mcprelay.domain.EffectiveServer
import run.ostrom.server.mcprelay.domain.ListMcpConnectionsUseCaseImpl
import run.ostrom.server.mcprelay.domain.McpAssignment
import run.ostrom.server.mcprelay.domain.McpAuthorizationDone
import run.ostrom.server.mcprelay.domain.McpAuthorizationServer
import run.ostrom.server.mcprelay.domain.McpAuthorizationStart
import run.ostrom.server.mcprelay.domain.McpBearerChallenge
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpConnectResult
import run.ostrom.server.mcprelay.domain.McpConnection
import run.ostrom.server.mcprelay.domain.McpConnectionStates
import run.ostrom.server.mcprelay.domain.McpOAuthActor
import run.ostrom.server.mcprelay.domain.McpOAuthAuditJournal
import run.ostrom.server.mcprelay.domain.McpOAuthBinding
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthException
import run.ostrom.server.mcprelay.domain.McpOAuthFlow
import run.ostrom.server.mcprelay.domain.McpOAuthGrant
import run.ostrom.server.mcprelay.domain.McpOAuthKey
import run.ostrom.server.mcprelay.domain.McpOAuthService
import run.ostrom.server.mcprelay.domain.McpOAuthSettings
import run.ostrom.server.mcprelay.domain.McpOAuthTimings
import run.ostrom.server.mcprelay.domain.McpOAuthTokens
import run.ostrom.server.mcprelay.domain.McpOAuthUrls
import run.ostrom.server.mcprelay.domain.McpRegisteredClient
import run.ostrom.server.mcprelay.domain.McpResourceDiscovery
import run.ostrom.server.mcprelay.domain.McpRevocable
import run.ostrom.server.mcprelay.domain.McpSecretNotFoundException
import run.ostrom.server.mcprelay.domain.McpServer
import run.ostrom.server.mcprelay.domain.McpSharing
import run.ostrom.server.mcprelay.domain.McpTokenClaim
import run.ostrom.server.mcprelay.domain.McpTokenOrigin
import run.ostrom.server.mcprelay.domain.McpTokenResult
import run.ostrom.server.mcprelay.domain.McpTransport
import run.ostrom.server.mcprelay.domain.McpUpstreamTokenException
import run.ostrom.server.mcprelay.domain.ToolPolicy
import run.ostrom.server.mcprelay.domain.oauthBinding
import run.ostrom.server.mcprelay.domain.sharedBinding
import run.ostrom.server.secrets.domain.Caller
import run.ostrom.server.secrets.domain.MemberRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The OAuth service's decisions, on a scripted store and authorization server (the Postgres tests cover the store). */
@Suppress("LargeClass", "LongMethod", "LongParameterList") // One service, every branch of TeamCode's.
class McpOAuthServiceTest {
    private val relay = InMemoryRelayRepository()
    private val store = ScriptedOAuthStore()
    private val port = ScriptedOAuthPort()
    private val reveal = FakeReveal()
    private val journal = RecordingOAuthJournal()
    private val clock = TestClock()
    private val logged = mutableListOf<String>()
    private val issuer = "https://auth.example.com"
    private val connections = "http://localhost:5173/mcp/connections"
    private val member = McpOAuthActor(Relay.orgA, Relay.memberA.memberId, false, "browser-member")
    private val admin = McpOAuthActor(Relay.orgA, Relay.adminA.memberId, true, "browser-admin")

    private fun service(
        urls: McpOAuthUrls = McpOAuthUrls("http://localhost:8080", "http://localhost:5173"),
        timings: McpOAuthTimings = McpOAuthTimings(),
    ) = McpOAuthService(store, relay, port, reveal, journal, urls, clock, timings) { _, outcome -> logged += outcome }

    private fun authorizationServer(
        issuer: String = this.issuer,
        authorize: String? = "$issuer/authorize",
        registration: String? = "$issuer/register",
        methods: List<String> = listOf("S256"),
        auth: List<String> = emptyList(),
        metadataDocument: Boolean = false,
        scopes: List<String> = listOf("a", "offline_access"),
        revocation: String? = "$issuer/revoke",
        iss: Boolean = true,
    ) = McpAuthorizationServer(
        issuer, authorize, "$issuer/token", registration, revocation, scopes, methods, auth, metadataDocument, iss,
    )

    private fun discovered(
        server: McpServer,
        authorization: McpAuthorizationServer = authorizationServer(),
        challenge: String? = "a",
        supported: List<String> = listOf("a"),
    ) {
        port.discoveries[server.url!!] = { McpResourceDiscovery(server.url!!, challenge, supported, authorization) }
    }

    private fun oauthServer(
        name: String = "crm",
        sharing: McpSharing = McpSharing.PER_MEMBER,
        settings: McpOAuthSettings = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE),
        owner: Uuid? = null,
    ): McpServer = Relay.server(name, sharing = sharing).copy(
        oauth = settings, ownerMemberId = owner,
    ).also { relay.servers += it }

    private fun stateOf(url: String) = url.substringAfter("state=").substringBefore('&')

    private fun query(url: String): Map<String, String> = url.substringAfter('?').split('&').associate {
        it.substringBefore('=') to it.substringAfter('=')
    }

    private suspend fun start(actor: McpOAuthActor = member, server: String = "crm"): String {
        val result = assertIs<McpConnectResult.Redirect>(service().connect(actor, server))
        return stateOf(result.start.authorizationUrl)
    }

    private suspend fun type(block: suspend () -> Unit): String = assertFailsWith<McpOAuthException> { block() }.type

    private suspend fun upstreamFailure(
        block: suspend () -> Unit,
    ) = assertFailsWith<McpUpstreamTokenException> { block() }

    private val origin = McpTokenOrigin(
        issuer, "synthetic-registered", McpClientRegistration.DYNAMIC, McpClientAuth.NONE, "$issuer/token",
        "$issuer/revoke", "https://mcp.example.com/crm",
    )

    private fun refreshClaim(refresh: String? = "synthetic-refresh", origin: McpTokenOrigin = this.origin) =
        McpTokenClaim.Refresh("synthetic-old", refresh, origin, "a", 1, clock.now())

    private fun binding(server: McpServer, subject: Uuid? = Relay.memberA.memberId) = McpOAuthBinding(
        server.orgId, server.id, server.name, server.url!!, server.oauth!!, subject, subject?.let { Relay.epoch },
        server.ownerMemberId,
    )

    @Test
    fun connectingAPerMemberServerRegistersOnceAndStartsAPkceFlow() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm, authorizationServer(authorize = "$issuer/authorize?tenant=1"))
        val redirect = assertIs<McpConnectResult.Redirect>(service().connect(member, "crm"))
        val url = redirect.start.authorizationUrl
        assertTrue(url.startsWith("$issuer/authorize?tenant=1&response_type=code&"), url)
        assertEquals("auth.example.com", redirect.start.host)
        val sent = query(url)
        assertEquals("synthetic-registered", sent["client_id"])
        assertEquals("a%20offline_access", sent["scope"])
        assertEquals("S256", sent["code_challenge_method"])
        assertEquals(McpOAuthService.formEncode(crm.url!!), sent["resource"])
        val flow = store.flows.values.single()
        assertEquals(McpOAuthService.sha256Hex(stateOf(url)), flow.id)
        assertEquals(McpOAuthService.challenge(flow.verifier), sent["code_challenge"])
        assertEquals(McpOAuthService.sha256Hex("browser-member"), flow.browserHash)
        assertEquals(Relay.memberA.memberId, flow.key.subjectId)
        assertEquals(Relay.epoch, flow.key.assignedAt)
        assertEquals(clock.now() + McpOAuthService.FLOW_LIFETIME, flow.expiresAt)
        assertEquals(10.minutes, McpOAuthService.FLOW_LIFETIME)
        assertEquals("http://localhost:8080/api/v1/mcp/oauth/callback", flow.redirectUri)
        assertTrue(flow.issRequired)
        assertEquals(McpClientRegistration.DYNAMIC, flow.origin.registration)
        assertTrue(stateOf(url).startsWith("${Relay.orgA}."))

        start()
        assertEquals(1, port.registrations, "The registered client is reused")
        store.registered[crm.id] = store.registered.getValue(crm.id).let {
            McpRegisteredClient("https://old.example.com", it.client)
        }
        start()
        assertEquals(2, port.registrations, "A client registered with another issuer is registered again")
    }

    @Test
    fun aConnectionIsRefusedWhenItCannotBeSafe() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm)
        assertEquals("browser_session_required", type { service().connect(member.copy(browserSession = null), "crm") })
        discovered(crm, authorizationServer(methods = listOf("plain")))
        assertEquals("mcp_oauth_no_pkce", type { service().connect(member, "crm") })
        discovered(crm, authorizationServer(authorize = null))
        assertEquals("mcp_oauth_discovery", type { service().connect(member, "crm") })
        discovered(crm, authorizationServer(registration = null, metadataDocument = true))
        val required = assertFailsWith<McpOAuthException> { service().connect(member, "crm") }
        assertEquals("mcp_oauth_client_required", required.type)
        assertTrue(
            required.message.contains("http://localhost:8080/api/v1/mcp/oauth/callback"), "Without HTTPS, no metadata",
        )
        port.discoveries[crm.url!!] = { throw IOException("synthetic") }
        assertEquals("mcp_oauth_unreachable", type { service().connect(member, "crm") })
        port.discoveries[crm.url!!] = { throw McpUpstreamTokenException("synthetic reason", false) }
        val unreachable = assertFailsWith<McpOAuthException> { service().connect(member, "crm") }
        assertEquals("synthetic reason", unreachable.message)
        port.discoveries[crm.url!!] = { throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_discovery", "x") }
        assertEquals("mcp_oauth_discovery", type { service().connect(member, "crm") })

        assertEquals("not_found", type { service().connect(member, "missing") })
        assertEquals("not_found", type { service().connect(member.copy(orgId = Relay.orgB), "crm") })
        val wiki = oauthServer("wiki", McpSharing.SHARED)
        relay.assign(wiki, null)
        val forbidden = assertFailsWith<McpOAuthException> { service().connect(member, "wiki") }
        assertEquals(ErrorKind.FORBIDDEN, forbidden.kind)
        val plain = Relay.server("plain")
        relay.servers += plain
        relay.assign(plain, null)
        assertEquals("not_found", type { service().connect(admin, "plain") })
    }

    @Test
    fun theClientIsTheAdministratorsThenTheMetadataDocumentThenARegistration() = runTest {
        val secret = Uuid.random()
        reveal.values[secret] = "synthetic-client-secret"
        val preset = oauthServer(settings = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, "preset", secret))
        relay.assign(preset, Relay.memberA.memberId)
        discovered(preset, authorizationServer(auth = listOf("client_secret_post")))
        val state = start()
        val flow = store.flows.values.single()
        assertEquals("preset", flow.origin.clientId)
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, flow.origin.clientAuth)
        assertEquals(McpClientRegistration.PRESET, store.registered.getValue(preset.id).client.registration)
        assertEquals(0, port.registrations)
        start()
        // The client secret goes with the code to the token endpoint.
        service().complete(state, "code", issuer, null, "browser-member") { Relay.memberA }
        assertEquals("synthetic-client-secret", port.tokenRequests.single().second.secret)
        port.answers += { McpTokenResult.Rejected("invalid_client") }
        val presetRefused = start()
        assertEquals(
            "mcp_oauth_denied",
            type { service().complete(presetRefused, "code", issuer, null, "browser-member") { Relay.memberA } },
        )
        assertTrue(store.forgotten.isEmpty(), "An administrator's client is never forgotten")
        discovered(preset, authorizationServer(issuer = "https://moved.example.com"))
        assertEquals("mcp_oauth_server_changed", type { service().connect(member, "crm") })
        reveal.values.clear()
        discovered(preset)
        assertFailsWith<McpSecretNotFoundException> { service().connect(member, "crm") }

        relay.servers.clear()
        val explicit = oauthServer(
            settings = McpOAuthSettings(
                McpOAuthGrant.AUTHORIZATION_CODE, "preset", clientAuth = McpClientAuth.CLIENT_SECRET_BASIC,
            ),
        )
        relay.assign(explicit, Relay.memberA.memberId)
        discovered(explicit)
        start()
        assertEquals(McpClientAuth.CLIENT_SECRET_BASIC, store.flows.values.last().origin.clientAuth)
        val public = oauthServer(
            "public", settings = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, "public-client"),
        )
        relay.assign(public, Relay.memberA.memberId)
        discovered(public)
        start(server = "public")
        assertEquals(McpClientAuth.NONE, store.flows.values.last().origin.clientAuth)

        val hosted = McpOAuthUrls("https://ostrom.example.com", "https://console.example.com")
        val dynamic = oauthServer("dynamic")
        relay.assign(dynamic, Relay.memberA.memberId)
        discovered(dynamic, authorizationServer(metadataDocument = true))
        val redirect = assertIs<McpConnectResult.Redirect>(service(hosted).connect(member, "dynamic"))
        assertEquals(
            McpOAuthService.formEncode(hosted.clientMetadataUrl!!), query(redirect.start.authorizationUrl)["client_id"],
        )
        assertEquals(McpClientRegistration.METADATA, store.flows.values.last().origin.registration)
        discovered(dynamic, authorizationServer(metadataDocument = false))
        service(hosted).connect(member, "dynamic")
        assertEquals(1, port.registrations)
    }

    @Test
    fun theScopeFollowsTheSpecificationsSelectionAndStepUp() = runTest {
        val chosen = oauthServer(settings = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, scope = "chosen"))
        relay.assign(chosen, Relay.memberA.memberId)
        suspend fun scope(): String? {
            val redirect = assertIs<McpConnectResult.Redirect>(service().connect(member, "crm"))
            return query(redirect.start.authorizationUrl)["scope"]
        }
        discovered(chosen)
        assertEquals("chosen%20offline_access", scope())
        relay.servers.clear()
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm, challenge = null, supported = listOf("x", "y"))
        assertEquals("x%20y%20offline_access", scope())
        discovered(crm, authorizationServer(scopes = emptyList()), challenge = null, supported = emptyList())
        assertNull(scope())
        assertNull(store.flows.values.last().scope)
        discovered(crm, challenge = "a  b")
        assertEquals("a%20b%20offline_access", scope(), "Empty scope tokens are dropped")
        discovered(crm, challenge = "bad\"scope")
        assertEquals("bad%22scope", scope(), "An unusable union falls back to the base")
        discovered(crm)
        store.connections[crm.id to Relay.memberA.memberId] = McpConnection(
            crm.id, Relay.memberA.memberId, McpConnectionStates.CONNECTED, null, "a offline_access", "a b", null, true,
            Relay.epoch, Relay.epoch,
        )
        assertEquals("a%20offline_access%20b", scope(), "Step-up asks for the union")
        store.connections[crm.id to Relay.memberA.memberId] =
            store.connections.getValue(crm.id to Relay.memberA.memberId).copy(requiredScope = null)
        assertEquals("a%20offline_access", scope())
    }

    @Test
    fun theCallbackChecksStateBrowserIssuerAndAssignment() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm)
        val oauth = service()
        suspend fun complete(
            state: String?,
            code: String? = "code",
            iss: String? = issuer,
            error: String? = null,
            session: String? = "browser-member",
            current: Caller? = Relay.memberA,
        ): McpAuthorizationDone = oauth.complete(state, code, iss, error, session) { current }

        assertEquals("mcp_oauth_flow_not_found", type { complete(null) })
        assertEquals("mcp_oauth_flow_not_found", type { complete("garbage") })
        assertEquals("mcp_oauth_flow_not_found", type { complete("-".repeat(36) + "." + "A".repeat(43)) })
        assertEquals("mcp_oauth_flow_not_found", type { complete("${Relay.orgA}." + "A".repeat(43)) })
        var state = start()
        assertEquals("mcp_oauth_browser_mismatch", type { complete(state, session = null) })
        assertEquals("mcp_oauth_browser_mismatch", type { complete(state, session = "browser-other") })
        assertEquals("mcp_oauth_browser_mismatch", type { complete(state, session = "browser-membe") })
        assertEquals("mcp_oauth_issuer_mismatch", type { complete(state, iss = "https://attacker.example.com") })
        assertEquals("mcp_oauth_flow_not_found", type { complete(state) }, "A refused callback spent its state")
        assertEquals("mcp_oauth_issuer_mismatch", type { complete(start(), iss = null) })
        val denied = assertFailsWith<McpOAuthException> { complete(start(), error = "access_denied") }
        assertEquals("mcp_oauth_denied", denied.type)
        assertTrue(denied.message.contains("(access_denied)"))
        assertTrue(assertFailsWith<McpOAuthException> { complete(start(), error = "A b") }.message.contains("(error)"))
        assertEquals("mcp_oauth_flow_not_found", type { complete(start(), code = null) })
        assertEquals("mcp_oauth_flow_not_found", type { complete(start(), code = "a b") })
        assertEquals("mcp_oauth_flow_not_found", type { complete(start(), code = "a\u0001") })
        assertEquals("mcp_oauth_flow_not_found", type { complete(start(), code = "") })
        assertEquals("mcp_oauth_flow_not_found", type { complete(start(), code = "c".repeat(4097)) })
        state = start()
        clock.now += 11.minutes
        assertEquals("mcp_oauth_flow_not_found", type { complete(state) }, "An expired flow")
        clock.now = Relay.epoch
        state = start()
        store.consumes = false
        assertEquals("mcp_oauth_flow_not_found", type { complete(state) }, "Another callback won the race")
        store.consumes = true
        assertEquals("mcp_oauth_assignment_changed", type { complete(start(), current = null) })
        val nobody = start()
        assertEquals(
            "mcp_oauth_assignment_changed",
            type { oauth.complete(nobody, "code", issuer, null, "browser-member", McpOAuthService.NOBODY) },
        )
        assertEquals("mcp_oauth_assignment_changed", type { complete(start(), current = Relay.adminA) })
        assertTrue(port.tokenRequests.isEmpty(), "No code reached the token endpoint")

        port.answers += { McpTokenResult.Rejected("invalid_client") }
        assertEquals("mcp_oauth_denied", type { complete(start()) })
        assertEquals(listOf(crm.id), store.forgotten, "A dynamic client the server forgot is registered again")
        port.answers += { McpTokenResult.Rejected("invalid_grant") }
        assertEquals("mcp_oauth_denied", type { complete(start()) })
        assertEquals(1, store.forgotten.size)

        state = start()
        port.answers += { ScriptedOAuthPort.issued("synthetic-access", "synthetic-refresh") }
        assertEquals(McpAuthorizationDone(Relay.orgA, "crm"), complete(state))
        val (key, connectedBy, tokens) = store.saved.single()
        assertEquals(Relay.memberA.memberId, connectedBy)
        assertEquals(Relay.memberA.memberId, key.subjectId)
        assertEquals("synthetic-access", tokens.accessToken)
        val exchange = port.tokenRequests.last().third
        assertEquals("authorization_code", exchange["grant_type"])
        assertEquals(crm.url, exchange["resource"])
        assertEquals("http://localhost:8080/api/v1/mcp/oauth/callback", exchange["redirect_uri"])

        // A store that refuses the tokens (an assignment changed meanwhile): they are revoked, never kept.
        state = start()
        store.saveFailure = IllegalStateException("synthetic")
        port.answers += { ScriptedOAuthPort.issued("synthetic-lost", "synthetic-lost-refresh") }
        assertFailsWith<IllegalStateException> { complete(state) }
        assertEquals("synthetic-lost-refresh" to "refresh_token", port.revoked.last())
        store.saveFailure = null

        // A server that does not advertise iss may leave it out.
        discovered(crm, authorizationServer(iss = false))
        assertEquals(McpAuthorizationDone(Relay.orgA, "crm"), complete(start(), iss = null))
        discovered(crm)

        // The server changed under the flow (gone, shared, without OAuth or without URL): the code is never exchanged.
        val exchanges = port.tokenRequests.size
        state = start()
        relay.servers.clear()
        assertEquals("mcp_oauth_assignment_changed", type { complete(state) })
        relay.servers += crm
        val shared = start()
        relay.servers[0] = crm.copy(sharing = McpSharing.SHARED)
        assertEquals("mcp_oauth_assignment_changed", type { complete(shared) })
        relay.servers[0] = crm
        val pending = start()
        val second = start()
        relay.servers[0] = crm.copy(oauth = null)
        assertEquals("mcp_oauth_assignment_changed", type { complete(pending) })
        relay.servers[0] = crm.copy(url = null)
        assertEquals("mcp_oauth_assignment_changed", type { complete(second) })
        assertEquals(exchanges, port.tokenRequests.size)
    }

    @Test
    fun anAdministratorConnectsASharedServerAndLosesItWithTheirRole() = runTest {
        val wiki = oauthServer("wiki", McpSharing.SHARED)
        discovered(wiki)
        val state = start(admin, "wiki")
        assertEquals(null, store.flows.values.single().key.subjectId)
        val demoted = Relay.adminA.copy(role = MemberRole.MEMBER)
        assertEquals(
            "mcp_oauth_assignment_changed",
            type { service().complete(state, "code", issuer, null, "browser-admin") { demoted } },
        )
        val personal = oauthServer("mine", McpSharing.SHARED, owner = Relay.memberA.memberId)
        relay.assign(personal, Relay.memberA.memberId)
        discovered(personal)
        val own = start(member, "mine")
        assertEquals(
            McpAuthorizationDone(Relay.orgA, "mine"),
            service().complete(own, "c", issuer, null, "browser-member") { Relay.memberA },
        )
    }

    @Test
    fun disconnectingRevokesTheRefreshTokenFirstBestEffort() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        assertFalse(service().disconnect(member, "crm"))
        val preset = origin.copy(registration = McpClientRegistration.PRESET, clientId = "preset")
        store.removed = McpRevocable(preset, "synthetic-access", "synthetic-refresh")
        assertTrue(service().disconnect(member, "crm"))
        assertEquals(listOf("synthetic-refresh" to "refresh_token"), port.revoked)
        store.removed = McpRevocable(preset, "synthetic-access", null)
        service().disconnect(member, "crm")
        assertEquals("synthetic-access" to "access_token", port.revoked.last())
        store.removed = McpRevocable(preset.copy(revocationEndpoint = null), "synthetic-access", null)
        service().disconnect(member, "crm")
        assertEquals(2, port.revoked.size)
        port.revokeFailure = IOException("synthetic")
        assertTrue(service().disconnect(member, "crm"))
        store.removed = McpRevocable(origin, "synthetic-access", null)
        assertTrue(service().disconnect(member, "crm"), "A forgotten dynamic client is no reason to fail")
        assertEquals("not_found", type { service().disconnect(member, "other") })
    }

    @Test
    fun anOperationGetsTheCurrentTokenOrAClearReason() = runTest {
        val crm = oauthServer()
        val target = binding(crm)
        val oauth = service(timings = McpOAuthTimings(maxWait = 1.seconds))
        val missing = upstreamFailure { oauth.token(target) }
        assertTrue(missing.authorizationRequired)
        assertEquals(
            "This MCP server needs authorization: open $connections to connect it with your account, then try again.",
            missing.message,
        )
        store.claims += McpTokenClaim.Ready("synthetic-ready", origin)
        assertEquals("synthetic-ready", oauth.token(target))
        assertEquals(clock.now() + 1.minutes, store.windows.last().first.validUntil)
        assertEquals(clock.now() + 10.seconds, store.windows.last().first.usableUntil)
        store.claims += McpTokenClaim.Unusable(McpConnectionStates.EXPIRED, "no_refresh_token")
        assertTrue(upstreamFailure { oauth.token(target) }.message.contains("connect it again"))
        assertEquals(listOf("crm" to "no_refresh_token"), journal.entries)
        store.claims += McpTokenClaim.Unusable(McpConnectionStates.EXPIRED)
        upstreamFailure { oauth.token(target) }
        assertEquals(1, journal.entries.size)
        store.claims += listOf(McpTokenClaim.Wait, McpTokenClaim.Ready("synthetic-after-wait", origin))
        assertEquals("synthetic-after-wait", oauth.token(target))
        repeat(20) { store.claims += McpTokenClaim.Wait }
        val renewing = upstreamFailure { oauth.token(target) }
        assertFalse(renewing.authorizationRequired)
        assertTrue(renewing.message.contains("being renewed"))
        store.claims.clear()

        val wiki = oauthServer("wiki", McpSharing.SHARED)
        val shared = upstreamFailure { oauth.token(binding(wiki, null)) }
        assertTrue(shared.message.contains("an administrator must connect it at $connections"), shared.message)
        val own = oauthServer("own", McpSharing.SHARED, owner = Relay.memberA.memberId)
        assertTrue(upstreamFailure { oauth.token(binding(own, null)) }.message.contains("with your account"))
        journal.failing = true
        store.claims += McpTokenClaim.Unusable(McpConnectionStates.EXPIRED, "unreadable")
        upstreamFailure { oauth.token(target) }
    }

    @Test
    fun aRefreshIsSavedFencedOrAbandoned() = runTest {
        val crm = oauthServer()
        val target = binding(crm)
        store.registered[crm.id] = McpRegisteredClient(
            issuer, McpOAuthClient("synthetic-registered", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC),
        )
        val oauth = service()
        store.claims += refreshClaim()
        port.answers += { ScriptedOAuthPort.issued("synthetic-new", "synthetic-rotated") }
        assertEquals("synthetic-new", oauth.token(target))
        val asked = port.tokenRequests.last().third
        assertEquals(
            mapOf(
                "grant_type" to "refresh_token", "refresh_token" to "synthetic-refresh", "resource" to origin.resource,
            ),
            asked,
        )
        assertEquals("refreshed", logged.last())

        store.claims += refreshClaim()
        store.completions += false
        port.answers += { ScriptedOAuthPort.issued("synthetic-fenced", "synthetic-fenced-refresh") }
        assertTrue(upstreamFailure { oauth.token(target) }.message.contains("changed during this operation"))
        assertEquals("synthetic-fenced-refresh" to "refresh_token", port.revoked.last())
        assertEquals("refreshed_fenced", logged.last())

        store.claims += refreshClaim()
        repeat(3) { store.completions += IllegalStateException("synthetic database down") }
        assertEquals("synthetic-access-3", oauth.token(target), "A token the database could not keep is still used")
        assertEquals("refreshed_unsaved", logged.last())
        store.claims += refreshClaim()
        store.completions.addAll(listOf(IllegalStateException("once"), true))
        assertEquals("synthetic-access-4", oauth.token(target))
        assertEquals("refreshed", logged.last())

        store.claims += refreshClaim()
        port.answers += { McpTokenResult.Rejected("invalid_grant") }
        val expired = upstreamFailure { oauth.token(target) }
        assertTrue(expired.authorizationRequired)
        assertEquals(McpConnectionStates.EXPIRED to "refresh_rejected", store.abandoned.last())
        assertEquals("crm" to "refresh_rejected", journal.entries.last())
        assertEquals("rejected error=invalid_grant", logged.last())
        store.abandons = false
        store.claims += refreshClaim()
        port.answers += { McpTokenResult.Rejected("invalid_grant") }
        upstreamFailure { oauth.token(target) }
        assertEquals(1, journal.entries.size, "Only the replica that ended it journals it")
        store.abandons = true

        store.claims += refreshClaim()
        port.answers += { throw IOException("synthetic") }
        val unreachable = upstreamFailure { oauth.token(target) }
        assertFalse(unreachable.authorizationRequired)
        assertEquals(null to null, store.abandoned.last())
        assertEquals("failed cause=IOException", logged.last())
        store.claims += refreshClaim()
        port.answers += { throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_unreachable", "x") }
        upstreamFailure { oauth.token(target) }
        assertEquals("failed cause=mcp_oauth_unreachable", logged.last())
        store.claims += refreshClaim()
        port.answers += { throw object : Exception("anonymous") {} }
        upstreamFailure { oauth.token(target) }
        assertEquals("failed cause=error", logged.last())
        store.claims += refreshClaim()
        port.answers += {
            delay(30.seconds)
            ScriptedOAuthPort.issued("too late")
        }
        upstreamFailure { oauth.token(target) }
        assertEquals("failed cause=timeout", logged.last())

        // The dynamic client that obtained the tokens is gone: nothing can refresh them.
        store.registered.clear()
        store.claims += refreshClaim()
        val gone = upstreamFailure { oauth.token(target) }
        assertTrue(gone.authorizationRequired)
        assertTrue(gone.message.contains("client registration changed"))
        store.claims += refreshClaim(origin = origin.copy(registration = McpClientRegistration.METADATA))
        assertEquals("synthetic-access-${port.tokenRequests.size + 1}", oauth.token(target))
        assertNull(port.tokenRequests.last().second.secret)
    }

    @Test
    fun aCancelledRefreshGivesItsClaimBack() = runTest {
        val crm = oauthServer()
        val started = CompletableDeferred<Unit>()
        store.claims += refreshClaim(origin = origin.copy(registration = McpClientRegistration.METADATA))
        port.answers += {
            started.complete(Unit)
            awaitCancellation()
        }
        val call = async { service().token(binding(crm)) }
        started.await()
        call.cancel()
        call.join()
        assertTrue(call.isCancelled)
        assertEquals(null to null, store.abandoned.single())
        assertEquals("cancelled", logged.last())
    }

    @Test
    fun aServiceAccountFetchesItsOwnTokens() = runTest {
        val secret = Uuid.random()
        reveal.values[secret] = "synthetic-service-secret"
        val metrics = oauthServer(
            "metrics", McpSharing.SHARED,
            McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, "service", secret, "all:read"),
        )
        discovered(metrics, authorizationServer(auth = listOf("client_secret_post")))
        val target = binding(metrics, null)
        val oauth = service()
        assertEquals("synthetic-access-1", oauth.token(target))
        val (endpoint, client, parameters) = port.tokenRequests.single()
        assertEquals("$issuer/token", endpoint)
        assertEquals("synthetic-service-secret", client.secret)
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, client.auth)
        assertEquals(
            mapOf("grant_type" to "client_credentials", "scope" to "all:read", "resource" to metrics.url), parameters,
        )
        assertNull(store.saved.single().second)
        assertEquals("fetched", logged.last())
        assertEquals(McpClientRegistration.PRESET, store.registered.getValue(metrics.id).client.registration)

        // A refresh of a service account is a new fetch.
        store.claims += refreshClaim(
            null, origin.copy(registration = McpClientRegistration.PRESET, clientId = "service"),
        )
        port.answers += { McpTokenResult.Rejected("invalid_client") }
        val refused = upstreamFailure { oauth.token(target) }
        assertFalse(refused.authorizationRequired)
        assertEquals(McpConnectionStates.FAILED to "invalid_client", store.abandoned.last())
        assertEquals("metrics" to "invalid_client", journal.entries.last())
        assertEquals("client_credentials", port.tokenRequests.last().third["grant_type"])
        store.abandons = false
        store.claims += refreshClaim(
            null, origin.copy(registration = McpClientRegistration.PRESET, clientId = "service"),
        )
        port.answers += { McpTokenResult.Rejected("invalid_client") }
        upstreamFailure { oauth.token(target) }
        assertEquals(1, journal.entries.size)
        store.claims += McpTokenClaim.Unusable(McpConnectionStates.FAILED)
        assertTrue(upstreamFailure { oauth.token(target) }.message.contains("An administrator must check"))

        port.answers += { McpTokenResult.Rejected("invalid_scope") }
        assertTrue(upstreamFailure { oauth.token(target) }.message.contains("(invalid_scope)"))
        assertEquals(McpConnectionStates.FAILED to "invalid_scope", store.ended.last())
        assertEquals("rejected", logged.last())
        port.answers += { throw IOException("synthetic") }
        assertFalse(upstreamFailure { oauth.token(target) }.authorizationRequired)
        port.discoveries[metrics.url!!] = {
            throw McpOAuthException(ErrorKind.UNAVAILABLE, "mcp_oauth_discovery", "No metadata.")
        }
        assertEquals("No metadata.", upstreamFailure { oauth.token(target) }.message)

        // With its token endpoint set, nothing is discovered.
        relay.servers.clear()
        val direct = oauthServer(
            "direct", McpSharing.SHARED,
            McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, "service", tokenEndpoint = "$issuer/direct"),
        )
        oauth.token(binding(direct, null))
        assertEquals("$issuer/direct", port.tokenRequests.last().first)
        assertEquals(McpClientAuth.CLIENT_SECRET_BASIC, port.tokenRequests.last().second.auth)
        assertFalse("scope" in port.tokenRequests.last().third)
        val posted = oauthServer(
            "posted", McpSharing.SHARED,
            McpOAuthSettings(
                McpOAuthGrant.CLIENT_CREDENTIALS, "service", tokenEndpoint = "$issuer/direct",
                clientAuth = McpClientAuth.CLIENT_SECRET_POST,
            ),
        )
        oauth.token(binding(posted, null))
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, port.tokenRequests.last().second.auth)
        discovered(direct)
        val explicit = oauthServer(
            "explicit", McpSharing.SHARED,
            McpOAuthSettings(
                McpOAuthGrant.CLIENT_CREDENTIALS, "service", clientAuth = McpClientAuth.CLIENT_SECRET_POST,
            ),
        )
        discovered(explicit)
        oauth.token(binding(explicit, null))
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, port.tokenRequests.last().second.auth)
        val nameless = oauthServer("nameless", McpSharing.SHARED, McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS))
        assertTrue(upstreamFailure { oauth.token(binding(nameless, null)) }.message.contains("no client ID"))

        // From the console, an administrator's connection fetches one at once.
        assertSame(McpConnectResult.Connected, oauth.connect(admin, "direct"))
        assertEquals(Relay.adminA.memberId, store.saved.last().second)
        port.answers += { McpTokenResult.Rejected("invalid_client") }
        assertEquals("mcp_oauth_failed", type { oauth.connect(admin, "direct") })
    }

    @Test
    fun aRefusedTokenIsRefreshedOnceThenTheConnectionEnds() = runTest {
        val crm = oauthServer()
        val target = binding(crm)
        val oauth = service()
        val scoped = McpBearerChallenge(403, "insufficient_scope", "a b", null)
        val stepUp = upstreamFailure { oauth.rejected(target, "t", scoped, false) }
        assertTrue(stepUp.authorizationRequired)
        assertTrue(stepUp.message.contains("(a b)") && stepUp.message.contains("reconnect it to grant them"))
        assertEquals(listOf("a b"), store.required)
        val metrics = oauthServer("metrics", McpSharing.SHARED, McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, "s"))
        val service = binding(metrics, null)
        val forbidden = upstreamFailure { oauth.rejected(service, "t", scoped, false) }
        assertFalse(forbidden.authorizationRequired)
        assertTrue(forbidden.message.contains("(HTTP 403, insufficient_scope)"))
        val bare = upstreamFailure { oauth.rejected(target, "t", McpBearerChallenge(403, null, null, null), false) }
        assertTrue(bare.message.contains("(HTTP 403)"))
        upstreamFailure { oauth.rejected(target, "t", scoped.copy(scope = "bad\"scope"), false) }
        upstreamFailure { oauth.rejected(target, "t", scoped.copy(scope = null), false) }
        upstreamFailure { oauth.rejected(target, "t", McpBearerChallenge(403, "invalid_token", "a", null), false) }
        assertEquals(1, store.required.size)

        val unauthorized = McpBearerChallenge(401, "invalid_token", null, null)
        assertTrue(
            upstreamFailure { oauth.rejected(service, "t", unauthorized, true) }.message.contains("service account"),
        )
        val ended = upstreamFailure { oauth.rejected(target, "t", unauthorized, true) }
        assertTrue(ended.authorizationRequired)
        assertEquals(McpConnectionStates.EXPIRED to "unauthorized", store.ended.last())
        assertEquals("crm" to "unauthorized", journal.entries.single())
        store.ends = false
        upstreamFailure { oauth.rejected(target, "t", unauthorized, true) }
        assertEquals(1, journal.entries.size)
        store.claims += McpTokenClaim.Ready("synthetic-next", origin)
        assertEquals("synthetic-next", oauth.rejected(target, "synthetic-refused", unauthorized, false))
        assertEquals("synthetic-refused", store.windows.last().second, "The refused token is named to the claim")
    }

    @Test
    fun theConnectionsPageListsWhatTheCallerReachesAndManages() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        val wiki = oauthServer("wiki", McpSharing.SHARED)
        relay.assign(wiki, null)
        val team = oauthServer("team", McpSharing.SHARED)
        val personal = oauthServer("mine", McpSharing.SHARED, owner = Relay.adminA.memberId)
        relay.assign(personal, Relay.adminA.memberId)
        relay.servers += Relay.server("plain")
        relay.assign(relay.servers.last(), null)
        store.connections[crm.id to Relay.memberA.memberId] = McpConnection(
            crm.id, Relay.memberA.memberId, McpConnectionStates.CONNECTED, null, "a", null, clock.now() - 1.minutes,
            false, Relay.epoch, Relay.epoch,
        )
        val mine = ListMcpConnectionsUseCaseImpl(service())(member)
        assertEquals(listOf("crm", "wiki"), mine.map { it.server })
        assertEquals(McpConnectionStates.EXPIRED, mine[0].state, "A spent token without refresh is expired")
        assertTrue(mine[0].manageable && !mine[0].shared && mine[0].assigned)
        assertFalse(mine[1].manageable)
        val theirs = service().statuses(admin)
        assertEquals(listOf("mine", "wiki", "team"), theirs.map { it.server })
        assertTrue(theirs.single { it.server == "mine" }.personal)
        assertFalse(theirs.single { it.server == "team" }.assigned)
        assertTrue(theirs.all { it.manageable })
        assertTrue(service().states(Relay.orgA, emptyList()).isEmpty())
        assertEquals(
            mapOf(
                wiki.id to McpConnectionStates.NEEDS_AUTHORIZATION, team.id to McpConnectionStates.NEEDS_AUTHORIZATION,
            ),
            service().serverStates(Relay.orgA, relay.servers),
        )

        val assignments = listOf(
            McpAssignment(Relay.orgA, crm.id, Relay.memberA.memberId, ToolPolicy(null), null, Relay.epoch),
            McpAssignment(Relay.orgA, crm.id, null, ToolPolicy(null), null, Relay.epoch),
        )
        assertEquals(
            mapOf(Relay.memberA.memberId to McpConnectionStates.EXPIRED), service().assignmentStates(crm, assignments),
        )
        assertTrue(service().assignmentStates(crm, assignments.drop(1)).isEmpty())
        assertTrue(service().assignmentStates(wiki, assignments).isEmpty())
        assertTrue(service().assignmentStates(Relay.server("plain"), assignments).isEmpty())
        assertTrue(service().assignmentStates(crm.copy(url = null), assignments).isEmpty())
    }

    @Test
    fun theUseCasesDelegateAndTheJournalWritesTheOrgsAudit() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm)
        val oauth = service()
        val redirect = assertIs<McpConnectResult.Redirect>(ConnectMcpServerUseCaseImpl(oauth)(member, "crm"))
        val done = CompleteMcpAuthorizationUseCaseImpl(oauth)(
            stateOf(redirect.start.authorizationUrl), "code", issuer, null, "browser-member",
        ) { Relay.memberA }
        assertEquals("crm", done.server)
        assertFalse(DisconnectMcpServerUseCaseImpl(oauth)(member, "crm"))

        val records = mutableListOf<OrgAuditRecord>()
        val audit = McpOAuthAuditJournal(OrgAuditTrail { records += it })
        audit.reconnectRequired(binding(crm), "refresh_rejected")
        audit.reconnectRequired(binding(crm, null), "unauthorized")
        assertEquals(McpOAuthAuditJournal.EVENT, records[0].event)
        assertEquals(
            mapOf("reason" to "refresh_rejected", "member" to Relay.memberA.memberId.toString()), records[0].details,
        )
        assertEquals(mapOf("reason" to "unauthorized"), records[1].details)
        assertEquals("crm", records[1].subjectId)
    }

    @Test
    fun bindingsFollowTheServersSharing() {
        val crm = Relay.server("crm", sharing = McpSharing.PER_MEMBER).copy(
            oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE),
        )
        val assignment = McpAssignment(Relay.orgA, crm.id, null, ToolPolicy(null), null, Relay.epoch)
        val own = EffectiveServer(crm, assignment).oauthBinding(Relay.memberA.memberId)!!
        assertEquals(Relay.memberA.memberId, own.subjectId)
        assertEquals(Relay.epoch, own.assignedAt)
        assertFalse(own.shared)
        val shared = EffectiveServer(
            crm.copy(sharing = McpSharing.SHARED), assignment,
        ).oauthBinding(Relay.memberA.memberId)!!
        assertNull(shared.subjectId)
        assertNull(shared.assignedAt)
        assertNull(EffectiveServer(crm.copy(oauth = null), assignment).oauthBinding(Relay.memberA.memberId))
        assertNull(EffectiveServer(crm.copy(url = null), assignment).oauthBinding(Relay.memberA.memberId))
        assertNull(crm.sharedBinding(), "A per-member server is not an administrator's to connect")
        assertNull(crm.copy(sharing = McpSharing.SHARED, ownerMemberId = Relay.memberA.memberId).sharedBinding())
        assertNull(crm.copy(oauth = null).sharedBinding())
        assertNull(crm.copy(sharing = McpSharing.SHARED, url = null).sharedBinding())
        assertEquals(crm.id, crm.copy(sharing = McpSharing.SHARED).sharedBinding()!!.serverId)
        val stdio = Relay.server("tool", transport = McpTransport.STDIO).copy(
            oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE),
        )
        assertNull(stdio.sharedBinding())
    }

    @Test
    fun theSharedRulesReadAsTheSpecificationsDo() {
        assertEquals("auth.example.com", McpOAuthService.hostOf("https://user@auth.example.com:8443/authorize?x#y"))
        assertEquals("[::1]", McpOAuthService.hostOf("https://[::1]:8443/authorize"))
        assertEquals("a.example.com", McpOAuthService.hostOf("https://a.example.com?x"))
        assertEquals("a%2Bb%20c%C3%A9-._~", McpOAuthService.formEncode("a+b cé-._~"))
        assertTrue(McpOAuthService.isScope("a b:c"))
        assertFalse(McpOAuthService.isScope("a  b"))
        assertFalse(McpOAuthService.isScope("a".repeat(1025)))
        assertEquals("invalid_grant", McpOAuthService.errorCode("invalid_grant"))
        assertEquals("error", McpOAuthService.errorCode("Invalid Grant"))
        assertEquals(McpClientAuth.NONE, McpOAuthService.authFor(false, listOf("client_secret_basic")))
        val urls = McpOAuthUrls("http://localhost:8080", "http://localhost:5173")
        assertNull(urls.clientMetadataUrl)
        assertEquals(
            "https://o.example.com/api/v1/mcp/oauth/client.json",
            urls.copy(publicUrl = "https://o.example.com").clientMetadataUrl,
        )
        val connection = McpConnection(
            Uuid.random(), null, McpConnectionStates.CONNECTED, null, null, null, null, false, Relay.epoch, null,
        )
        assertEquals(
            McpConnectionStates.CONNECTED,
            McpOAuthService.stateOf(connection, Relay.epoch, false),
            "No expiry, not spent",
        )
        val spent = connection.copy(expiresAt = Relay.epoch)
        assertEquals(McpConnectionStates.EXPIRED, McpOAuthService.stateOf(spent, Relay.epoch, false))
        assertEquals(
            McpConnectionStates.CONNECTED,
            McpOAuthService.stateOf(spent, Relay.epoch, true),
            "A service account refetches",
        )
        assertEquals(
            McpConnectionStates.CONNECTED, McpOAuthService.stateOf(spent.copy(refreshable = true), Relay.epoch, false),
        )
        assertEquals(
            McpConnectionStates.FAILED,
            McpOAuthService.stateOf(spent.copy(state = McpConnectionStates.FAILED), Relay.epoch, false),
        )
        assertEquals("Ready([REDACTED])", McpTokenClaim.Ready("synthetic", origin).toString())
        assertEquals("Refresh([REDACTED])", refreshClaim().toString())
        assertEquals("McpRevocable([REDACTED])", McpRevocable(origin, "synthetic", null).toString())
        assertFalse(McpOAuthTokens("synthetic-a", "synthetic-r", null, null).toString().contains("synthetic"))
        assertFalse(
            McpOAuthClient(
                "c", "synthetic-s", McpClientAuth.NONE, McpClientRegistration.DYNAMIC,
            ).toString().contains("synthetic"),
        )
    }

    @Test
    fun aClientOfAnotherKindIsReplacedByTheOneTheServerNowUses() = runTest {
        val crm = oauthServer()
        relay.assign(crm, Relay.memberA.memberId)
        discovered(crm)
        val leftover = McpOAuthClient("old-preset", null, McpClientAuth.NONE, McpClientRegistration.PRESET)
        store.registered[crm.id] = McpRegisteredClient(issuer, leftover)
        start()
        assertEquals(1, port.registrations, "A preset client of the same issuer is no registration")
        assertEquals(McpClientRegistration.DYNAMIC, store.registered.getValue(crm.id).client.registration)

        relay.servers.clear()
        val preset = oauthServer(settings = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE, "preset"))
        relay.assign(preset, Relay.memberA.memberId)
        discovered(preset)
        val registered = McpOAuthClient("registered", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
        store.registered[preset.id] = McpRegisteredClient("https://other.example.com", registered)
        start()
        val bound = store.registered.getValue(preset.id)
        assertEquals(
            "preset" to issuer, bound.client.clientId to bound.issuer, "A registration never binds a preset ID",
        )
    }

    @Test
    fun textsOfDifferentLengthsAreNeverTheSame() {
        assertFalse(McpOAuthService.sameText("abc", "abcd"))
        assertFalse(McpOAuthService.sameText("abc", "abd"))
        assertTrue(McpOAuthService.sameText("abc", "abc"))
    }

    @Test
    fun noSecretEverShowsInTheTextOfAClientFlowOrStart() {
        val public = McpOAuthClient("public", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
        assertEquals("McpOAuthClient(public, dynamic, none, secret=none)", public.toString())
        val confidential = McpOAuthClient(
            "c", "synthetic-secret", McpClientAuth.CLIENT_SECRET_BASIC, McpClientRegistration.PRESET,
        )
        assertFalse("synthetic-secret" in confidential.toString())
        val key = McpOAuthKey(Relay.orgA, Uuid.random(), null, null)
        val flow = McpOAuthFlow(
            "synthetic-id", Relay.memberA.memberId, key, origin, true, "https://o.example.com/cb", null,
            "synthetic-verifier", "synthetic-hash", Relay.epoch,
        )
        assertFalse(listOf("synthetic-id", "synthetic-verifier", "synthetic-hash").any { it in flow.toString() })
        val start = McpAuthorizationStart(
            "https://auth.example.com/authorize?state=synthetic-state", "auth.example.com",
        )
        assertEquals("McpAuthorizationStart(auth.example.com, [REDACTED])", start.toString())
    }
}

