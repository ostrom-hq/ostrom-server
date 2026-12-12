// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.mcprelay.domain.McpOAuthKey
import run.ostrom.server.mcprelay.infrastructure.clientOf
import run.ostrom.server.mcprelay.infrastructure.connectionsOf
import run.ostrom.server.mcprelay.infrastructure.flowOf
import run.ostrom.server.mcprelay.infrastructure.flowsCleanup
import run.ostrom.server.mcprelay.infrastructure.lockedOAuthServer
import run.ostrom.server.mcprelay.infrastructure.standingAssignment
import run.ostrom.server.mcprelay.infrastructure.tokenOf
import run.ostrom.server.mcprelay.infrastructure.unassignedConnections
import run.ostrom.server.secrets.SecretsModule
import run.ostrom.server.testing.plan
import run.ostrom.server.testing.serverTest
import org.jetbrains.exposed.v1.core.UuidColumnType
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementBuilder
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The OAuth queries of a relayed operation, a connection and an assignment change under `EXPLAIN ANALYZE`, as the
 * tenant role under row-level security, over tables filled by another organization (thousands of servers, each with
 * its connections, pending authorizations and client): none scans a table.
 */
@Suppress("LongMethod") // One seed, then one plan per statement.
class McpOAuthQueryPlansTest : RelayPostgresHarness() {
    private val serverA = Uuid.parse("00000000-0000-4000-8000-0000000000d7")
    private val member = Relay.memberA.memberId
    private val at = Instant.parse("2026-12-01T10:00:00Z")

    @Test
    fun theOAuthQueriesScanNoTable() = serverTest(listOf(SecretsModule, McpRelayModule), overrides) { server ->
        // Fixtures only: rows of two organizations and the statistics, which no request writes.
        server.database.superuserJdbc.query {
            exec(
                "INSERT INTO mcp_relay_servers (id, org_id, name, transport, url, credential_secret_id, " +
                    "credential_header, stdio, sharing, version, created_at, oauth) SELECT gen_random_uuid(), ?, " +
                    "'seed-' || i, 'HTTP', 'https://seed.example.com', NULL, NULL, NULL, 'PER_MEMBER', 1, now(), " +
                    "'{\"grant\":\"authorization_code\"}' FROM generate_series(1, 5000) AS i",
                listOf(UuidColumnType() to Relay.orgB),
            )
            exec(
                "INSERT INTO mcp_relay_servers (id, org_id, name, transport, url, credential_secret_id, " +
                    "credential_header, stdio, sharing, version, created_at, oauth) VALUES (?, ?, 'crm', 'HTTP', " +
                    "'https://crm.example.com', NULL, NULL, NULL, 'PER_MEMBER', 1, now(), " +
                    "'{\"grant\":\"authorization_code\"}')",
                listOf(UuidColumnType() to serverA, UuidColumnType() to Relay.orgA),
            )
            exec(
                "INSERT INTO mcp_relay_assignments (org_id, server_id, member_id, tools, credential_secret_id, " +
                    "assigned_at) SELECT s.org_id, s.id, gen_random_uuid(), NULL, NULL, now() " +
                    "FROM mcp_relay_servers s, generate_series(1, 2) AS i",
            )
            exec(
                "INSERT INTO mcp_relay_oauth_tokens (org_id, server_id, subject_id, assigned_at, tokens_sealed, " +
                    "origin, state, refreshable, token_version, refresh_pending, connected_at, refreshed_at) " +
                    "SELECT a.org_id, a.server_id, a.member_id, a.assigned_at, 'sealed', '{}', 'connected', true, " +
                    "1, false, now(), now() FROM mcp_relay_assignments a",
            )
            exec(
                "INSERT INTO mcp_relay_oauth_flows (id, org_id, member_id, server_id, subject_id, assigned_at, " +
                    "verifier_sealed, origin, iss_required, redirect_uri, browser_hash, expires_at, created_at) " +
                    "SELECT md5(random()::text) || i, s.org_id, gen_random_uuid(), s.id, NULL, NULL, 'sealed', '{}', " +
                    "true, 'https://o.example.com', 'h', now() + INTERVAL '10 minutes', now() " +
                    "FROM mcp_relay_servers s, generate_series(1, 2) AS i",
            )
            exec(
                "INSERT INTO mcp_relay_oauth_clients (server_id, org_id, issuer, registration, client_id, " +
                    "secret_sealed, client_auth, created_at) SELECT s.id, s.org_id, 'https://auth.example.com', " +
                    "'dynamic', 'c', NULL, 'none', now() FROM mcp_relay_servers s",
            )
        }
        server.database.superuserOutsideTransaction(
            "VACUUM ANALYZE mcp_relay_servers",
            "VACUUM ANALYZE mcp_relay_assignments",
            "VACUUM ANALYZE mcp_relay_oauth_tokens",
            "VACUUM ANALYZE mcp_relay_oauth_flows",
            "VACUUM ANALYZE mcp_relay_oauth_clients",
        )

        val key = McpOAuthKey(Relay.orgA, serverA, member, at)
        val shared = McpOAuthKey(Relay.orgA, serverA, null, null)
        val statements: Map<String, StatementBuilder.() -> Statement<*>> = mapOf(
            "a connection's row" to { tokenOf(key) },
            "a shared connection's row" to { tokenOf(shared) },
            "the connections of a listing" to { connectionsOf(Relay.orgA, listOf(key, shared)) },
            "the members' connections of a listing" to { connectionsOf(Relay.orgA, listOf(key)) },
            "the client" to { clientOf(Relay.orgA, serverA) },
            "a pending authorization" to { flowOf(Relay.orgA, "f".repeat(64)) },
            "the earlier and expired authorizations" to { flowsCleanup(Relay.orgA, member, serverA, at) },
            "the server locked for a save" to { lockedOAuthServer(Relay.orgA, serverA) },
            "the assignment a save stands on" to { standingAssignment(Relay.orgA, serverA, member, at) },
            "a member's connection after an assignment change" to {
                unassignedConnections(Relay.orgA, serverA, member)
            },
            "every connection after the org's assignment change" to {
                unassignedConnections(Relay.orgA, serverA, null)
            },
        )
        val database = server.koin.get<JdbcDatabase>()
        statements.forEach { (what, statement) ->
            val plan = database.inOrg(Relay.orgA) { plan(statement).also { rollback() } }
            assertFalse("Seq Scan" in plan, "$what scans a table:\n$plan")
        }
    }
}
