// SPDX-License-Identifier: Apache-2.0
@file:Suppress("TooManyFunctions") // One mapper per model of the relay's contract.
package run.ostrom.server.mcprelay.presentation

import run.ostrom.server.mcprelay.domain.HostedProcesses
import run.ostrom.server.mcprelay.domain.InvalidMcpServerException
import run.ostrom.server.mcprelay.domain.McpAssignment
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpConnectionStatus
import run.ostrom.server.mcprelay.domain.McpOAuthGrant
import run.ostrom.server.mcprelay.domain.McpOAuthSettings
import run.ostrom.server.mcprelay.domain.McpSecretNotFoundException
import run.ostrom.server.mcprelay.domain.McpServer
import run.ostrom.server.mcprelay.domain.McpServerPayload
import run.ostrom.server.mcprelay.domain.McpSharing
import run.ostrom.server.mcprelay.domain.McpTransport
import run.ostrom.server.mcprelay.domain.MemberServer
import run.ostrom.server.mcprelay.domain.StdioLauncher
import run.ostrom.server.mcprelay.domain.StdioSpec
import kotlin.uuid.Uuid

/**
 * Maps a server to the domain.
 *
 * @param secretIds The ids of the org secrets it names, by name.
 */
fun McpServerDto.toPayload(secretIds: Map<String, Uuid>) = McpServerPayload(
    name = name,
    transport = enumOf<McpTransport>(transport, "transport"),
    url = url.takeIf { enumOf<McpTransport>(transport, "transport") == McpTransport.HTTP && it.isNotEmpty() },
    credentialSecretId = credentialName()?.let { secretIds[it] ?: throw McpSecretNotFoundException() },
    credentialHeader = credentialHeader,
    stdio = stdio?.let {
        StdioSpec(
            launcher = enumOf<StdioLauncher>(it.launcher, "launcher"),
            packageName = it.packageName,
            args = it.args,
            env = it.env,
            secretEnv = it.secretEnv.mapValues { (_, name) -> secretIds[name] ?: throw McpSecretNotFoundException() },
        )
    },
    sharing = when (scope) {
        "shared" -> McpSharing.SHARED
        "per-member" -> McpSharing.PER_MEMBER
        else -> throw InvalidMcpServerException("scope must be shared or per-member.")
    },
    oauth = oauth?.toSettings(secretIds),
)

/** Maps OAuth settings to the domain, the client secret by its name. */
private fun McpOAuthDto.toSettings(secretIds: Map<String, Uuid>) = McpOAuthSettings(
    grant = McpOAuthGrant.of(grant)
        ?: throw InvalidMcpServerException("oauth.grant must be authorization_code or client_credentials."),
    clientId = clientId,
    clientSecretId = clientSecret?.let { secretIds[it] ?: throw McpSecretNotFoundException() },
    scope = scope,
    tokenEndpoint = tokenEndpoint,
    clientAuth = clientAuth?.let {
        McpClientAuth.of(it)
            ?: throw InvalidMcpServerException(
                "oauth.clientAuth must be client_secret_basic, client_secret_post or none.",
            )
    },
)

/** The credential of an HTTP server: its first secret name. */
fun McpServerDto.credentialName(): String? =
    if (transport.equals("http", ignoreCase = true)) secretNames.firstOrNull() else null

/** Every secret name a server uses. */
fun McpServerDto.secretNamesUsed(): List<String> =
    listOfNotNull(credentialName(), oauth?.clientSecret) + stdio?.secretEnv.orEmpty().values

/** Every secret id a server uses, its OAuth client's secret included. */
fun McpServer.secretIds(): List<Uuid> = credentialIds() + listOfNotNull(oauth?.clientSecretId)

/** The secrets `secretNames` lists: the credential (its first name), then the command's. */
private fun McpServer.credentialIds(): List<Uuid> =
    listOfNotNull(credentialSecretId) + stdio?.secretEnv.orEmpty().values

/**
 * What a server's creation line in the journal names, as TeamCode's `variant.created`: for a hosted command, which
 * code the server will run (its transport, launcher and package); never its arguments, variables or values.
 */
fun McpServer.createdDetails(): Map<String, String> {
    val spec = stdio ?: return emptyMap()
    return mapOf("transport" to "stdio", "launcher" to spec.launcher.wire, "package" to spec.packageName)
}

/**
 * Maps a server to the API.
 *
 * @param names Secret names by id.
 */
fun McpServer.toDto(names: Map<Uuid, String>, connection: String? = null) = McpServerDto(
    name = name,
    url = url ?: stdio?.let { "stdio:${it.launcher.wire}:${it.packageName}" }.orEmpty(),
    transport = transport.name.lowercase(),
    secretNames = credentialIds().mapNotNull { names[it] }.distinct(),
    scope = if (sharing == McpSharing.SHARED) "shared" else "per-member",
    credentialHeader = credentialHeader,
    stdio = stdio?.let { spec ->
        StdioSpecDto(
            spec.launcher.name.lowercase(),
            spec.packageName,
            spec.args,
            spec.env,
            spec.secretEnv.mapNotNull { (key, id) ->
                names[id]?.let {
                    key to
                        it
                }
            }.toMap(),
        )
    },
    version = version,
    createdAt = createdAt.toString(),
    owner = ownerMemberId?.toString(),
    oauth = oauth?.let { settings ->
        McpOAuthDto(
            grant = settings.grant.wire,
            clientId = settings.clientId,
            clientSecret = settings.clientSecretId?.let { names[it] },
            scope = settings.scope,
            tokenEndpoint = settings.tokenEndpoint,
            clientAuth = settings.clientAuth?.wire,
        )
    },
    connection = connection,
)

/** Maps an assignment to the API. */
fun McpAssignment.toResponse(server: String, credentialName: String?, connection: String? = null) =
    McpAssignmentResponse(
        server = server,
        member = memberId?.toString(),
        tools = policy.tools?.sorted(),
        credentialSecret = credentialName,
        assignedAt = assignedAt.toString(),
        connection = connection,
    )

/** Maps a member's server to the API. */
fun MemberServer.toDto() = McpServerDto(
    name = name,
    url = "/api/v1/mcp/$name",
    transport = transport.name.lowercase(),
    tools = tools?.sorted(),
    agentName = agentName,
    path = "/api/v1/mcp/$name",
    state = state,
    failure = failure,
    authorization = authorization,
    authorizeUrl = authorizeUrl,
)

/** Maps a connection's status to the caller's connections page. */
fun McpConnectionStatus.toDto() = McpConnectionDto(
    server = server,
    grant = grant.wire,
    account = when {
        grant == McpOAuthGrant.CLIENT_CREDENTIALS -> "service"
        shared -> "shared"
        else -> "member"
    },
    personal = personal,
    manageable = manageable,
    assigned = assigned,
    state = state,
    scope = connection?.scope,
    requiredScope = connection?.requiredScope,
    expiresAt = connection?.expiresAt?.toString(),
    connectedAt = connection?.let { it.connectedAt.toString() },
    failure = connection?.failure,
)

/** Maps the org's hosted processes to the contract. */
fun HostedProcesses.toDto() = McpHostedProcessesDto(
    hostReachable = hostReachable,
    hostVersion = hostVersion,
    items = processes.map { process ->
        McpHostedProcessDto(
            server = process.server,
            member = process.memberId?.toString(),
            username = process.username,
            launcher = process.launcher,
            packageName = process.packageName,
            state = process.state,
            failure = process.failure,
            starts = process.status?.starts ?: 0,
            failures = process.status?.failures ?: 0,
            lastExitCode = process.status?.lastExitCode,
            coldStartMs = process.status?.coldStartMillis,
            memoryBytes = process.status?.rssBytes,
            stderr = process.status?.stderr,
        )
    },
)

/** The enum constant named [value], case-insensitively, or a 400 naming [field]. */
internal inline fun <reified T : Enum<T>> enumOf(value: String, field: String): T =
    enumValues<T>().firstOrNull { it.name.equals(value, ignoreCase = true) }
        ?: throw InvalidMcpServerException(
            "$field must be one of ${enumValues<T>().joinToString {
                it.name.lowercase()
            }}.",
        )
