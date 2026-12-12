// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.presentation

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.PrincipalChannel
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.TOKEN_AUTH
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.mcprelay.domain.McpAuthorizationDone
import run.ostrom.server.mcprelay.domain.McpConnectResult
import run.ostrom.server.mcprelay.domain.McpOAuthActor
import run.ostrom.server.mcprelay.domain.McpOAuthService
import run.ostrom.server.mcprelay.domain.McpOAuthUrls
import run.ostrom.server.secrets.domain.CallerResolver
import run.ostrom.server.secrets.domain.RelayScopes
import run.ostrom.server.secrets.presentation.requireCaller
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The connections of upstream MCP servers that use OAuth (`mcp.oauth.v1`, docs/mcp-oauth.md), for a person: their
 * page (`GET /api/v1/mcp/connections`), connecting (`POST /api/v1/mcp/servers/{name}/connection`, which answers where
 * the browser signs in, or fetches a service account's token) and disconnecting (`DELETE` on the same path). A sign-in
 * starts only from a browser session, the one the callback must come back with.
 */
internal fun Route.connectionRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    get<McpApi.Connections> {
        val actor = call.oauthActor(callers, RelayScopes.MCP_READ)
        call.respond(McpConnectionsPage(listConnections(actor).map { it.toDto() }, oauth.urls.callbackUrl))
    }
    post<McpApi.Servers.Name.Connection> { params ->
        val actor = call.oauthActor(callers, RelayScopes.MCP_USE)
        val server = params.parent.name
        // The authorization URL carries the flow's state: never cached by anything on the way.
        call.response.header(HttpHeaders.CacheControl, "no-store")
        when (val result = connect(actor, server)) {
            McpConnectResult.Connected -> {
                connected(call.requirePrincipal(), actor, server, "client_credentials")
                call.respond(McpConnectStartDto("connected"))
            }
            is McpConnectResult.Redirect ->
                call.respond(McpConnectStartDto("redirect", result.start.authorizationUrl, result.start.host))
        }
    }
    delete<McpApi.Servers.Name.Connection> { params ->
        val actor = call.oauthActor(callers, RelayScopes.MCP_USE)
        val server = params.parent.name
        if (disconnect(actor, server)) {
            val record = OrgAuditRecord(
                actor.orgId, call.requirePrincipal(), "mcp.oauth.disconnected", "mcp_server", server, emptyMap(),
            )
            audit.record(record)
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

/**
 * The public side: the authorization server's redirect back, which sends the browser to the console's connections
 * page with `connected=<server>` or the refusal's `error=<error.type>` (an unforeseen failure stays a 500), and
 * Ostrom's client ID metadata document, which authorization servers fetch.
 */
internal fun Route.oauthPublicRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    // The authorization server sends the browser back with its session cookie (SameSite=Lax): read when there is one.
    authenticate(TOKEN_AUTH, optional = true) {
        get<McpApi.OAuth.Callback> { params ->
            val principal = call.principal<AuthenticatedPrincipal>()
                ?.takeIf { it.kind == PrincipalKind.USER && it.channel == PrincipalChannel.BROWSER }
            val outcome = if (principal == null) {
                // Without a browser session no flow finishes: the service says why (an unknown state first).
                outcome {
                    val nobody = McpOAuthService.NOBODY
                    completeAuthorization(params.state, params.code, params.iss, params.error, null, nobody)
                }
            } else {
                val session = sessionOf(principal)
                outcome {
                    completeAuthorization(params.state, params.code, params.iss, params.error, session) { orgId ->
                        callers.resolve(principal, orgId)
                    }.also { done ->
                        val details = mapOf("grant" to "authorization_code")
                        audit.record(
                            OrgAuditRecord(done.orgId, principal, CONNECTED, "mcp_server", done.server, details),
                        )
                    }
                }
            }
            call.respondRedirect("${oauth.urls.consoleUrl}${McpOAuthUrls.CONNECTIONS_PAGE}?$outcome")
        }
    }
    get<McpApi.OAuth.ClientMetadata> {
        val clientId = oauth.urls.clientMetadataUrl
            ?: throw OstromException(ErrorKind.NOT_FOUND, "Client ID metadata documents need an HTTPS public URL.")
        call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
        val document = buildJsonObject {
            put("client_id", clientId)
            put("client_name", McpOAuthService.CLIENT_NAME)
            put("client_uri", oauth.urls.publicUrl)
            putJsonArray("redirect_uris") { add(oauth.urls.callbackUrl) }
            putJsonArray("grant_types") {
                add("authorization_code")
                add("refresh_token")
            }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", "none")
        }
        call.respondText(document.toString(), ContentType.Application.Json)
    }
}

private suspend fun McpRelayRoutesDependencies.connected(
    principal: AuthenticatedPrincipal,
    actor: McpOAuthActor,
    server: String,
    grant: String,
) {
    audit.record(OrgAuditRecord(actor.orgId, principal, CONNECTED, "mcp_server", server, mapOf("grant" to grant)))
}

/**
 * The person a connection request acts for: a person's credential (a service key, an agent or a device token is
 * refused, whatever it holds), with the browser session a sign-in is bound to when the request comes with one.
 */
private suspend fun ApplicationCall.oauthActor(callers: CallerResolver, scope: String): McpOAuthActor {
    val principal = requirePrincipal()
    if (principal.kind != PrincipalKind.USER) {
        throw OstromException(ErrorKind.FORBIDDEN, "A person connects MCP servers, from the console.")
    }
    val caller = requireCaller(callers, scope)
    val session = if (principal.channel == PrincipalChannel.BROWSER) sessionOf(principal) else null
    return McpOAuthActor(caller.orgId, caller.memberId, caller.role.isAdmin, session)
}

/** `connected=<server>` once connected, or the refusal's `error=<error.type>`; an unforeseen failure stays a 500. */
private suspend fun outcome(complete: suspend () -> McpAuthorizationDone): String = try {
    "connected=${McpOAuthService.formEncode(complete().server)}"
} catch (refused: OstromException) {
    "error=${refused.type}"
}

/** The session of a browser: what finishes a sign-in must be what started it. */
private fun sessionOf(principal: AuthenticatedPrincipal): String = principal.credentialId ?: principal.subjectId

private const val CONNECTED = "mcp.oauth.connected"
