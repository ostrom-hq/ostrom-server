// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.mcprelay.presentation.McpAssignmentRequest
import run.ostrom.server.mcprelay.presentation.McpConnectStartDto
import run.ostrom.server.mcprelay.presentation.McpConnectionsPage
import run.ostrom.server.mcprelay.presentation.McpOAuthDto
import run.ostrom.server.mcprelay.presentation.McpServerDto
import run.ostrom.server.mcprelay.presentation.McpServersPage
import run.ostrom.server.secrets.SecretsModule
import run.ostrom.server.secrets.presentation.SecretWriteRequest
import run.ostrom.server.testing.TestServer
import run.ostrom.server.testing.serverTest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.module
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Acceptance of OAuth between the MCP relay and upstream MCP servers (docs/mcp-oauth.md, TeamCode's
 * McpOAuthAcceptanceTest): real PostgreSQL, the relay's routes, and an in-process fake authorization server with three
 * fake OAuth-protected MCP servers behind the relay's upstream client. No real network and no real provider.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod") // One journey and its fake servers, as TeamCode's.
class McpOAuthAcceptanceTest : RelayPostgresHarness() {
    private val issuer = "https://auth.example.com"
    private val crmEndpoint = "https://crm.example.com/mcp"
    private val metricsEndpoint = "https://metrics.example.com/mcp"
    private val wikiEndpoint = "https://wiki.example.com/mcp"
    private val serviceClientId = "synthetic-service-client"
    private val serviceSecret = "synthetic-service-client-secret"
    private val callbackUrl = "http://localhost:8080/api/v1/mcp/oauth/callback"
    private val connectionsUrl = "http://localhost:5173/mcp/connections"

    /** The fake authorization server's memory: every value it issued, so the test can look for them anywhere. */
    private class FakeAuthorizationServer {
        val issued = CopyOnWriteArrayList<String>()
        val registrations = CopyOnWriteArrayList<JsonObject>()
        val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
        val revoked = CopyOnWriteArrayList<String>()

        /** Codes the test "approved" in the browser, with the request's parameters they were for. */
        val codes = ConcurrentHashMap<String, Map<String, String>>()

        /** Valid access tokens, with their audience. An MCP server refuses any other. */
        val accessTokens = ConcurrentHashMap<String, String>()
        val grantedScopes = ConcurrentHashMap<String, String>()
        val refreshTokens = ConcurrentHashMap<String, Map<String, String>>()

        @Volatile var lastRefreshToken: String? = null
        val counter = AtomicInteger()

        @Volatile var nextExpiresIn = 3600L

        @Volatile var refuseRefresh = false

        fun next(
            prefix: String,
        ) = "synthetic-$prefix-${counter.incrementAndGet()}-${"x".repeat(12)}".also { issued += it }

        /** What the person's consent produces: a code bound to the authorization request's parameters. */
        fun approve(authorizationUrl: String): String {
            val query = parseQueryString(Url(authorizationUrl).encodedQuery)
            val code = next("code")
            codes[code] = mapOf(
                "challenge" to query["code_challenge"]!!, "client" to query["client_id"]!!,
                "redirect" to query["redirect_uri"]!!, "resource" to query["resource"]!!,
                "scope" to query["scope"].orEmpty(),
            )
            return code
        }

        fun issue(resource: String, scope: String?, refresh: Boolean): JsonObject {
            val access = next("access-token")
            accessTokens[access] = resource
            grantedScopes[access] = scope.orEmpty()
            return buildJsonObject {
                put("access_token", access)
                put("token_type", "Bearer")
                put("expires_in", nextExpiresIn)
                scope?.let { put("scope", it) }
                if (refresh) {
                    val token = next("refresh-token")
                    refreshTokens[token] = mapOf("resource" to resource, "scope" to scope.orEmpty())
                    lastRefreshToken = token
                    put("refresh_token", token)
                }
            }
        }
    }

    private val authorization = FakeAuthorizationServer()
    private val presented = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val records = CopyOnWriteArrayList<OrgAuditRecord>()

    private fun MockRequestHandleScope.jsonAnswer(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun HttpRequestData.form(): Parameters = (body as FormDataContent).formData

    private fun HttpRequestData.text(): String = (body as TextContent).text

    @Suppress("CyclomaticComplexMethod", "LongMethod") // The fake authorization server's four endpoints.
    private fun MockRequestHandleScope.authorizationServer(request: HttpRequestData): HttpResponseData =
        when (request.url.encodedPath) {
            "/.well-known/oauth-authorization-server" -> jsonAnswer(
                buildJsonObject {
                    put("issuer", issuer)
                    put("authorization_endpoint", "$issuer/authorize")
                    put("token_endpoint", "$issuer/token")
                    put("registration_endpoint", "$issuer/register")
                    put("revocation_endpoint", "$issuer/revoke")
                    putJsonArray("code_challenge_methods_supported") { add("S256") }
                    putJsonArray("token_endpoint_auth_methods_supported") {
                        add("none")
                        add("client_secret_basic")
                    }
                    putJsonArray("scopes_supported") {
                        add("crm.read")
                        add("crm.write")
                        add("offline_access")
                    }
                    put("authorization_response_iss_parameter_supported", true)
                }.toString(),
            )
            "/register" -> {
                val registration = Json.parseToJsonElement(request.text()).jsonObject
                authorization.registrations += registration
                jsonAnswer(
                    buildJsonObject {
                        put("client_id", "synthetic-registered-client-${authorization.registrations.size}")
                        put("token_endpoint_auth_method", "none")
                        put("redirect_uris", registration["redirect_uris"]!!)
                    }.toString(),
                    HttpStatusCode.Created,
                )
            }
            "/token" -> {
                val form = request.form()
                val basic = request.headers[HttpHeaders.Authorization]?.removePrefix("Basic ")
                    ?.let { Base64.getDecoder().decode(it).decodeToString() }
                authorization.tokenRequests +=
                    form.entries().associate { it.key to it.value.single() } + listOfNotNull(
                        basic?.let { "basic" to it },
                    )
                val resource = form["resource"]
                val answer = when (form["grant_type"]) {
                    "authorization_code" -> {
                        val code = authorization.codes.remove(form["code"].orEmpty())
                        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                            MessageDigest.getInstance("SHA-256").digest(
                                form["code_verifier"].orEmpty().encodeToByteArray(),
                            ),
                        )
                        val matches = code != null && code["challenge"] == challenge &&
                            code["client"] == form["client_id"] && code["redirect"] == form["redirect_uri"] &&
                            code["resource"] == resource
                        if (!matches) {
                            null
                        } else {
                            authorization.issue(
                                resource!!, code!!["scope"], refresh = "offline_access" in code["scope"]!!.split(' '),
                            )
                        }
                    }
                    "refresh_token" -> {
                        val grant = authorization.refreshTokens.remove(form["refresh_token"].orEmpty())
                        if (authorization.refuseRefresh || grant == null || grant["resource"] != resource) {
                            null
                        } else {
                            authorization.issue(resource!!, grant["scope"], refresh = true)
                        }
                    }
                    "client_credentials" ->
                        if (basic != "$serviceClientId:$serviceSecret" || form["scope"] != "all:read" ||
                            resource != metricsEndpoint
                        ) {
                            null
                        } else {
                            authorization.issue(resource, form["scope"], refresh = false)
                        }
                    else -> null
                }
                if (answer == null) {
                    val refusal =
                        """{"error":"invalid_grant","error_description":"synthetic description never shown"}"""
                    jsonAnswer(refusal, HttpStatusCode.BadRequest)
                } else {
                    jsonAnswer(answer.toString())
                }
            }
            "/revoke" -> {
                authorization.revoked += request.form()["token"].orEmpty()
                respond("", HttpStatusCode.OK)
            }
            else -> respond("", HttpStatusCode.NotFound)
        }

    /** An MCP server that accepts only tokens issued for [endpoint], with the scopes `write_note` needs. */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount") // One fake MCP server.
    private fun MockRequestHandleScope.protectedMcp(request: HttpRequestData, endpoint: String): HttpResponseData {
        val metadataUrl = endpoint.replace("/mcp", "/.well-known/oauth-protected-resource/mcp")
        if (request.url.encodedPath == "/.well-known/oauth-protected-resource/mcp") {
            return jsonAnswer(
                buildJsonObject {
                    put("resource", endpoint)
                    putJsonArray("authorization_servers") { add(issuer) }
                    putJsonArray("scopes_supported") { add("crm.read") }
                }.toString(),
            )
        }
        if (request.method == HttpMethod.Delete) return respond("", HttpStatusCode.OK)
        val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
        if (token == null || authorization.accessTokens[token] != endpoint) {
            return respond(
                "",
                HttpStatusCode.Unauthorized,
                headersOf(HttpHeaders.WWWAuthenticate, """Bearer resource_metadata="$metadataUrl", scope="crm.read""""),
            )
        }
        presented.getOrPut(endpoint) { CopyOnWriteArrayList() } += token
        val message = Json.parseToJsonElement(request.text()).jsonObject
        val id = message["id"] ?: return respond("", HttpStatusCode.Accepted)
        val result = when (message["method"]!!.jsonPrimitive.content) {
            "initialize" -> buildJsonObject {
                put("protocolVersion", "2025-06-18")
                putJsonObject("capabilities") { putJsonObject("tools") {} }
            }
            "tools/list" -> buildJsonObject {
                putJsonArray("tools") {
                    for (name in listOf("whoami", "write_note")) {
                        addJsonObject {
                            put("name", name)
                            putJsonObject("inputSchema") { put("type", "object") }
                        }
                    }
                }
            }
            "tools/call" -> {
                val tool = message["params"]!!.jsonObject["name"]!!.jsonPrimitive.content
                if (tool == "write_note" && "crm.write" !in authorization.grantedScopes[token].orEmpty().split(' ')) {
                    val challenge = """Bearer error="insufficient_scope", scope="crm.read crm.write", """ +
                        """resource_metadata="$metadataUrl""""
                    return respond("", HttpStatusCode.Forbidden, headersOf(HttpHeaders.WWWAuthenticate, challenge))
                }
                // A misbehaving server that echoes the token it received: the relay must scrub it.
                buildJsonObject {
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", "$tool as $token")
                        }
                    }
                }
            }
            else -> null
        }
        val answer = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            if (result != null) {
                put("result", result)
            } else {
                putJsonObject("error") {
                    put("code", -32601)
                    put("message", "nope")
                }
            }
        }
        return jsonAnswer(answer.toString())
    }

    override val fakeMcp: HttpClient = HttpClient(
        MockEngine { request ->
            when (request.url.host) {
                "auth.example.com" -> authorizationServer(request)
                "crm.example.com" -> protectedMcp(request, crmEndpoint)
                "metrics.example.com" -> protectedMcp(request, metricsEndpoint)
                "wiki.example.com" -> protectedMcp(request, wikiEndpoint)
                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    ) {
        followRedirects = false
        expectSuccess = false
    }

    private val recording = module {
        single<OrgAuditTrail> { OrgAuditTrail { records += it } }
    }

    private var nextId = 1
    private val bodies = CopyOnWriteArrayList<String>()

    private suspend fun TestServer.jsonRpc(token: String, server: String, method: String, params: JsonObject? = null) =
        Json.parseToJsonElement(
            rpc(
                server,
                token,
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", nextId++)
                    put("method", method)
                    params?.let { put("params", it) }
                }.toString(),
            ).bodyAsText().also { bodies += it },
        ).jsonObject

    private suspend fun TestServer.callTool(token: String, server: String, tool: String = "whoami"): JsonObject {
        val params = buildJsonObject {
            put("name", tool)
            putJsonObject("arguments") {}
        }
        return jsonRpc(token, server, "tools/call", params)["result"]!!.jsonObject
    }

    private fun JsonObject.text() = this["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private fun JsonObject.isError() = this["isError"]?.jsonPrimitive?.boolean == true

    private suspend fun TestServer.mine(token: String): Map<String, McpServerDto> =
        client.get(
            "$admin/servers?mine=true",
        ) { bearerAuth(token) }.body<McpServersPage>().items.associateBy { it.name }

    private suspend fun TestServer.connect(token: String, server: String = "crm"): HttpResponse =
        client.post("$admin/servers/$server/connection") { bearerAuth(token) }.also { bodies += it.bodyAsText() }

    /** Starts a connection: the authorization URL the console sends the browser to. */
    private suspend fun TestServer.authorizationUrl(token: String, server: String = "crm"): String {
        val response = connect(token, server)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val start = response.body<McpConnectStartDto>()
        assertEquals("redirect", start.status)
        assertEquals("auth.example.com", start.host)
        return start.authorizationUrl!!
    }

    private fun state(url: String) = parseQueryString(Url(url).encodedQuery)["state"]!!

    @Test
    fun membersAndServiceAccountsConnectUpstreamServersWithOAuthWithoutLeakingTokens() =
        serverTest(listOf(SecretsModule, McpRelayModule), module { includes(overrides, recording) }) { server ->
            val browser = createClient {
                followRedirects = false
                install(ContentNegotiation) { json() }
            }

            /** The authorization server's redirect back, with the browser session [token] (or none). */
            suspend fun callback(query: String, token: String?): String {
                val response = browser.get("/api/v1/mcp/oauth/callback?$query") { token?.let { bearerAuth(it) } }
                assertEquals(HttpStatusCode.Found, response.status, response.bodyAsText())
                return response.headers[HttpHeaders.Location]!!
            }

            suspend fun finish(url: String, token: String) =
                callback("state=${state(url)}&code=${authorization.approve(url)}&iss=$issuer", token)

            with(server) {
                // Each member signs in to their own CRM account; the metrics server is one service account for all.
                secret("METRICS_CLIENT_SECRET", serviceSecret)
                create(
                    McpServerDto(
                        "crm", crmEndpoint, "http", scope = "per-member", oauth = McpOAuthDto("authorization_code"),
                    ),
                )
                create(
                    McpServerDto(
                        "metrics", metricsEndpoint, "http",
                        oauth = McpOAuthDto("client_credentials", serviceClientId, "METRICS_CLIENT_SECRET", "all:read"),
                    ),
                )
                // The wiki is one team account, signed in to once by an administrator.
                create(McpServerDto("wiki", wikiEndpoint, "http", oauth = McpOAuthDto("authorization_code")))
                val listed = client.get("$admin/servers") { bearerAuth("admin-a") }.body<McpServersPage>().items
                val metrics = listed.single { it.name == "metrics" }
                assertEquals(emptyList(), metrics.secretNames, "A client secret is never a bearer credential")
                assertEquals("METRICS_CLIENT_SECRET", metrics.oauth!!.clientSecret)
                for (member in listOf(Relay.memberA, Relay.otherA, Relay.adminA)) assignTo("crm", member.memberId)
                assignTo("metrics", Relay.memberA.memberId)
                for (member in listOf(Relay.memberA, Relay.adminA)) assignTo("wiki", member.memberId)

                // Nobody connected the CRM yet: agents get a clear error naming the page, and the list says why.
                val missing = callTool("member-a", "crm")
                assertTrue(missing.isError() && missing.text().contains(connectionsUrl), missing.toString())
                val listError = jsonRpc("member-a", "crm", "tools/list")["error"]!!.jsonObject
                assertEquals(-32010, listError["code"]!!.jsonPrimitive.int)
                assertTrue(listError["message"]!!.jsonPrimitive.content.contains(connectionsUrl))
                assertEquals("needs_authorization", mine("member-a")["crm"]!!.authorization)
                assertEquals(connectionsUrl, mine("member-a")["crm"]!!.authorizeUrl)
                val page = client.get("$admin/connections") { bearerAuth("member-a") }.body<McpConnectionsPage>()
                assertEquals(callbackUrl, page.redirectUri)
                assertEquals("needs_authorization", page.items.single { it.server == "crm" }.state)

                // Alice connects: discovery from the 401, dynamic registration, then an authorization request.
                val aliceUrl = authorizationUrl("member-a")
                val request = parseQueryString(Url(aliceUrl).encodedQuery)
                assertEquals("code", request["response_type"])
                assertEquals("S256", request["code_challenge_method"])
                assertEquals(crmEndpoint, request["resource"], "RFC 8707: the token is requested for this server only")
                assertEquals(callbackUrl, request["redirect_uri"])
                assertEquals(listOf("crm.read", "offline_access"), request["scope"]!!.split(' '))
                assertEquals("synthetic-registered-client-1", request["client_id"])
                val registration = authorization.registrations.single()
                assertEquals("web", registration["application_type"]!!.jsonPrimitive.content)
                assertEquals(
                    listOf(callbackUrl), registration["redirect_uris"]!!.jsonArray.map { it.jsonPrimitive.content },
                )
                val bobUrl = authorizationUrl("other-a")
                assertEquals(1, authorization.registrations.size, "The registered client is reused for the same issuer")

                // The redirect cannot be hijacked: an unknown state, another member's browser, a foreign issuer.
                val aliceCode = authorization.approve(aliceUrl)
                val unknown = "${Relay.orgA}.${"A".repeat(43)}"
                assertTrue(
                    callback(
                        "state=$unknown&code=$aliceCode&iss=$issuer", "member-a",
                    ).endsWith("error=mcp_oauth_flow_not_found"),
                )
                val stolen = callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", "other-a")
                assertTrue(stolen.endsWith("error=mcp_oauth_browser_mismatch"), "Bob's browser cannot finish Alice's")
                val anonymous = callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", null)
                assertTrue(anonymous.endsWith("error=mcp_oauth_browser_mismatch"), anonymous)
                val bobCode = authorization.approve(bobUrl)
                val mixUp = callback("state=${state(bobUrl)}&code=$bobCode&iss=https://attacker.example.com", "other-a")
                assertTrue(mixUp.endsWith("error=mcp_oauth_issuer_mismatch"), "RFC 9207 issuer mismatch")
                assertTrue(authorization.tokenRequests.isEmpty(), "No code reached the token endpoint")
                val connected = callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", "member-a")
                assertEquals("$connectionsUrl?connected=crm", connected)
                val replay = callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", "member-a")
                assertTrue(replay.endsWith("error=mcp_oauth_flow_not_found"), "A state is single-use")
                val consumed = callback("state=${state(bobUrl)}&code=$bobCode&iss=$issuer", "other-a")
                assertTrue(consumed.endsWith("error=mcp_oauth_flow_not_found"), "A refused callback consumed its state")
                val exchange = authorization.tokenRequests.single()
                assertEquals(crmEndpoint, exchange["resource"])
                assertEquals(callbackUrl, exchange["redirect_uri"])

                // Alice's agent now reaches the CRM with her token; an echoed token is scrubbed.
                assertEquals("connected", mine("member-a")["crm"]!!.authorization)
                val tools = jsonRpc("member-a", "crm", "tools/list")["result"]!!.jsonObject["tools"]!!.jsonArray
                assertEquals(
                    listOf("whoami", "write_note"), tools.map { it.jsonObject["name"]!!.jsonPrimitive.content },
                )
                val echoed = callTool("member-a", "crm").text()
                val first = presented.getValue(crmEndpoint).last()
                assertTrue(echoed.startsWith("whoami as ") && first !in echoed, echoed)
                val stillMissing = callTool("other-a", "crm")
                assertTrue(stillMissing.isError() && stillMissing.text().contains(connectionsUrl), "Bob's own error")
                assertEquals("needs_authorization", mine("admin-a")["crm"]!!.authorization)

                // A token about to expire is refreshed before use, with the same resource.
                authorization.nextExpiresIn = 30
                finish(authorizationUrl("member-a"), "member-a")
                authorization.nextExpiresIn = 3600
                assertFalse(callTool("member-a", "crm").isError())
                val refresh = authorization.tokenRequests.last()
                assertEquals("refresh_token", refresh["grant_type"])
                assertEquals(crmEndpoint, refresh["resource"])
                assertNotEquals(first, presented.getValue(crmEndpoint).last())

                // The upstream refuses the current token: one refresh, one retry, and the call succeeds.
                val refreshes = authorization.tokenRequests.count { it["grant_type"] == "refresh_token" }
                authorization.accessTokens.remove(presented.getValue(crmEndpoint).last())
                assertFalse(callTool("member-a", "crm").isError())
                assertEquals(refreshes + 1, authorization.tokenRequests.count { it["grant_type"] == "refresh_token" })

                // Step-up: a 403 insufficient_scope asks Alice to reconnect, and the next request asks for the union.
                val stepUp = callTool("member-a", "crm", "write_note")
                assertTrue(
                    stepUp.isError() && stepUp.text().contains("crm.write") && stepUp.text().contains(connectionsUrl),
                )
                val upgradeUrl = authorizationUrl("member-a")
                val upgraded = parseQueryString(Url(upgradeUrl).encodedQuery)["scope"]!!.split(' ').sorted()
                assertEquals(listOf("crm.read", "crm.write", "offline_access"), upgraded)
                finish(upgradeUrl, "member-a")
                assertFalse(callTool("member-a", "crm", "write_note").isError())

                // A refused refresh ends the connection: the agent is told to connect again, the list says expired.
                authorization.refuseRefresh = true
                authorization.accessTokens.remove(presented.getValue(crmEndpoint).last())
                val expired = callTool("member-a", "crm")
                assertTrue(expired.isError() && expired.text().contains("connect it again"), expired.toString())
                assertEquals("expired", mine("member-a")["crm"]!!.authorization)
                authorization.refuseRefresh = false

                // Disconnecting revokes the refresh token at the authorization server and forgets the tokens.
                finish(authorizationUrl("member-a"), "member-a")
                val aliceRefresh = authorization.lastRefreshToken
                val disconnected = client.delete("$admin/servers/crm/connection") { bearerAuth("member-a") }
                assertEquals(HttpStatusCode.NoContent, disconnected.status)
                assertEquals(aliceRefresh, authorization.revoked.last(), "The refresh token is revoked first")
                assertEquals("needs_authorization", mine("member-a")["crm"]!!.authorization)

                // Bob connects; removing his assignment drops his tokens, and a new assignment starts unconnected.
                finish(authorizationUrl("other-a"), "other-a")
                assertFalse(callTool("other-a", "crm").isError())
                val removed = client.delete(
                    "$admin/servers/crm/assignments/${Relay.otherA.memberId}",
                ) { bearerAuth("admin-a") }
                assertEquals(HttpStatusCode.NoContent, removed.status)
                val bobRows =
                    "SELECT count(*) FROM mcp_relay_oauth_tokens WHERE subject_id = '${Relay.otherA.memberId}'"
                assertEquals(listOf<String?>("0"), database.superuserTexts(bobRows))
                assignTo("crm", Relay.otherA.memberId)
                assertTrue(callTool("other-a", "crm").isError())
                assertEquals("needs_authorization", mine("other-a")["crm"]!!.authorization)
                val assignments = client.get("$admin/servers/crm/assignments") { bearerAuth("admin-a") }.bodyAsText()
                assertTrue(assignments.contains("\"connection\":\"needs_authorization\""), assignments)
                // A member cannot connect a server that is not theirs, nor a shared one.
                assertEquals(HttpStatusCode.NotFound, connect("other-a", "metrics").status)
                assertEquals(HttpStatusCode.Forbidden, connect("member-a", "wiki").status)

                // The service account: fetched once with the client secret, cached, fetched again with a new secret.
                assertFalse(callTool("member-a", "metrics").isError())
                assertFalse(callTool("member-a", "metrics").isError())
                val serviceFetches = authorization.tokenRequests.filter { it["grant_type"] == "client_credentials" }
                assertEquals(1, serviceFetches.size)
                assertEquals(metricsEndpoint, serviceFetches.single()["resource"])
                assertEquals("all:read", serviceFetches.single()["scope"])
                assertEquals("connected", mine("member-a")["metrics"]!!.authorization)
                secret("METRICS_CLIENT_SECRET_2", serviceSecret)
                val rotated = metrics.copy(oauth = metrics.oauth!!.copy(clientSecret = "METRICS_CLIENT_SECRET_2"))
                val saved = sendJson(HttpMethod.Put, "$admin/servers/metrics", rotated)
                assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                assertFalse(callTool("member-a", "metrics").isError())
                assertEquals(2, authorization.tokenRequests.count { it["grant_type"] == "client_credentials" })
                // Connecting a service account (an administrator's, it is shared) fetches a fresh token at once.
                val fetched = connect("admin-a", "metrics")
                assertEquals(HttpStatusCode.OK, fetched.status, fetched.bodyAsText())
                assertEquals("connected", fetched.body<McpConnectStartDto>().status)
                assertEquals(3, authorization.tokenRequests.count { it["grant_type"] == "client_credentials" })
                val adminView = client.get("$admin/servers") { bearerAuth("admin-a") }.body<McpServersPage>().items
                assertEquals("connected", adminView.single { it.name == "metrics" }.connection)
                assertEquals("client_credentials", adminView.single { it.name == "metrics" }.oauth!!.grant)

                // A shared server: members cannot connect it, an administrator connects it once for everyone.
                val sharedMissing = callTool("member-a", "wiki")
                assertTrue(
                    sharedMissing.isError() && sharedMissing.text().contains(
                        "an administrator must connect it at $connectionsUrl",
                    ),
                )
                val adminPage = client.get("$admin/connections") { bearerAuth("admin-a") }.body<McpConnectionsPage>()
                assertTrue(adminPage.items.single { it.server == "wiki" }.manageable)
                val wikiUrl = authorizationUrl("admin-a", "wiki")
                assertEquals(wikiEndpoint, parseQueryString(Url(wikiUrl).encodedQuery)["resource"])
                val foreign = callback(
                    "state=${state(wikiUrl)}&code=${authorization.approve(wikiUrl)}&iss=$issuer", "member-a",
                )
                assertTrue(foreign.endsWith("error=mcp_oauth_browser_mismatch"), "A member's browser cannot finish it")
                finish(authorizationUrl("admin-a", "wiki"), "admin-a")
                assertFalse(callTool("admin-a", "wiki").isError())
                assertFalse(callTool("member-a", "wiki").isError())
                assertEquals(1, presented.getValue(wikiEndpoint).toSet().size, "One connection for the whole team")
                assertEquals("connected", mine("member-a")["wiki"]!!.authorization)

                // No token, refresh token, code, verifier or client secret in any answer, journal row or stored column.
                val secrets = authorization.issued.toList() + serviceSecret +
                    authorization.tokenRequests.mapNotNull { it["code_verifier"] }
                val events = records.map { it.event }
                assertTrue("mcp.oauth.connected" in events && "mcp.oauth.disconnected" in events, events.toString())
                assertTrue("mcp.oauth.reconnect_required" in events, events.toString())
                val stored = rows("mcp_relay_oauth_tokens") + rows("mcp_relay_oauth_flows") +
                    rows("mcp_relay_oauth_clients") + rows("mcp_relay_servers") + rows("mcp_relay_calls")
                for (text in bodies + records.map { it.toString() } + stored) {
                    for (secret in secrets) assertFalse(text.contains(secret), "A secret leaked: $text")
                }
                assertFalse(bodies.any { it.contains("synthetic description") }, "Error descriptions are never shown")
            }
        }

    private suspend fun TestServer.secret(name: String, value: String) {
        val response = client.post("/api/v1/secrets") {
            bearerAuth("admin-a")
            contentType(ContentType.Application.Json)
            setBody(SecretWriteRequest(name, value))
        }
        assertTrue(response.status.value in 200..299, response.bodyAsText())
    }

    private suspend fun TestServer.create(dto: McpServerDto) {
        val response = client.post("$admin/servers") {
            bearerAuth("admin-a")
            contentType(ContentType.Application.Json)
            setBody(dto)
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    }

    private suspend fun TestServer.assignTo(server: String, member: Uuid) {
        val response = sendJson(HttpMethod.Put, "$admin/servers/$server/assignments/$member", McpAssignmentRequest())
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }

    private suspend fun TestServer.rows(table: String): List<String> =
        database.superuserTexts("SELECT CAST(t.* AS TEXT) FROM $table t").filterNotNull()
}
