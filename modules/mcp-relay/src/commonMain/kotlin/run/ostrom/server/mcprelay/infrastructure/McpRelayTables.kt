// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.infrastructure

import run.ostrom.server.kernel.database.instant
import org.jetbrains.exposed.v1.core.Table

/*
 * The tables of [McpRelayMigrations], as Exposed reads and writes them. The migrations create the schema; these
 * objects only name its columns. Every one is a tenant table, read and written in `inOrg` (the tenant role with the
 * organization set), each query filtered on `org_id` too. The stdio command, the tool allowlist and the policy
 * conditions are JSON text, written and read by the repository's own serializers.
 */

/** The MCP servers of an organization, a team's (no owner) or a member's own. */
internal object McpRelayServers : Table("mcp_relay_servers") {
    val id = uuid("id")
    val orgId = uuid("org_id")
    val name = text("name")
    val transport = text("transport")
    val url = text("url").nullable()
    val credentialSecretId = uuid("credential_secret_id").nullable()
    val credentialHeader = text("credential_header").nullable()
    val stdio = text("stdio").nullable()
    val sharing = text("sharing")
    val version = integer("version")
    val createdAt = instant("created_at")
    val ownerMemberId = uuid("owner_member_id").nullable()
    val oauth = text("oauth").nullable()
    val oauthClientSecretId = uuid("oauth_client_secret_id").nullable()

    override val primaryKey = PrimaryKey(id)
}

/** Who may use a server (a member, or everyone when the member is null) and with which tools. */
internal object McpRelayAssignments : Table("mcp_relay_assignments") {
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val memberId = uuid("member_id").nullable()
    val tools = text("tools").nullable()
    val credentialSecretId = uuid("credential_secret_id").nullable()
    val assignedAt = instant("assigned_at")
}

/** The argument policies of a server's tools. */
internal object McpRelayPolicies : Table("mcp_relay_policies") {
    val id = uuid("id")
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val tool = text("tool")
    val conditions = text("conditions")
    val effect = text("effect")
    val message = text("message")
    val createdAt = instant("created_at")

    override val primaryKey = PrimaryKey(id)
}

/** An organization's relay settings. */
internal object McpRelaySettings : Table("mcp_relay_settings") {
    val orgId = uuid("org_id")
    val agentPrefix = text("agent_prefix")
    val memberHostedMcp = bool("member_hosted_mcp").default(false)

    override val primaryKey = PrimaryKey(orgId)
}

/** The journal of every call. */
internal object McpRelayCalls : Table("mcp_relay_calls") {
    val id = uuid("id")
    val orgId = uuid("org_id")
    val memberId = uuid("member_id")
    val serverId = uuid("server_id")
    val serverName = text("server_name")
    val operation = text("operation")
    val tool = text("tool").nullable()
    val outcome = text("outcome")
    val startedAt = instant("started_at")
    val durationMs = long("duration_ms")
    val responseBytes = long("response_bytes")
    val policyId = uuid("policy_id").nullable()
    val launchId = text("launch_id").nullable()

    override val primaryKey = PrimaryKey(id)
}

/** The running operations, each expiring after its lease. */
internal object McpRelaySlots : Table("mcp_relay_slots") {
    val id = uuid("id")
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val memberId = uuid("member_id")
    val expiresAt = instant("expires_at")

    override val primaryKey = PrimaryKey(id)
}

/** The operations started each minute (the database's), by server and member. */
internal object McpRelayMinutes : Table("mcp_relay_minutes") {
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val minute = long("minute")
    val memberId = uuid("member_id")
    val calls = integer("calls")

    override val primaryKey = PrimaryKey(serverId, minute, memberId)
}

/** The state of each hosted process as the minute sweep last saw it. */
internal object McpRelayStdioStates : Table("mcp_relay_stdio_states") {
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val memberId = uuid("member_id").nullable()
    val processKey = text("process_key")
    val state = text("state")
    val failure = text("failure").nullable()
    val changedAt = instant("changed_at")
}

/** The OAuth client used with a server's authorization server, one per server, bound to the issuer it was used with. */
internal object McpRelayOAuthClients : Table("mcp_relay_oauth_clients") {
    val serverId = uuid("server_id")
    val orgId = uuid("org_id")
    val issuer = text("issuer")
    val registration = text("registration")
    val clientId = text("client_id")
    val secretSealed = text("secret_sealed").nullable()
    val clientAuth = text("client_auth")
    val createdAt = instant("created_at")

    override val primaryKey = PrimaryKey(serverId)
}

/** The OAuth tokens of a server: one row per member of a per-member server, one with no subject for a shared one. */
internal object McpRelayOAuthTokens : Table("mcp_relay_oauth_tokens") {
    val orgId = uuid("org_id")
    val serverId = uuid("server_id")
    val subjectId = uuid("subject_id").nullable()
    val assignedAt = instant("assigned_at").nullable()
    val tokensSealed = text("tokens_sealed")
    val origin = text("origin")
    val state = text("state")
    val failure = text("failure").nullable()
    val scope = text("scope").nullable()
    val requiredScope = text("required_scope").nullable()
    val expiresAt = instant("expires_at").nullable()
    val refreshable = bool("refreshable")
    val tokenVersion = integer("token_version")
    val refreshPending = bool("refresh_pending")
    val refreshStartedAt = instant("refresh_started_at").nullable()
    val connectedBy = uuid("connected_by").nullable()
    val connectedAt = instant("connected_at")
    val refreshedAt = instant("refreshed_at")
}

/** The pending authorizations, by the SHA-256 of their `state`, each living ten minutes. */
internal object McpRelayOAuthFlows : Table("mcp_relay_oauth_flows") {
    val id = text("id")
    val orgId = uuid("org_id")
    val memberId = uuid("member_id")
    val serverId = uuid("server_id")
    val subjectId = uuid("subject_id").nullable()
    val assignedAt = instant("assigned_at").nullable()
    val verifierSealed = text("verifier_sealed")
    val origin = text("origin")
    val issRequired = bool("iss_required")
    val redirectUri = text("redirect_uri")
    val scope = text("scope").nullable()
    val browserHash = text("browser_hash")
    val expiresAt = instant("expires_at")
    val createdAt = instant("created_at")

    override val primaryKey = PrimaryKey(id)
}
