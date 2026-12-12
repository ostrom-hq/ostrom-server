// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.presentation

import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.auditDetails
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.ServiceKeyScopes
import run.ostrom.server.kernel.auth.WriteAccess
import run.ostrom.server.kernel.auth.authenticated
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.kernel.auth.requireRecentSignIn
import run.ostrom.server.kernel.database.storableInstantOrNull
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.kernel.errors.Pages
import run.ostrom.server.kernel.http.ApiError
import run.ostrom.server.kernel.http.ErrorDetail
import run.ostrom.server.kernel.http.heldCalls
import run.ostrom.server.mcprelay.domain.InvalidMcpServerException
import run.ostrom.server.mcprelay.domain.McpCallCursor
import run.ostrom.server.mcprelay.domain.McpSecretNotFoundException
import run.ostrom.server.mcprelay.domain.McpServerNotFoundException
import run.ostrom.server.mcprelay.domain.McpSettings
import run.ostrom.server.mcprelay.domain.RelayMcpMessageUseCaseImpl
import run.ostrom.server.mcprelay.domain.ToolPolicy
import run.ostrom.server.secrets.domain.Caller
import run.ostrom.server.secrets.domain.RelayScopes
import run.ostrom.server.secrets.presentation.mayUse
import run.ostrom.server.secrets.presentation.requireCaller
import run.ostrom.server.secrets.presentation.toIdOr
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete as routeDelete
import io.ktor.server.routing.get as routeGet
import io.ktor.server.routing.post as routePost
import io.ktor.server.routing.route
import io.ktor.server.util.getOrFail
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * The relay routes, in the org of the caller's token: administration under `/api/v1/mcp` (servers addressed by name,
 * secrets by name), the agent's list (`GET /api/v1/mcp/servers?mine=true`) and the Streamable HTTP endpoint
 * `POST /api/v1/mcp/{server}` (stateless: no session, no server-initiated stream).
 *
 * @param dependencies The use cases.
 */
fun Route.mcpRelayRoutes(dependencies: McpRelayRoutesDependencies) {
    authenticated {
        serverRoutes(dependencies)
        personalRoutes(dependencies)
        assignmentRoutes(dependencies)
        policyRoutes(dependencies)
        journalRoutes(dependencies)
        hostedRoutes(dependencies)
        connectionRoutes(dependencies)
    }
    oauthPublicRoutes(dependencies)
    // A relayed call lasts as long as the upstream server takes: a held call, counted apart from the server's other
    // calls from before authentication on, so that a slow server plugged in by a member never takes their places
    // (P1 memory).
    heldCalls {
        authenticated { endpointRoutes(dependencies) }
    }
}

private fun Route.serverRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    get<McpApi.Servers> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_READ, RelayScopes.MCP_USE, RelayScopes.AGENT_SESSION)
        // The whole list, with secret names, is for an admin's console credential; an agent gets its own list.
        val console = call.requirePrincipal().mayUse(arrayOf(RelayScopes.MCP_READ))
        if (params.mine || !caller.role.isAdmin || !console) {
            call.respond(McpServersPage(listMemberServers(caller).map { it.toDto() }))
        } else {
            val servers = if (params.personal) personal.review(caller) else listServers(caller)
            val names = directory.namesById(caller.orgId, servers.flatMap { it.secretIds() })
            val connections = oauth.serverStates(caller.orgId, servers)
            call.respond(McpServersPage(servers.map { it.toDto(names, connections[it.id]) }))
        }
    }
    post<McpApi.Servers> {
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val request = call.receive<McpServerDto>()
        val payload = request.toPayload(directory.idsByName(caller.orgId, null, request.secretNamesUsed()))
        val server = createServer(caller, payload)
        recordChange(call, caller, SERVER_CREATED, server.name, server.createdDetails())
        call.respond(HttpStatusCode.Created, server.toDto(directory.namesById(caller.orgId, server.secretIds())))
    }
    put<McpApi.Servers.Name> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val request = call.receive<McpServerDto>()
        if (request.name != params.name) {
            throw InvalidMcpServerException("The name of the body differs from the name of the path.")
        }
        val payload = request.toPayload(directory.idsByName(caller.orgId, null, request.secretNamesUsed()))
        val existing = listServers.find(caller, params.name)
        val (server, event, details) = if (existing == null) {
            val created = createServer(caller, payload)
            Triple(created, SERVER_CREATED, created.createdDetails())
        } else {
            Triple(updateServer(caller, existing.id, payload), "mcp.server.updated", emptyMap())
        }
        recordChange(call, caller, event, server.name, details)
        call.respond(server.toDto(directory.namesById(caller.orgId, server.secretIds())))
    }
    delete<McpApi.Servers.Name> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        deleteServer(caller, serverId(caller, params.name))
        recordChange(call, caller, "mcp.server.deleted", params.name, emptyMap())
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.assignmentRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    get<McpApi.Servers.Name.Assignments> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_READ)
        val server = listServers.find(caller, params.parent.name) ?: throw McpServerNotFoundException()
        val assignments = listAssignments(caller, server.id)
        val names = directory.namesById(caller.orgId, assignments.mapNotNull { it.credentialSecretId })
        val connections = oauth.assignmentStates(server, assignments)
        val items = assignments.map {
            val credential = it.credentialSecretId?.let(names::get)
            it.toResponse(params.parent.name, credential, it.memberId?.let(connections::get))
        }
        call.respond(McpAssignmentsPage(items))
    }
    put<McpApi.Servers.Name.Assignments.Member> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val request = call.receive<McpAssignmentRequest>()
        val member = params.member.toMemberId()
        val credential = request.credentialSecret?.let { name ->
            // A member's own credential is one of their personal secrets.
            val owner = member ?: throw InvalidMcpServerException("A credential is assigned to one member, not to all.")
            directory.idsByName(caller.orgId, owner, listOf(name))[name] ?: throw McpSecretNotFoundException()
        }
        val server = serverId(caller, params.parent.parent.name)
        val assignment = assign(caller, server, member, ToolPolicy(request.tools?.toSet()), credential)
        // No list is every tool: written as such, never as the text "null".
        val details = auditDetails("member" to params.member, "tools" to (request.tools ?: ALL_TOOLS))
        recordChange(call, caller, "mcp.assignment.changed", params.parent.parent.name, details)
        call.respond(assignment.toResponse(params.parent.parent.name, request.credentialSecret))
    }
    delete<McpApi.Servers.Name.Assignments.Member> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        unassign(caller, serverId(caller, params.parent.parent.name), params.member.toMemberId())
        val details = mapOf("member" to params.member)
        recordChange(call, caller, "mcp.assignment.removed", params.parent.parent.name, details)
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.policyRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    get<McpApi.Servers.Name.Policies> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_READ)
        val policies = listPolicies(caller, serverId(caller, params.parent.name))
        call.respond(ArgumentPoliciesResponse(policies.map { it.toResponse() }))
    }
    post<McpApi.Servers.Name.Policies> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val request = call.receive<ArgumentPolicyRequest>()
        val policy = createPolicy(caller, serverId(caller, params.parent.name), request.toPayload())
        val effect = policy.effect.name.lowercase()
        val details = mapOf("policy" to "${policy.id}", "tool" to policy.tool, "effect" to effect)
        recordChange(call, caller, "mcp.policy.created", params.parent.name, details)
        call.respond(HttpStatusCode.Created, policy.toResponse())
    }
    delete<McpApi.Servers.Name.Policies.PolicyId> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val server = serverId(caller, params.parent.parent.name)
        deletePolicy(caller, server, params.policyId.toIdOr(::McpServerNotFoundException))
        recordChange(call, caller, "mcp.policy.deleted", params.parent.parent.name, mapOf("policy" to params.policyId))
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun Route.journalRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    get<McpApi.Settings> {
        val caller = call.requireCaller(callers, RelayScopes.MCP_READ)
        val settings = getSettings(caller)
        call.respond(McpSettingsDto(settings.agentPrefix, settings.memberHostedMcp))
    }
    put<McpApi.Settings> {
        val caller = call.requireCaller(callers, RelayScopes.MCP_ADMIN)
        call.requireRecentSignIn("change an MCP server")
        val principal = call.requirePrincipal()
        val request = call.receive<McpSettingsDto>()
        // Absent, the members' hosted commands keep the stored answer.
        val hosted = request.memberHostedMcp ?: getSettings(caller).memberHostedMcp
        val settings = putSettings(caller, McpSettings(request.agentPrefix, hosted))
        val details = auditDetails(
            "agent_prefix" to settings.agentPrefix,
            "member_hosted_mcp" to settings.memberHostedMcp,
        )
        audit.record(OrgAuditRecord(caller.orgId, principal, "mcp.settings.changed", "settings", "mcp", details))
        call.respond(McpSettingsDto(settings.agentPrefix, settings.memberHostedMcp))
    }
    get<McpApi.Calls> { params ->
        val caller = call.requireCaller(callers, RelayScopes.MCP_READ)
        val before = params.before?.toCallCursor()
        val member = params.dev?.let {
            Uuid.parseOrNull(it) ?: throw OstromException(ErrorKind.INVALID_REQUEST, "dev is not a member id.")
        }
        val limit = Pages.size(params.limit, MAX_CALLS_PAGE, MAX_CALLS_PAGE)
        val calls = listCalls(caller, before, limit, params.server, member)
        val next = if (calls.size == limit) calls.last().let { "${it.startedAt}/${it.id}" } else null
        call.respond(McpCallsPage(calls.map { it.toDto() }, next))
    }
    get<McpApi.Usage> { params ->
        val caller =
            call.requireCaller(callers, RelayScopes.MCP_READ, RelayScopes.USAGE_READ, ServiceKeyScopes.TEAM_READ)
        call.respond(usage(caller, params.days).toResponse())
    }
}

private fun Route.endpointRoutes(dependencies: McpRelayRoutesDependencies) = with(dependencies) {
    route("/api/v1/mcp/{server}") {
        routePost {
            // Streamable HTTP from a browser is refused (DNS rebinding): agents never send an Origin.
            if (call.request.headers[HttpHeaders.Origin] != null) {
                throw OstromException(ErrorKind.FORBIDDEN, "The MCP relay does not accept browser requests.")
            }
            val version = call.request.headers["MCP-Protocol-Version"]
            if (version != null && version !in RelayMcpMessageUseCaseImpl.PROTOCOL_VERSIONS) {
                throw OstromException(ErrorKind.INVALID_REQUEST, "Unsupported MCP-Protocol-Version.")
            }
            // Made for programs (S2-52, declared): an agent's session or a member's CLI token calls the relay.
            val caller = call.requireCaller(
                callers,
                RelayScopes.AGENT_SESSION,
                RelayScopes.MCP_USE,
                writers = WriteAccess.tokens(PrincipalKind.USER, PrincipalKind.AGENT, PrincipalKind.SERVICE),
            )
            // The kernel caps the message at 1 MiB (S2-46), chunked or not.
            val bytes = call.receiveChannel().readRemaining().readByteArray()
            val message = try {
                Json.parseToJsonElement(bytes.decodeToString())
            } catch (_: SerializationException) {
                throw OstromException(ErrorKind.INVALID_REQUEST, "The MCP message is not JSON.")
            }
            val answer = relay(caller, call.parameters.getOrFail("server"), message)
            val status = HttpStatusCode.fromValue(answer.status)
            val body = answer.body
            if (body ==
                null
            ) {
                call.respond(status)
            } else {
                call.respondText(body.toString(), ContentType.Application.Json, status)
            }
        }
        // The error envelope itself: StatusPages would add it on the way out, past what the contract check sees.
        routeGet { call.respond(HttpStatusCode.MethodNotAllowed, NOT_SERVED) }
        routeDelete { call.respond(HttpStatusCode.MethodNotAllowed, NOT_SERVED) }
    }
}

private const val MAX_CALLS_PAGE = 200

// What GET and DELETE answer: the relay is stateless, no stream and no session (the kernel's 405 envelope).
private val NOT_SERVED = ApiError(ErrorDetail("method_not_allowed", "Method not allowed."))

private suspend fun McpRelayRoutesDependencies.serverId(caller: Caller, name: String): Uuid {
    val server = listServers.find(caller, name) ?: throw McpServerNotFoundException()
    return server.id
}

/** `<instant>` (every call before it) or `<instant>/<id>`, the `next` of a page. */
private fun String.toCallCursor(): McpCallCursor {
    val id = substringAfter('/', missingDelimiterValue = "")
    val startedAt = storableInstantOrNull(substringBefore('/'))
    val cursorId = if (id.isEmpty()) null else Uuid.parseOrNull(id) ?: invalidCursor()
    return McpCallCursor(startedAt ?: invalidCursor(), cursorId)
}

private fun invalidCursor(): Nothing =
    throw OstromException(ErrorKind.INVALID_REQUEST, "before is an ISO 8601 instant or the next of a page.")

private fun String.toMemberId(): Uuid? = if (this == "all") null else toIdOr(::McpServerNotFoundException)

private const val SERVER_CREATED = "mcp.server.created"

// What an assignment's audit line names when the member reaches every tool.
private const val ALL_TOOLS = "*"
