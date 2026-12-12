// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.mcprelay.domain.McpAssignment
import run.ostrom.server.mcprelay.domain.McpClaimWindow
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpConnectionStates
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthException
import run.ostrom.server.mcprelay.domain.McpOAuthFlow
import run.ostrom.server.mcprelay.domain.McpOAuthGrant
import run.ostrom.server.mcprelay.domain.McpOAuthKey
import run.ostrom.server.mcprelay.domain.McpOAuthSettings
import run.ostrom.server.mcprelay.domain.McpOAuthTokens
import run.ostrom.server.mcprelay.domain.McpRelayRepository
import run.ostrom.server.mcprelay.domain.McpServer
import run.ostrom.server.mcprelay.domain.McpSharing
import run.ostrom.server.mcprelay.domain.McpTokenClaim
import run.ostrom.server.mcprelay.domain.McpTokenOrigin
import run.ostrom.server.mcprelay.domain.PersonalServerOutcome
import run.ostrom.server.mcprelay.domain.ToolPolicy
import run.ostrom.server.mcprelay.infrastructure.McpOAuthRepositoryImpl
import run.ostrom.server.secrets.SecretsModule
import run.ostrom.server.secrets.domain.SecretCipher
import run.ostrom.server.testing.TestServer
import run.ostrom.server.testing.serverTest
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
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The OAuth store on PostgreSQL as the serving role: sealed columns, the claim's states, the refresh fence, the
 * assignment and server checks of a save, and isolation between organizations.
 */
@Suppress("LargeClass", "LongMethod") // One store, every state of TeamCode's.
class McpOAuthPostgresTest : RelayPostgresHarness() {
    private val endpoint = "https://mcp.example.com/crm"
    private val origin = McpTokenOrigin(
        "https://auth.example.com", "synthetic-client", McpClientRegistration.DYNAMIC, McpClientAuth.NONE,
        "https://auth.example.com/token", "https://auth.example.com/revoke", endpoint,
    )
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    /** The real cipher, with a hook run before each opening of a connection's tokens. */
    private class HookedCipher(private val real: SecretCipher) : SecretCipher {
        var beforeTokenOpen: suspend () -> Unit = {}

        override suspend fun seal(plaintext: ByteArray, context: String): String = real.seal(plaintext, context)

        override suspend fun open(envelope: String, context: String): ByteArray? {
            if (context.startsWith("mcp-oauth-token:")) beforeTokenOpen()
            return real.open(envelope, context)
        }
    }

    private fun window(at: Instant = now) = McpClaimWindow(at, at + 1.minutes, at + 10.seconds, 30.seconds)

    private fun tokens(
        access: String, refresh: String? = "synthetic-refresh", expiresAt: Instant? = now + 1.minutes * 60,
    ) =
        McpOAuthTokens(access, refresh, expiresAt, "a b")

    private class Fixture(val server: TestServer) {
        val database: JdbcDatabase = server.koin.get()
        val relay: McpRelayRepository = server.koin.get()
        val cipher = HookedCipher(server.koin.get())
        val store = McpOAuthRepositoryImpl(database, cipher, TestClock())
    }

    private suspend fun Fixture.oauthServer(
        name: String = "crm",
        org: Uuid = Relay.orgA,
        sharing: McpSharing = McpSharing.PER_MEMBER,
        grant: McpOAuthGrant = McpOAuthGrant.AUTHORIZATION_CODE,
    ): McpServer {
        val server = Relay.server(name, org = org, sharing = sharing).copy(oauth = McpOAuthSettings(grant, "id"))
        assertTrue(relay.createServer(server))
        return server
    }

    private suspend fun Fixture.assign(server: McpServer, member: Uuid?, at: Instant = Relay.epoch): McpAssignment =
        McpAssignment(server.orgId, server.id, member, ToolPolicy(null), null, at).also { relay.putAssignment(it) }

    private fun key(server: McpServer, member: Uuid? = Relay.memberA.memberId, at: Instant? = Relay.epoch) =
        McpOAuthKey(server.orgId, server.id, member, if (member == null) null else at)

    private suspend fun Fixture.texts(sql: String) = server.database.superuserTexts(sql)

    private suspend fun Fixture.exec(sql: String) = server.database.superuserJdbc.query { exec(sql) }

    private fun oauthTest(block: suspend Fixture.() -> Unit) =
        serverTest(listOf(SecretsModule, McpRelayModule), overrides) { server -> Fixture(server).block() }

    @Test
    fun registeredClientsKeepOnlyADynamicClientsSecretSealed() = oauthTest {
        val crm = oauthServer()
        assertNull(store.registeredClient(Relay.orgA, crm.id))
        val dynamic = McpOAuthClient(
            "synthetic-client",
            "synthetic-client-secret",
            McpClientAuth.CLIENT_SECRET_POST,
            McpClientRegistration.DYNAMIC,
        )
        store.saveRegisteredClient(Relay.orgA, crm.id, "https://auth.example.com", dynamic)
        val read = store.registeredClient(Relay.orgA, crm.id)!!
        assertEquals("https://auth.example.com", read.issuer)
        assertEquals("synthetic-client-secret", read.client.secret)
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, read.client.auth)
        assertFalse(texts("SELECT secret_sealed FROM mcp_relay_oauth_clients").single()!!.contains("synthetic"))
        assertNull(store.registeredClient(Relay.orgB, crm.id), "Another organization sees no client")

        val wiki = oauthServer("wiki", sharing = McpSharing.SHARED)
        store.saveRegisteredClient(
            Relay.orgA, wiki.id, "https://auth.example.com",
            McpOAuthClient("preset", "never-stored", McpClientAuth.CLIENT_SECRET_BASIC, McpClientRegistration.PRESET),
        )
        assertNull(
            store.registeredClient(Relay.orgA, wiki.id)!!.client.secret, "A preset client's secret is the server's",
        )
        store.saveRegisteredClient(
            Relay.orgA,
            wiki.id,
            "https://auth.example.com",
            McpOAuthClient("public", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC),
        )
        assertEquals("public", store.registeredClient(Relay.orgA, wiki.id)!!.client.clientId)

        // An envelope moved to another server's row does not open; unknown values withhold the client.
        exec(
            """UPDATE mcp_relay_oauth_clients SET secret_sealed = """ +
                """(SELECT secret_sealed FROM mcp_relay_oauth_clients WHERE server_id = '${crm.id}')""" +
                """ WHERE server_id = '${wiki.id}'""",
        )
        assertNull(store.registeredClient(Relay.orgA, wiki.id))
        exec("UPDATE mcp_relay_oauth_clients SET client_auth = 'private_key_jwt' WHERE server_id = '${crm.id}'")
        assertNull(store.registeredClient(Relay.orgA, crm.id))
        exec("UPDATE mcp_relay_oauth_clients SET registration = 'software_statement' WHERE server_id = '${crm.id}'")
        assertNull(store.registeredClient(Relay.orgA, crm.id))
        store.forgetRegisteredClient(Relay.orgA, crm.id)
        assertEquals(listOf<String?>("1"), texts("SELECT count(*) FROM mcp_relay_oauth_clients"))
    }

    private fun flow(
        id: String, server: McpServer, expiresAt: Instant = now + 10.minutes, member: Uuid = Relay.memberA.memberId,
    ) =
        McpOAuthFlow(
            id, member, key(server, member), origin, true, "https://ostrom.example.com/cb", null,
            "synthetic-verifier-$id", "b".repeat(64), expiresAt,
        )

    @Test
    fun aFlowIsSealedSingleUseAndReplacedByTheNextStart() = oauthTest {
        val crm = oauthServer()
        val wiki = oauthServer("wiki")
        store.startFlow(flow("f1", crm), now)
        assertFalse(texts("SELECT verifier_sealed FROM mcp_relay_oauth_flows").single()!!.contains("synthetic"))
        val read = store.flow(Relay.orgA, "f1")!!
        assertEquals("synthetic-verifier-f1", read.verifier)
        assertEquals(origin, read.origin)
        assertEquals(key(crm), read.key)
        assertTrue(read.issRequired)
        assertNull(read.scope)
        assertNull(store.flow(Relay.orgB, "f1"), "Another organization finds no flow")
        assertFalse(store.consumeFlow(Relay.orgB, "f1"))

        // A second start for the same server replaces the first; the org's expired flows go too.
        store.startFlow(flow("other-server", wiki, expiresAt = now - 1.seconds), now - 1.minutes)
        store.startFlow(flow("other-member", crm, member = Relay.otherA.memberId), now)
        store.startFlow(flow("f2", crm), now)
        assertNull(store.flow(Relay.orgA, "f1"))
        assertNull(store.flow(Relay.orgA, "other-server"), "Expired")
        assertEquals("synthetic-verifier-other-member", store.flow(Relay.orgA, "other-member")!!.verifier)
        assertTrue(store.consumeFlow(Relay.orgA, "f2"))
        assertFalse(store.consumeFlow(Relay.orgA, "f2"))

        store.startFlow(flow("moved", wiki), now)
        exec(
            """UPDATE mcp_relay_oauth_flows SET verifier_sealed = """ +
                """(SELECT verifier_sealed FROM mcp_relay_oauth_flows WHERE id = 'other-member')""" +
                """ WHERE id = 'moved'""",
        )
        assertNull(store.flow(Relay.orgA, "moved"), "A verifier moved to another flow does not open")
        exec("UPDATE mcp_relay_oauth_flows SET origin = '{\"clientId\":1}' WHERE id = 'other-member'")
        assertNull(store.flow(Relay.orgA, "other-member"))
        exec("UPDATE mcp_relay_oauth_flows SET origin = replace(origin, '\"none\"', '\"jwt\"') WHERE id = 'moved'")
        assertNull(store.flow(Relay.orgA, "moved"))
        store.startFlow(flow("unknown", crm), now)
        exec(
            """UPDATE mcp_relay_oauth_flows SET origin = replace(origin, '"dynamic"', '"other"')""" +
                """ WHERE id = 'unknown'""",
        )
        assertNull(store.flow(Relay.orgA, "unknown"))
        assertNull(store.flow(Relay.orgA, "missing"))
    }

    @Test
    fun tokensAreSavedOnlyForTheAssignmentAndPersonThatStillStand() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        suspend fun refused(key: McpOAuthKey, by: Uuid?) {
            val error = assertFailsWith<McpOAuthException> {
                store.saveTokens(key, by, origin, tokens("synthetic-x"), now)
            }
            assertEquals("mcp_oauth_assignment_changed", error.type)
        }
        refused(key(crm), Relay.adminA.memberId)
        refused(key(crm, at = Relay.epoch - 1.seconds), Relay.memberA.memberId)
        refused(key(crm, at = null), Relay.memberA.memberId)
        refused(key(crm, null), null)
        refused(key(crm).copy(orgId = Relay.orgB), Relay.memberA.memberId)
        store.saveTokens(key(crm), Relay.memberA.memberId, origin, tokens("synthetic-first"), now)
        assertFalse(texts("SELECT tokens_sealed FROM mcp_relay_oauth_tokens").single()!!.contains("synthetic"))
        store.saveTokens(
            key(crm),
            null,
            origin,
            tokens("synthetic-second").let { McpOAuthTokens(it.accessToken, null, null, "bad\"scope") },
            now,
        )
        assertEquals(
            listOf<String?>("2"),
            texts("SELECT token_version FROM mcp_relay_oauth_tokens"),
            "A reconnection is a new version",
        )
        val connection = store.connections(Relay.orgA, listOf(key(crm))).values.single()
        assertNull(connection.scope, "A scope that is not one is not kept")
        assertFalse(connection.refreshable)
        assertEquals(McpConnectionStates.CONNECTED, connection.state)

        // The organization's row stands for every member.
        assign(crm, null, Relay.epoch + 1.seconds)
        store.saveTokens(
            key(crm, Relay.otherA.memberId, Relay.epoch + 1.seconds),
            Relay.otherA.memberId,
            origin,
            tokens("synthetic-other"),
            now,
        )

        // A shared team server: anyone the service allowed, or the relay's own fetch; a personal one: its owner.
        val wiki = oauthServer("wiki", sharing = McpSharing.SHARED)
        refused(key(wiki), Relay.memberA.memberId)
        store.saveTokens(key(wiki, null), Relay.adminA.memberId, origin, tokens("synthetic-wiki"), now)
        val personal = Relay.server("mine").copy(
            oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE), ownerMemberId = Relay.memberA.memberId,
        )
        assertEquals(PersonalServerOutcome.CREATED, relay.createPersonalServer(personal, 10))
        refused(key(personal, null), Relay.otherA.memberId)
        store.saveTokens(key(personal, null), Relay.memberA.memberId, origin, tokens("synthetic-mine"), now)
        store.saveTokens(key(personal, null), null, origin, tokens("synthetic-mine-2"), now)
        val plain = Relay.server("plain")
        relay.createServer(plain)
        refused(key(plain, null), null)
        val keys = listOf(
            key(crm), key(crm, Relay.otherA.memberId, Relay.epoch + 1.seconds), key(wiki, null), key(personal, null),
        )
        assertEquals(4, store.connections(Relay.orgA, keys).size)
        assertTrue(store.connections(Relay.orgA, emptyList()).isEmpty())
        assertTrue(store.connections(Relay.orgB, keys).isEmpty(), "Another organization sees no connection")
        assertEquals(1, store.connections(Relay.orgA, listOf(key(wiki, null))).size)
        assertTrue(
            store.connections(Relay.orgA, listOf(key(crm, at = Relay.epoch + 5.seconds))).isEmpty(),
            "An earlier assignment's",
        )
    }

    @Test
    fun aClaimHandsOutTheTokenRefreshesOnceOrEndsTheConnection() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        val key = key(crm)
        assertSame(McpTokenClaim.NotConnected, store.claim(key, false, window(), null))
        store.saveTokens(key, Relay.memberA.memberId, origin, tokens("synthetic-valid"), now)
        assertSame(
            McpTokenClaim.NotConnected,
            store.claim(key.copy(assignedAt = Relay.epoch - 1.seconds), false, window(), null),
        )
        assertSame(McpTokenClaim.NotConnected, store.claim(key.copy(orgId = Relay.orgB), false, window(), null))
        assertEquals(
            "synthetic-valid", assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(), null)).accessToken,
        )

        // About to expire: the first caller refreshes, a second waits or keeps using a still valid token.
        val late = now + 59.minutes + 30.seconds
        val refresh = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late), null))
        assertEquals("synthetic-refresh", refresh.refreshToken)
        assertEquals(1, refresh.tokenVersion)
        assertEquals("a b", refresh.scope)
        assertEquals(origin, refresh.origin)
        assertEquals(
            "synthetic-valid", assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), null)).accessToken,
        )
        val lastSeconds = now + 59.minutes + 55.seconds
        assertSame(McpTokenClaim.Wait, store.claim(key, false, window(lastSeconds), null))
        assertSame(
            McpTokenClaim.Wait, store.claim(key, false, window(late), "synthetic-valid"), "The refused token waits too",
        )
        // A silent owner is taken over; its write is then fenced.
        val takeover = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late + 31.seconds), null))
        assertFalse(store.completeRefresh(key, refresh, tokens("synthetic-fenced"), late))
        assertFalse(store.abandonRefresh(key, refresh, McpConnectionStates.EXPIRED, "x"))
        assertTrue(store.completeRefresh(key, takeover, McpOAuthTokens("synthetic-refreshed", null, null, null), late))
        val ready = assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), null))
        assertEquals("synthetic-refreshed", ready.accessToken)
        val connection = store.connections(Relay.orgA, listOf(key)).values.single()
        assertTrue(connection.refreshable, "A refresh without a new refresh token keeps the current one")
        assertEquals("a b", connection.scope)

        // The upstream refused the current token: refresh it; another replica's newer token is used as is.
        val refused = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late), "synthetic-refreshed"))
        assertEquals("synthetic-refresh", refused.refreshToken)
        assertFalse(store.abandonRefresh(key, refused, null, null), "Given back, nothing ended")
        assertEquals(
            "synthetic-refreshed",
            assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), "synthetic-older")).accessToken,
        )
        // A pending refresh left over by a crash is cleared by the next read of a valid token.
        val crashed = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late), "synthetic-refreshed"))
        assertTrue(
            store.completeRefresh(
                key, crashed, McpOAuthTokens("synthetic-long", "synthetic-r2", null, "bad\"scope"), late,
            ),
        )
        assertNull(store.connections(Relay.orgA, listOf(key)).values.single().scope)
        exec("UPDATE mcp_relay_oauth_tokens SET refresh_pending = true, refresh_started_at = '2026-01-01T00:00:00Z'")
        assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), null))
        assertEquals(listOf<String?>("f"), texts("SELECT refresh_pending FROM mcp_relay_oauth_tokens"))

        // A refusal ends the connection; an ended one is unusable.
        val rejected = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late), "synthetic-long"))
        assertTrue(store.abandonRefresh(key, rejected, McpConnectionStates.EXPIRED, "refresh_rejected"))
        val expired = assertIs<McpTokenClaim.Unusable>(store.claim(key, false, window(late), null))
        assertEquals(McpConnectionStates.EXPIRED, expired.state)
        assertNull(expired.ended)
        assertEquals("refresh_rejected", store.connections(Relay.orgA, listOf(key)).values.single().failure)
    }

    @Test
    fun aConnectionWithoutRefreshTokenEndsWhenItsTokenIsSpent() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        val key = key(crm)
        store.saveTokens(key, null, origin, tokens("synthetic-once", refresh = null), now)
        val late = now + 59.minutes + 30.seconds
        assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), null), "Still usable for a while")
        val ended = assertIs<McpTokenClaim.Unusable>(
            store.claim(key, false, window(now + 59.minutes + 55.seconds), null),
        )
        assertEquals("no_refresh_token", ended.ended)
        assertEquals("no_refresh_token", store.connections(Relay.orgA, listOf(key)).values.single().failure)
        store.saveTokens(key, null, origin, tokens("synthetic-once", refresh = null), now)
        assertEquals(
            "no_refresh_token",
            assertIs<McpTokenClaim.Unusable>(store.claim(key, false, window(late), "synthetic-once")).ended,
        )
        store.saveTokens(key, null, origin, tokens("synthetic-once", refresh = null, expiresAt = null), now)
        assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(late), null))

        // A service account's token is fetched again instead (a refresh without refresh token).
        val metrics = oauthServer("metrics", sharing = McpSharing.SHARED, grant = McpOAuthGrant.CLIENT_CREDENTIALS)
        val shared = key(metrics, null)
        store.saveTokens(shared, null, origin, tokens("synthetic-service", refresh = null), now)
        val refetch = assertIs<McpTokenClaim.Refresh>(
            store.claim(shared, true, window(now + 59.minutes + 55.seconds), null),
        )
        assertNull(refetch.refreshToken)
        assertTrue(store.completeRefresh(shared, refetch, tokens("synthetic-service-2", refresh = null), now))
        assertFalse(store.connections(Relay.orgA, listOf(shared)).values.single().refreshable)
    }

    @Test
    fun unreadableTokensEndTheConnectionAndAMovingRowIsReadAgain() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        assign(crm, Relay.otherA.memberId)
        val key = key(crm)
        val other = key(crm, Relay.otherA.memberId)
        store.saveTokens(key, null, origin, tokens("synthetic-a"), now)
        store.saveTokens(other, null, origin, tokens("synthetic-b"), now)

        // Rewritten at each reading: read again, then asked to wait.
        var rewrites = 0
        cipher.beforeTokenOpen = {
            rewrites++
            store.saveTokens(key, null, origin, tokens("synthetic-a-$rewrites"), now)
        }
        assertSame(McpTokenClaim.Wait, store.claim(key, false, window(), null))
        assertEquals(3, rewrites)
        var once = true
        cipher.beforeTokenOpen = {
            if (once) store.saveTokens(key, null, origin, tokens("synthetic-a-new"), now)
            once = false
        }
        assertEquals(
            "synthetic-a-new", assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(), null)).accessToken,
        )
        cipher.beforeTokenOpen = {}

        // An envelope moved to another member's row does not open there.
        exec(
            """UPDATE mcp_relay_oauth_tokens SET tokens_sealed = """ +
                """(SELECT tokens_sealed FROM mcp_relay_oauth_tokens""" +
                """ WHERE subject_id = '${Relay.memberA.memberId}')""" +
                """ WHERE subject_id = '${Relay.otherA.memberId}'""",
        )
        val moved = assertIs<McpTokenClaim.Unusable>(store.claim(other, false, window(), null))
        assertEquals("unreadable", moved.ended)
        assertNull(store.remove(other), "Nothing to revoke when nothing opens")
        store.saveTokens(other, null, origin, tokens("synthetic-b"), now)
        exec("UPDATE mcp_relay_oauth_tokens SET origin = '{}' WHERE subject_id = '${Relay.otherA.memberId}'")
        assertEquals("unreadable", assertIs<McpTokenClaim.Unusable>(store.claim(other, false, window(), null)).ended)
        assertNull(store.remove(other))

        // Opened by the key, but not tokens.
        val cipherOf: SecretCipher = server.koin.get()
        val foreign = cipherOf.seal(
            "not json".encodeToByteArray(), "mcp-oauth-token:${Relay.orgA}:${crm.id}:${Relay.memberA.memberId}",
        )
        exec(
            """UPDATE mcp_relay_oauth_tokens SET tokens_sealed = '$foreign'""" +
                """ WHERE subject_id = '${Relay.memberA.memberId}'""",
        )
        assertEquals("unreadable", assertIs<McpTokenClaim.Unusable>(store.claim(key, false, window(), null)).ended)
    }

    @Test
    fun endingRequiringAScopeAndRemovingActOnTheCurrentConnectionOnly() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        val key = key(crm)
        assertFalse(store.end(key, McpConnectionStates.EXPIRED, "unauthorized"))
        store.requireScope(key, "a")
        assertNull(store.remove(key))
        store.saveTokens(key, null, origin, tokens("synthetic-a"), now)
        assertFalse(store.end(key.copy(assignedAt = Relay.epoch - 1.seconds), McpConnectionStates.EXPIRED, "x"))
        store.requireScope(key.copy(assignedAt = Relay.epoch - 1.seconds), "z")
        store.requireScope(key, "a b")
        store.requireScope(key, "c")
        store.requireScope(key, "bad\"scope")
        assertEquals("a b c", store.connections(Relay.orgA, listOf(key)).values.single().requiredScope)
        assertTrue(store.end(key, McpConnectionStates.EXPIRED, "unauthorized"))
        assertFalse(store.end(key, McpConnectionStates.EXPIRED, "unauthorized"), "Ended once")

        store.saveTokens(key, null, origin, tokens("synthetic-b"), now)
        assertNull(
            store.connections(Relay.orgA, listOf(key)).values.single().requiredScope, "A new connection asks afresh",
        )
        store.startFlow(flow("pending", crm), now)
        assertNull(store.remove(key.copy(orgId = Relay.orgB)), "Another organization removes nothing")
        val removed = store.remove(key)!!
        assertEquals("synthetic-b", removed.accessToken)
        assertEquals("synthetic-refresh", removed.refreshToken)
        assertEquals(origin, removed.origin)
        assertNull(store.flow(Relay.orgA, "pending"), "The member's pending authorization goes with it")
        assertTrue(store.connections(Relay.orgA, listOf(key)).isEmpty())
        val wiki = oauthServer("wiki", sharing = McpSharing.SHARED)
        store.saveTokens(key(wiki, null), null, origin, tokens("synthetic-w"), now)
        assertEquals("synthetic-w", store.remove(key(wiki, null))!!.accessToken)
    }

    @Test
    fun assignmentAndServerChangesDropTheConnectionsTheyEnd() = oauthTest {
        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        assign(crm, Relay.otherA.memberId)
        store.saveTokens(key(crm), null, origin, tokens("synthetic-a"), now)
        store.saveTokens(key(crm, Relay.otherA.memberId), null, origin, tokens("synthetic-b"), now)
        suspend fun subjects() = texts("SELECT subject_id FROM mcp_relay_oauth_tokens ORDER BY subject_id")

        // A new assignment replaces the member's: its connection goes; the other member's stays.
        assign(crm, Relay.memberA.memberId, Relay.epoch + 1.seconds)
        assertEquals(listOf<String?>(Relay.otherA.memberId.toString()), subjects())
        // The organization's row added and removed: the member's own assignment still stands.
        assign(crm, null, Relay.epoch + 2.seconds)
        store.saveTokens(
            key(crm, Relay.memberA.memberId, Relay.epoch + 1.seconds), null, origin, tokens("synthetic-a2"), now,
        )
        relay.deleteAssignment(Relay.orgA, crm.id, null)
        assertEquals(2, subjects().size)
        relay.deleteAssignment(Relay.orgA, crm.id, Relay.otherA.memberId)
        assertEquals(listOf<String?>(Relay.memberA.memberId.toString()), subjects())

        // A service account's tokens go with its client secret; other edits keep them.
        val secret = Uuid.random()
        val metrics = Relay.server("metrics").copy(
            oauth = McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, "s", secret),
        )
        relay.createServer(metrics)
        store.saveTokens(key(metrics, null), null, origin, tokens("synthetic-m"), now)
        relay.updateServer(metrics.copy(version = 2))
        assertEquals(1, store.connections(Relay.orgA, listOf(key(metrics, null))).size)
        relay.updateServer(metrics.copy(version = 3, oauth = metrics.oauth!!.copy(clientSecretId = Uuid.random())))
        assertTrue(store.connections(Relay.orgA, listOf(key(metrics, null))).isEmpty())

        // A personal server made a team one drops everything its owner connected.
        val personal = Relay.server("mine").copy(
            oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE), ownerMemberId = Relay.memberA.memberId,
        )
        assertEquals(PersonalServerOutcome.CREATED, relay.createPersonalServer(personal, 10))
        store.saveTokens(key(personal, null), null, origin, tokens("synthetic-p"), now)
        store.saveRegisteredClient(
            Relay.orgA,
            personal.id,
            "https://auth.example.com",
            McpOAuthClient("c", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC),
        )
        val pending = flow("personal", personal).let {
            McpOAuthFlow(
                it.id, it.memberId, key(personal, null), origin, false, it.redirectUri, null, "v", it.browserHash,
                it.expiresAt,
            )
        }
        store.startFlow(pending, now)
        relay.promoteServer(Relay.orgA, personal.id, personal.version, 100)
        assertTrue(store.connections(Relay.orgA, listOf(key(personal, null))).isEmpty())
        assertNull(store.registeredClient(Relay.orgA, personal.id))
        assertNull(store.flow(Relay.orgA, "personal"))

        // Settings this version cannot read withhold the server.
        exec("UPDATE mcp_relay_servers SET oauth = '{\"grant\":\"device_code\"}' WHERE id = '${crm.id}'")
        assertNull(relay.getServer(Relay.orgA, crm.id))
        assertNull(relay.effectiveServer(Relay.orgA, Relay.memberA.memberId, "crm"))
        assertTrue(relay.effectiveServers(Relay.orgA, Relay.memberA.memberId, 10).none { it.server.name == "crm" })
        exec("UPDATE mcp_relay_servers SET transport = 'STDIO' WHERE id = '${crm.id}'")
        assertEquals(emptyList(), relay.orgHostedAssignments(Relay.orgA, 10))
        exec("UPDATE mcp_relay_servers SET transport = 'HTTP' WHERE id = '${crm.id}'")
        exec(
            """UPDATE mcp_relay_servers SET oauth = '{"grant":"authorization_code","clientAuth":"jwt"}'""" +
                """ WHERE id = '${crm.id}'""",
        )
        assertNull(relay.getServer(Relay.orgA, crm.id))
        exec("UPDATE mcp_relay_servers SET oauth = 'not json' WHERE id = '${crm.id}'")
        assertNull(relay.getServer(Relay.orgA, crm.id))
        exec(
            """UPDATE mcp_relay_servers SET oauth = """ +
                """'{"grant":"authorization_code","clientAuth":"none","scope":"a"}'""" +
                """ WHERE id = '${crm.id}'""",
        )
        assertEquals(McpClientAuth.NONE, relay.getServer(Relay.orgA, crm.id)!!.oauth!!.clientAuth)
    }

    @Test
    fun optionalPartsStayAbsentAndOnlyTheAskedConnectionsAreRead() = oauthTest {
        val basic = Relay.server("basic").copy(
            oauth = McpOAuthSettings(
                McpOAuthGrant.AUTHORIZATION_CODE, "id", clientAuth = McpClientAuth.CLIENT_SECRET_BASIC,
            ),
        )
        assertTrue(relay.createServer(basic))
        assertEquals(McpClientAuth.CLIENT_SECRET_BASIC, relay.getServer(Relay.orgA, basic.id)!!.oauth!!.clientAuth)

        val crm = oauthServer()
        assign(crm, Relay.memberA.memberId)
        assign(crm, Relay.otherA.memberId)
        val key = key(crm)
        store.saveTokens(
            key, null, origin, McpOAuthTokens("synthetic-bare", "synthetic-r", now + 1.minutes * 60, null), now,
        )
        store.saveTokens(key(crm, Relay.otherA.memberId), null, origin, tokens("synthetic-other"), now)
        val wiki = oauthServer("wiki", sharing = McpSharing.SHARED)
        // The other member's row matches the asked servers and subjects but is no asked key.
        val asked = store.connections(Relay.orgA, listOf(key, key(wiki, Relay.otherA.memberId)))
        assertEquals(setOf(crm.id to Relay.memberA.memberId), asked.keys)
        assertNull(asked.values.single().scope)

        // A pending flag without its start time is no refresh in flight.
        exec("UPDATE mcp_relay_oauth_tokens SET refresh_pending = true, refresh_started_at = NULL")
        assertIs<McpTokenClaim.Ready>(store.claim(key, false, window(), null))
        val late = now + 59.minutes + 30.seconds
        val refresh = assertIs<McpTokenClaim.Refresh>(store.claim(key, false, window(late), null))
        assertNull(refresh.scope)
        assertTrue(store.completeRefresh(key, refresh, McpOAuthTokens("synthetic-next", null, null, null), late))
        assertNull(store.connections(Relay.orgA, listOf(key)).values.single().scope)

        store.requireScope(key, " a  b ")
        assertEquals("a b", store.connections(Relay.orgA, listOf(key)).values.single().requiredScope)
    }
}

