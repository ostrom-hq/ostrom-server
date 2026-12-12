// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.mcprelay.domain.McpAuthorizationServer
import run.ostrom.server.mcprelay.domain.McpBearerChallenge
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthException
import run.ostrom.server.mcprelay.domain.McpTokenResult
import run.ostrom.server.mcprelay.infrastructure.BearerChallenges
import run.ostrom.server.mcprelay.infrastructure.HttpMcpOAuth
import run.ostrom.server.mcprelay.infrastructure.UpstreamAddressGuard
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Discovery, registration, token requests, revocation and challenge parsing against Ktor's mock engine: no network. */
@Suppress("LongMethod") // One test per exchange, every refusal in it.
class HttpMcpOAuthTest {
    private val endpoint = "https://mcp.example.com/tenant/mcp"
    private val issuer = "https://auth.example.com/tenant"
    private val prmUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/tenant/mcp"
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = object : Clock {
        override fun now() = this@HttpMcpOAuthTest.now
    }
    private val requests = mutableListOf<HttpRequestData>()

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun oauth(
        timeout: kotlin.time.Duration = 5.seconds,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ) = HttpMcpOAuth(
        HttpClient(
            MockEngine { request ->
                requests += request
                handler(request)
            },
        ) {
            followRedirects = false
            expectSuccess = false
        },
        UpstreamAddressGuard(),
        clock,
        timeout,
    )

    private fun metadata(issuer: String = this.issuer, extra: String = "") =
        """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token",""" +
            """"code_challenge_methods_supported":["S256",3]$extra}"""

    private fun prm(resource: String = endpoint, servers: String = """["$issuer"]""") =
        """{"resource":"$resource","authorization_servers":$servers,"scopes_supported":["files:read"]}"""

    /** A server answering 401 [challenge] on its endpoint, [prm] at [prmAt], and [server] at [serverAt]. */
    private fun discovery(
        challenge: String? = """Bearer scope="files:read"""",
        prmAt: String = prmUrl,
        prm: String = prm(),
        serverAt: String = "$issuer/.well-known/openid-configuration",
        server: String = metadata(),
    ) = oauth { request ->
        val url = request.url.toString()
        when {
            request.method == HttpMethod.Post && url == endpoint ->
                if (challenge == null) {
                    respond("", HttpStatusCode.Unauthorized)
                } else {
                    respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, challenge))
                }
            url == prmAt -> json(prm)
            url == serverAt -> json(server)
            else -> respond("", HttpStatusCode.NotFound)
        }
    }

    private suspend fun failure(
        block: suspend () -> Unit,
    ): McpOAuthException = assertFailsWith<McpOAuthException> { block() }

    @Test
    fun bearerChallengesAreParsedAmongOtherSchemes() {
        val metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource"
        assertEquals(
            McpBearerChallenge(401, "invalid_token", "a b", metadataUrl),
            BearerChallenges.parse(
                401,
                listOf(
                    """Basic realm="x", Bearer error="invalid_token", scope="a b", """ +
                        """resource_metadata="$metadataUrl"""",
                ),
            ),
        )
        assertEquals(
            McpBearerChallenge(403, "insufficient_scope", "files:write", null),
            BearerChallenges.parse(403, listOf("""Bearer error=insufficient_scope,scope="files:write"""")),
        )
        assertEquals(
            McpBearerChallenge(401, null, null, null),
            BearerChallenges.parse(401, listOf("Basic realm=\"scope=x\"")),
            "Parameters of another scheme are ignored",
        )
        assertEquals(McpBearerChallenge(401, null, null, null), BearerChallenges.parse(401, emptyList()))
        // The first Bearer challenge only, the first value of a repeated parameter, escapes and spaces around '='.
        assertEquals(
            McpBearerChallenge(401, "a", "x\"y", null),
            BearerChallenges.parse(
                401, listOf("Basic abc==, ,Bearer error = a, error=b, scope=\"x\\\"y\" Bearer error=c"),
            ),
        )
        assertEquals(
            McpBearerChallenge(401, null, "s", null),
            BearerChallenges.parse(
                401,
                listOf("Negotiate", "bearer error=\"${"e".repeat(2049)}\", scope=s, unterminated=\"abc"),
            ),
            "An overlong value is dropped",
        )
        assertEquals(McpBearerChallenge(401, null, null, null), BearerChallenges.parse(401, listOf("Bearer")))
        assertEquals(McpBearerChallenge(401, null, null, null), BearerChallenges.parse(401, listOf("Bearer x\\")))
    }

    @Test
    fun discoveryFollowsTheSpecificationOrder() = realTime {
        val found = discovery().discover(endpoint)
        assertEquals(endpoint, found.resource)
        assertEquals("files:read", found.challengeScope)
        assertEquals(listOf("files:read"), found.scopesSupported)
        assertEquals("$issuer/token", found.server.tokenEndpoint)
        assertEquals("$issuer/authorize", found.server.authorizationEndpoint)
        assertEquals(listOf("S256"), found.server.codeChallengeMethods)
        assertNull(found.server.registrationEndpoint)
        assertFalse(found.server.clientIdMetadataDocumentSupported)
        assertFalse(found.server.issParameterSupported)
        assertEquals(
            listOf(
                endpoint, prmUrl,
                "https://auth.example.com/.well-known/oauth-authorization-server/tenant",
                "https://auth.example.com/.well-known/openid-configuration/tenant",
                "https://auth.example.com/tenant/.well-known/openid-configuration",
            ),
            requests.map { it.url.toString() },
            "Path insertion first, then OpenID Connect, then path appending",
        )
        val probe = Json.parseToJsonElement((requests.first().body as TextContent).text).jsonObject
        assertEquals("initialize", probe["method"]!!.jsonPrimitive.content)
        assertNull(requests.first().headers[HttpHeaders.Authorization])
    }

    @Test
    fun discoveryReadsTheChallengesMetadataAndARootIssuer() = realTime {
        val root = "https://auth.example.com"
        val extra = ""","registration_endpoint":"$root/register","revocation_endpoint":"$root/revoke",""" +
            """"scopes_supported":["a","offline_access"],"token_endpoint_auth_methods_supported":["none"],""" +
            """"client_id_metadata_document_supported":true,"authorization_response_iss_parameter_supported":true"""
        val custom = "https://mcp.example.com/meta"
        val found = discovery(
            challenge = """Bearer resource_metadata="$custom", scope=" """",
            prmAt = custom,
            prm = prm(resource = "https://mcp.example.com/", servers = """[3, "$root"]"""),
            serverAt = "$root/.well-known/oauth-authorization-server",
            server = metadata(root, extra),
        ).discover(endpoint)
        assertEquals("https://mcp.example.com/", found.resource, "A resource of the whole origin covers the endpoint")
        assertNull(found.challengeScope, "A blank challenge scope is none")
        assertEquals("$root/register", found.server.registrationEndpoint)
        assertEquals("$root/revoke", found.server.revocationEndpoint)
        assertTrue(found.server.clientIdMetadataDocumentSupported)
        assertTrue(found.server.issParameterSupported)
        assertEquals(listOf("none"), found.server.tokenAuthMethods)
    }

    @Test
    fun discoveryFallsBackToTheRootMetadataAndSkipsUnreadableDocuments() = realTime {
        val oauth = oauth { request ->
            when (request.url.toString()) {
                endpoint -> respond("", HttpStatusCode.Unauthorized)
                prmUrl -> json("[1]")
                "https://mcp.example.com/.well-known/oauth-protected-resource" -> json(prm())
                "https://auth.example.com/.well-known/oauth-authorization-server/tenant" -> json("not json")
                "https://auth.example.com/.well-known/openid-configuration/tenant" -> json(metadata())
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertEquals("$issuer/token", oauth.discover(endpoint).server.tokenEndpoint)
        assertNull(oauth.discover("https://mcp.example.com/tenant/mcp/").challengeScope)
    }

    @Test
    fun discoveryRefusesWhatItCannotTrust() = realTime {
        suspend fun refused(expected: String, oauth: HttpMcpOAuth, at: String = endpoint) {
            val error = failure { oauth.discover(at) }
            assertEquals("mcp_oauth_discovery", error.type, expected)
            assertTrue(error.message!!.contains(expected), "${error.message} should say $expected")
        }
        refused("must be an HTTPS URL", discovery(), "http://mcp.example.com/mcp")
        refused("private or reserved address", discovery(), "https://10.0.0.1/mcp")
        refused("must be an HTTPS URL", discovery(), "https://user@mcp.example.com/mcp")
        refused("must be an HTTPS URL", discovery(), "https://mcp.example.com/a b")
        refused("must be an HTTPS URL", discovery(), "https://mcp.example.com/\u0001")
        refused("must be an HTTPS URL", discovery(), "https://mcp.example.com/" + "a".repeat(2048))
        refused("not a valid URL", discovery(), "https://mcp.example.com:99999/mcp")
        refused("publishes no OAuth protected resource metadata", discovery(prmAt = "https://elsewhere.example.com"))
        refused(
            "could not be read",
            discovery(challenge = """Bearer resource_metadata="https://mcp.example.com/missing""""),
        )
        val atPrm = """Bearer resource_metadata="$prmUrl""""
        refused("not a JSON object", discovery(challenge = atPrm, prm = "{"))
        refused("names no resource", discovery(prm = """{"authorization_servers":["$issuer"]}"""))
        refused("names no resource", discovery(prm = """{"resource":3,"authorization_servers":["$issuer"]}"""))
        refused("another resource", discovery(prm = prm(resource = "https://other.example.com/tenant/mcp")))
        refused("another resource", discovery(prm = prm(resource = "https://mcp.example.com/ten")))
        refused("another resource", discovery(prm = prm(resource = "$endpoint?x=1")))
        refused("another resource", discovery(prm = prm(resource = "$endpoint#x")))
        refused("names no authorization server", discovery(prm = prm(servers = "[]")))
        refused("names no authorization server", discovery(prm = prm(servers = "\"x\"")))
        refused("not a valid issuer URL", discovery(prm = prm(servers = """["$issuer?x"]""")))
        refused("not a valid issuer URL", discovery(prm = prm(servers = """["$issuer#x"]""")))
        refused("publishes no metadata", discovery(serverAt = "https://nowhere.example.com"))
        refused(
            "names another issuer",
            discovery(
                serverAt = "$issuer/.well-known/openid-configuration", server = metadata("https://other.example.com"),
            ),
        )
        val noToken = """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize"}"""
        refused("no token endpoint", discovery(serverAt = "$issuer/.well-known/openid-configuration", server = noToken))
        refused(
            "token endpoint must be an HTTPS URL",
            discovery(
                serverAt = "$issuer/.well-known/openid-configuration",
                server = metadata().replace("\"token_endpoint\":\"https", "\"token_endpoint\":\"http"),
            ),
        )
        val huge = """{"resource":"$endpoint","padding":"${"x".repeat(70_000)}"}"""
        refused("exceeds", discovery(prm = huge, challenge = atPrm))
    }

    @Test
    fun networkFailuresAndSlowAnswersAreUnreachable() = realTime {
        val broken = oauth { throw IOException("synthetic connection reset") }
        val error = failure { broken.discover(endpoint) }
        assertEquals("mcp_oauth_unreachable", error.type)
        assertFalse(error.message!!.contains("synthetic"), "The cause is never shown")
        val slow = oauth(timeout = 50.milliseconds) {
            delay(5.seconds)
            respond("", HttpStatusCode.Unauthorized)
        }
        assertTrue(failure { slow.discover(endpoint) }.message!!.contains("did not answer in time"))
    }

    private fun server(
        registration: String? = "https://auth.example.com/register", methods: List<String> = emptyList(),
    ) =
        McpAuthorizationServer(
            "https://auth.example.com", "https://auth.example.com/authorize", "https://auth.example.com/token",
            registration, null, emptyList(), listOf("S256"), methods, false, false,
        )

    @Test
    fun dynamicRegistrationDeclaresAWebClient() = realTime {
        var answer = """{"client_id":"synthetic-client"}"""
        var status = HttpStatusCode.Created
        val oauth = oauth { json(answer, status) }
        val public = oauth.register(server(), "https://ostrom.example.com/callback", "Ostrom")
        assertEquals("synthetic-client", public.clientId)
        assertNull(public.secret)
        assertEquals(McpClientAuth.NONE, public.auth)
        assertEquals(McpClientRegistration.DYNAMIC, public.registration)
        val sent = Json.parseToJsonElement((requests.last().body as TextContent).text).jsonObject
        assertEquals("web", sent["application_type"]!!.jsonPrimitive.content)
        assertEquals("none", sent["token_endpoint_auth_method"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("https://ostrom.example.com/callback"),
            sent["redirect_uris"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        status = HttpStatusCode.OK
        answer = """{"client_id":"c","client_secret":"s","token_endpoint_auth_method":"client_secret_post"}"""
        val post = oauth.register(server(methods = listOf("client_secret_basic")), "https://o.example.com/cb", "Ostrom")
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, post.auth)
        assertEquals("s", post.secret)
        val asked = Json.parseToJsonElement((requests.last().body as TextContent).text).jsonObject
        assertEquals("client_secret_basic", asked["token_endpoint_auth_method"]!!.jsonPrimitive.content)
        answer = """{"client_id":"c","client_secret":"s","token_endpoint_auth_method":"none"}"""
        assertEquals(
            McpClientAuth.CLIENT_SECRET_BASIC,
            oauth.register(server(methods = listOf("client_secret_basic")), "https://o.example.com/cb", "Ostrom").auth,
        )
        answer = """{"client_id":"c","client_secret":"","token_endpoint_auth_method":"none"}"""
        assertEquals(
            McpClientAuth.NONE, oauth.register(server(methods = listOf("none")), "https://o.example.com/cb", "O").auth,
        )
        answer = """{"client_id":"c","client_secret":"s"}"""
        assertEquals(McpClientAuth.CLIENT_SECRET_BASIC, oauth.register(server(), "https://o.example.com/cb", "O").auth)
        val jwtOnly = server(methods = listOf("private_key_jwt"))
        assertEquals(McpClientAuth.CLIENT_SECRET_BASIC, oauth.register(jwtOnly, "https://o.example.com/cb", "O").auth)
        val postOnly = server(methods = listOf("client_secret_post"))
        assertEquals(McpClientAuth.CLIENT_SECRET_POST, oauth.register(postOnly, "https://o.example.com/cb", "O").auth)

        answer = """{"client_secret":"s"}"""
        assertEquals(
            "mcp_oauth_registration", failure { oauth.register(server(), "https://o.example.com/cb", "O") }.type,
        )
        answer = """{"client_id":""}"""
        assertEquals(
            "mcp_oauth_registration", failure { oauth.register(server(), "https://o.example.com/cb", "O") }.type,
        )
        status = HttpStatusCode.BadRequest
        val refused = failure { oauth.register(server(), "https://o.example.com/cb", "O") }
        assertEquals("mcp_oauth_registration", refused.type)
        assertTrue(refused.message!!.contains("HTTP 400"))
        val none = failure { oauth.register(server(registration = null), "https://o.example.com/cb", "O") }
        assertEquals("mcp_oauth_client_required", none.type)
    }

    private fun form(request: HttpRequestData) = (request.body as FormDataContent).formData

    @Test
    fun tokenRequestsAuthenticateTheClientAndKeepOnlyTheErrorCode() = realTime {
        var answer = """{"access_token":"synthetic-access","token_type":"bearer","expires_in":60,""" +
            """"refresh_token":"synthetic-refresh","scope":"a b"}"""
        var status = HttpStatusCode.OK
        val oauth = oauth { json(answer, status) }
        val token = "https://auth.example.com/token"
        val confidential =
            McpOAuthClient("client id", "secret:value", McpClientAuth.CLIENT_SECRET_BASIC, McpClientRegistration.PRESET)
        val parameters = mapOf("grant_type" to "client_credentials", "resource" to endpoint)
        val issued = assertIs<McpTokenResult.Issued>(oauth.token(token, confidential, parameters))
        assertEquals("synthetic-access", issued.tokens.accessToken)
        assertEquals("synthetic-refresh", issued.tokens.refreshToken)
        assertEquals("a b", issued.tokens.scope)
        assertEquals(now + 60.seconds, issued.tokens.expiresAt)
        assertEquals(
            "Basic " + Base64.encode("client%20id:secret%3Avalue".encodeToByteArray()),
            requests.last().headers[HttpHeaders.Authorization],
            "RFC 6749 2.3.1 form-encodes both parts",
        )
        assertNull(form(requests.last())["client_secret"])
        assertEquals(endpoint, form(requests.last())["resource"])

        answer = """{"access_token":"a","expires_in":"${Long.MAX_VALUE}","refresh_token":""}"""
        val public = McpOAuthClient("public", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
        val long = assertIs<McpTokenResult.Issued>(oauth.token(token, public, mapOf("grant_type" to "refresh_token")))
        assertEquals(now + (365L * 24 * 3600).seconds, long.tokens.expiresAt, "Lifetimes are capped at a year")
        assertNull(long.tokens.refreshToken)
        assertNull(requests.last().headers[HttpHeaders.Authorization])
        assertEquals("public", form(requests.last())["client_id"])

        answer = """{"access_token":"a","expires_in":0}"""
        val post = McpOAuthClient("c", "s", McpClientAuth.CLIENT_SECRET_POST, McpClientRegistration.PRESET)
        assertNull(assertIs<McpTokenResult.Issued>(oauth.token(token, post, emptyMap())).tokens.expiresAt)
        assertEquals("s", form(requests.last())["client_secret"])
        assertEquals("c", form(requests.last())["client_id"])
        answer = """{"access_token":"a","expires_in":"soon"}"""
        val secretNone = McpOAuthClient("c", "s", McpClientAuth.NONE, McpClientRegistration.PRESET)
        assertNull(assertIs<McpTokenResult.Issued>(oauth.token(token, secretNone, emptyMap())).tokens.expiresAt)
        assertNull(form(requests.last())["client_secret"])

        answer = """{"error":"invalid_grant","error_description":"synthetic description"}"""
        status = HttpStatusCode.BadRequest
        assertEquals(
            "invalid_grant", assertIs<McpTokenResult.Rejected>(oauth.token(token, confidential, emptyMap())).error,
        )
        answer = """{"error":"not a code!"}"""
        status = HttpStatusCode.Unauthorized
        assertEquals("error", assertIs<McpTokenResult.Rejected>(oauth.token(token, confidential, emptyMap())).error)
        answer = "<html>"
        assertEquals(
            "invalid_request", assertIs<McpTokenResult.Rejected>(oauth.token(token, confidential, emptyMap())).error,
        )
        answer = "{}"
        assertEquals(
            "invalid_request", assertIs<McpTokenResult.Rejected>(oauth.token(token, confidential, emptyMap())).error,
        )

        status = HttpStatusCode.InternalServerError
        assertEquals("mcp_oauth_unreachable", failure { oauth.token(token, confidential, emptyMap()) }.type)
        status = HttpStatusCode.OK
        answer = """{"access_token":"synthetic-access","token_type":"mac"}"""
        val mac = failure { oauth.token(token, confidential, emptyMap()) }
        assertEquals("mcp_oauth_token", mac.type, "Only bearer tokens can be sent")
        answer = """{"token_type":"Bearer"}"""
        assertEquals("mcp_oauth_token", failure { oauth.token(token, confidential, emptyMap()) }.type)
        answer = """{"access_token":"${"a".repeat(16_385)}"}"""
        assertEquals("mcp_oauth_token", failure { oauth.token(token, confidential, emptyMap()) }.type)
        assertEquals(
            "mcp_oauth_discovery",
            failure { oauth.token("http://auth.example.com/token", confidential, emptyMap()) }.type,
        )
    }

    @Test
    fun revocationIsBestEffort() = realTime {
        var fail = false
        val oauth = oauth {
            if (fail) throw IOException("synthetic")
            respond("", HttpStatusCode.OK)
        }
        val client = McpOAuthClient("c", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
        oauth.revoke("https://auth.example.com/revoke", client, "synthetic-refresh", "refresh_token")
        assertEquals("synthetic-refresh", form(requests.last())["token"])
        assertEquals("refresh_token", form(requests.last())["token_type_hint"])
        fail = true
        oauth.revoke("https://auth.example.com/revoke", client, "t", "access_token")
        val count = requests.size
        oauth.revoke("http://auth.example.com/revoke", client, "t", "access_token")
        assertEquals(count, requests.size, "An insecure endpoint is never called")
    }

    @Test
    fun bearerChallengesToleratePunctuationAtEveryPlace() {
        fun parsed(header: String) = BearerChallenges.parse(401, listOf(header))
        assertEquals(McpBearerChallenge(401, "a", null, null), parsed("\tBearer error=a"))
        assertEquals(McpBearerChallenge(401, null, null, null), parsed("Bearer,"))
        assertEquals(McpBearerChallenge(401, null, null, null), parsed("Bearer =x"))
        assertEquals(McpBearerChallenge(401, "", null, null), parsed("Bearer error="))
        assertEquals(McpBearerChallenge(401, null, null, null), parsed("Bearer abc=="))
        assertEquals(McpBearerChallenge(401, "a\\", null, null), parsed("Bearer error=\"a\\"))
        assertEquals(McpBearerChallenge(401, "b", "a", null), parsed("Bearer scope=a,error=b"))
        assertEquals(McpBearerChallenge(401, "c", null, null), parsed("Bearer error=c"))
        assertEquals(McpBearerChallenge(401, "d", null, null), parsed("Bearer error=d , scope"))
    }

    @Test
    fun discoveryAtTheOriginRootAndUnreachableWellKnownDocuments() = realTime {
        val root = "https://mcp.example.com"
        val rootPrm = "$root/.well-known/oauth-protected-resource"
        val found = discovery(
            challenge = null,
            prmAt = rootPrm,
            prm = """{"resource":"$root/","authorization_servers":[{}, "$issuer"],"scopes_supported":{}}""",
        ).discover(root)
        assertEquals("$root/", found.resource)
        assertEquals(emptyList(), found.scopesSupported)
        assertEquals(rootPrm, requests[1].url.toString(), "No path: the root document only")

        val broken = oauth { request ->
            if (request.url.toString() != endpoint) throw IOException("synthetic")
            respond("", HttpStatusCode.Unauthorized)
        }
        assertEquals("mcp_oauth_unreachable", failure { broken.discover(endpoint) }.type, "Unreachable is not absent")
        val noResource = discovery(prm = """{"resource":{},"authorization_servers":["$issuer"]}""")
        assertTrue(failure { noResource.discover(endpoint) }.message!!.contains("names no resource"))
    }

    @Test
    fun registrationAndTokenAnswersOutOfBoundsAreRefused() = realTime {
        var answer = """{"client_id":"${"c".repeat(2049)}"}"""
        val oauth = oauth { json(answer) }
        assertEquals(
            "mcp_oauth_registration", failure { oauth.register(server(), "https://o.example.com/cb", "O") }.type,
        )
        val token = "https://auth.example.com/token"
        val public = McpOAuthClient("public", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC)
        answer = """{"access_token":""}"""
        assertEquals("mcp_oauth_token", failure { oauth.token(token, public, emptyMap()) }.type)
        answer = """{"access_token":"a","expires_in":{},"refresh_token":"${"r".repeat(16_385)}"}"""
        val odd = assertIs<McpTokenResult.Issued>(oauth.token(token, public, emptyMap())).tokens
        assertNull(odd.expiresAt)
        assertNull(odd.refreshToken, "An overlong refresh token is not kept")
        answer = """{"access_token":"a"}"""
        val bare = assertIs<McpTokenResult.Issued>(oauth.token(token, public, emptyMap())).tokens
        assertNull(bare.expiresAt)
        assertNull(bare.scope)
    }
}

