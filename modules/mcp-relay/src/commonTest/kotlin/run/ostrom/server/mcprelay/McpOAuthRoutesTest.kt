// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.PrincipalChannel
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.config.MapConfigSource
import run.ostrom.server.mcprelay.domain.McpOAuthUrls
import run.ostrom.server.mcprelay.presentation.McpConnectionsPage
import run.ostrom.server.mcprelay.presentation.McpOAuthDto
import run.ostrom.server.mcprelay.presentation.McpServerDto
import run.ostrom.server.secrets.SecretsModule
import run.ostrom.server.secrets.domain.RelayScopes
import run.ostrom.server.testing.TestServer
import run.ostrom.server.testing.serverTest
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Who may call the connection routes, the public callback's answers and the client ID metadata document. */
class McpOAuthRoutesTest : RelayPostgresHarness() {
    override val principals = super.principals + mapOf(
        // A browser session with its own credential id, which binds a flow rather than the person's id.
        "session-a" to AuthenticatedPrincipal(
            "member-a", PrincipalKind.USER, setOf(RelayScopes.ALL_USER), credentialId = "session-1",
            channel = PrincipalChannel.BROWSER,
        ),
    )

    private val console = "http://localhost:5173/mcp/connections"

    private suspend fun TestServer.crm() {
        val created = sendJson(
            HttpMethod.Post, "$admin/servers",
            McpServerDto(
                "crm",
                "https://crm.example.com/mcp",
                "http",
                scope = "per-member",
                oauth = McpOAuthDto("authorization_code"),
            ),
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val assigned = sendJson(
            HttpMethod.Put, "$admin/servers/crm/assignments/${Relay.memberA.memberId}", mapOf<String, String>(),
        )
        assertEquals(HttpStatusCode.OK, assigned.status, assigned.bodyAsText())
    }

    private suspend fun TestServer.call(method: HttpMethod, path: String, token: String?): HttpResponse =
        when (method) {
            HttpMethod.Get -> client.get(path) { token?.let { bearerAuth(it) } }
            HttpMethod.Post -> client.post(path) { token?.let { bearerAuth(it) } }
            else -> client.delete(path) { token?.let { bearerAuth(it) } }
        }

    @Test
    fun theConnectionRoutesNeedAPersonOfTheServersOrganization() =
        serverTest(listOf(SecretsModule, McpRelayModule), overrides) { server ->
            with(server) {
                crm()
                val routes = listOf(
                    HttpMethod.Get to "$admin/connections",
                    HttpMethod.Post to "$admin/servers/crm/connection",
                    HttpMethod.Delete to "$admin/servers/crm/connection",
                )
                for ((method, path) in routes) {
                    assertEquals(HttpStatusCode.Unauthorized, call(method, path, null).status, "$method $path")
                    assertEquals(
                        HttpStatusCode.Forbidden, call(method, path, "agent-a").status, "An agent: $method $path",
                    )
                    assertEquals(
                        HttpStatusCode.Forbidden, call(method, path, "device-a").status, "A device: $method $path",
                    )
                }
                assertEquals(
                    HttpStatusCode.Forbidden, call(HttpMethod.Post, "$admin/servers/crm/connection", "cli-a").status,
                )
                // Another organization's administrator: nothing listed, nothing to connect or disconnect.
                val theirs = client.get("$admin/connections") { bearerAuth("admin-b") }.body<McpConnectionsPage>()
                assertTrue(theirs.items.isEmpty())
                assertEquals(
                    HttpStatusCode.NotFound, call(HttpMethod.Post, "$admin/servers/crm/connection", "admin-b").status,
                )
                assertEquals(
                    HttpStatusCode.NotFound, call(HttpMethod.Delete, "$admin/servers/crm/connection", "admin-b").status,
                )
                // A member it is not assigned to, and a name nobody has.
                assertEquals(
                    HttpStatusCode.NotFound, call(HttpMethod.Post, "$admin/servers/crm/connection", "other-a").status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    call(HttpMethod.Delete, "$admin/servers/missing/connection", "member-a").status,
                )
                // A console token may read the page; disconnecting nothing is no change.
                val read = client.get("$admin/connections") { bearerAuth("cli-a") }.body<McpConnectionsPage>()
                assertEquals("http://localhost:8080/api/v1/mcp/oauth/callback", read.redirectUri)
                assertEquals(
                    HttpStatusCode.NoContent,
                    call(HttpMethod.Delete, "$admin/servers/crm/connection", "member-a").status,
                )
                val listed = client.get("$admin/connections") { bearerAuth("member-a") }.bodyAsText()
                val item = Json.parseToJsonElement(listed).jsonObject["items"]!!.jsonArray.single().jsonObject
                assertEquals("member", item["account"]!!.jsonPrimitive.content)
                assertEquals("needs_authorization", item["state"]!!.jsonPrimitive.content)
            }
        }

    @Test
    fun theCallbackSendsTheBrowserBackToTheConsoleWithTheOutcome() =
        serverTest(listOf(SecretsModule, McpRelayModule), overrides) { server ->
            val browser = createClient { followRedirects = false }
            suspend fun back(query: String, token: String?): String {
                val response = browser.get("/api/v1/mcp/oauth/callback$query") { token?.let { bearerAuth(it) } }
                assertEquals(HttpStatusCode.Found, response.status)
                return response.headers[HttpHeaders.Location]!!
            }
            assertEquals("$console?error=mcp_oauth_flow_not_found", back("", null))
            assertEquals("$console?error=mcp_oauth_flow_not_found", back("?state=x&code=y", "member-a"))
            val unknown = "?state=${Relay.orgA}.${"A".repeat(43)}&code=y"
            assertEquals("$console?error=mcp_oauth_flow_not_found", back(unknown, "agent-a"))
            assertEquals("$console?error=mcp_oauth_flow_not_found", back(unknown, "cli-a"))
            assertEquals("$console?error=mcp_oauth_flow_not_found", back(unknown, "session-a"))
            assertEquals(
                HttpStatusCode.NotFound, server.client.get("/api/v1/mcp/oauth/client.json").status, "HTTP: no document",
            )
        }

    @Test
    fun theClientIdMetadataDocumentNamesOnlyTheCallback() {
        val hosted = module {
            includes(overrides)
            single { McpOAuthUrls("https://ostrom.example.com", "https://console.example.com") }
        }
        serverTest(listOf(SecretsModule, McpRelayModule), hosted) { server ->
            val response = server.client.get("/api/v1/mcp/oauth/client.json")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("public, max-age=3600", response.headers[HttpHeaders.CacheControl])
            val document = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(
                "https://ostrom.example.com/api/v1/mcp/oauth/client.json",
                document["client_id"]!!.jsonPrimitive.content,
            )
            assertEquals(
                listOf("https://ostrom.example.com/api/v1/mcp/oauth/callback"),
                document["redirect_uris"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals("none", document["token_endpoint_auth_method"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun theAddressesComeFromThePublicAndConsoleUrls() {
        val configured = McpRelayModule.oauthUrls(
            MapConfigSource(
                mapOf(
                    "OSTROM_PUBLIC_URL" to " https://api.example.com/ ",
                    "OSTROM_CONSOLE_URL" to "https://app.example.com/",
                ),
            ),
        )
        assertEquals(McpOAuthUrls("https://api.example.com", "https://app.example.com"), configured)
        assertEquals(
            McpOAuthUrls("http://localhost:8080", "http://localhost:5173"),
            McpRelayModule.oauthUrls(MapConfigSource(emptyMap())),
        )
    }
}
