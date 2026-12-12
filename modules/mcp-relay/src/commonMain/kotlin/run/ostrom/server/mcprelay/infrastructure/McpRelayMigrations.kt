// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.infrastructure

import run.ostrom.server.kernel.database.SchemaMigration
import run.ostrom.server.secrets.infrastructure.TENANT_ROLE_SQL
import run.ostrom.server.secrets.infrastructure.tenantTableSql

/** The setting that opened the retention policies of version 2, which version 4 drops: kept for version 2's SQL. */
private const val RETENTION_SETTING_V2: String = "ostrom.mcp_relay_retention"

/** The retention purge, the one operation across organizations: a function owned by `ostrom_router`. */
private val ROUTER_FUNCTIONS = listOf("mcp_relay_purge(TIMESTAMPTZ)")

/**
 * Version 4: the retention policies, which any transaction could open by setting the retention setting (SELECT and
 * DELETE on every organization's calls, RLS audit R4), give way to a narrow `SECURITY DEFINER` function owned by
 * `ostrom_router` (`NOLOGIN`, never a member of the serving role), with `pg_temp` last in its `search_path` and
 * executable by the serving role only: it deletes the old calls, the query it replaces, unchanged.
 */
private val RETENTION_THROUGH_THE_ROUTER_SQL: String =
    """
    DO $$ BEGIN
        CREATE ROLE ostrom_router NOLOGIN NOSUPERUSER NOBYPASSRLS;
    EXCEPTION WHEN duplicate_object OR unique_violation THEN NULL;
    END $$;
    DO $$ BEGIN
        GRANT ostrom_router TO CURRENT_USER;
    EXCEPTION WHEN unique_violation THEN NULL;
    END $$;
    GRANT USAGE ON SCHEMA public TO ostrom_router;
    DROP POLICY mcp_relay_calls_retention_read ON mcp_relay_calls;
    DROP POLICY mcp_relay_calls_retention ON mcp_relay_calls;
    CREATE POLICY mcp_relay_calls_router_read ON mcp_relay_calls FOR SELECT TO ostrom_router USING (true);
    CREATE POLICY mcp_relay_calls_router_purge ON mcp_relay_calls FOR DELETE TO ostrom_router USING (true);
    GRANT SELECT, DELETE ON mcp_relay_calls TO ostrom_router;
    CREATE FUNCTION mcp_relay_purge(p_before TIMESTAMPTZ) RETURNS BIGINT
        LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
        WITH gone AS (DELETE FROM mcp_relay_calls WHERE started_at < p_before RETURNING 1) SELECT COUNT(*) FROM gone;
    $$;
    ${ROUTER_FUNCTIONS.joinToString("\n") { "REVOKE EXECUTE ON FUNCTION $it FROM PUBLIC;" }}
    DO $$ BEGIN
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ostrom_app') THEN
            ${ROUTER_FUNCTIONS.joinToString("\n") { "GRANT EXECUTE ON FUNCTION $it TO ostrom_app;" }}
        END IF;
    END $$;
    GRANT CREATE ON SCHEMA public TO ostrom_router;
    ${ROUTER_FUNCTIONS.joinToString("\n") { "ALTER FUNCTION $it OWNER TO ostrom_router;" }}
    REVOKE CREATE ON SCHEMA public FROM ostrom_router;
    """
        .trimIndent()

/**
 * Version 7: the retain sweep's read across organizations (docs/mcp-host.md), a `SECURITY DEFINER` function owned by
 * `ostrom_router` like [RETENTION_THROUGH_THE_ROUTER_SQL]'s: the assignments of every stdio server, ids, versions and
 * times only. The router's policies hold inside its functions only.
 */
private val HOSTED_ASSIGNMENTS_SQL: String =
    """
    CREATE POLICY mcp_relay_servers_router_read ON mcp_relay_servers FOR SELECT TO ostrom_router
        USING (current_user = 'ostrom_router');
    CREATE POLICY mcp_relay_assignments_router_read ON mcp_relay_assignments FOR SELECT TO ostrom_router
        USING (current_user = 'ostrom_router');
    GRANT SELECT ON mcp_relay_servers, mcp_relay_assignments TO ostrom_router;
    CREATE FUNCTION mcp_relay_hosted_assignments(p_limit INTEGER)
        RETURNS TABLE (org_id UUID, server_id UUID, version INTEGER, sharing TEXT, member_id UUID,
            assigned_at TIMESTAMPTZ)
        LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
        SELECT s.org_id, s.id, s.version, s.sharing, a.member_id, a.assigned_at
        FROM mcp_relay_servers s JOIN mcp_relay_assignments a ON a.server_id = s.id AND a.org_id = s.org_id
        WHERE s.transport = 'STDIO' ORDER BY s.id, a.member_id NULLS FIRST LIMIT p_limit;
    $$;
    REVOKE EXECUTE ON FUNCTION mcp_relay_hosted_assignments(INTEGER) FROM PUBLIC;
    DO $$ BEGIN
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ostrom_app') THEN
            GRANT EXECUTE ON FUNCTION mcp_relay_hosted_assignments(INTEGER) TO ostrom_app;
        END IF;
    END $$;
    GRANT CREATE ON SCHEMA public TO ostrom_router;
    ALTER FUNCTION mcp_relay_hosted_assignments(INTEGER) OWNER TO ostrom_router;
    REVOKE CREATE ON SCHEMA public FROM ostrom_router;
    """
        .trimIndent()

/**
 * Version 12: OAuth for upstream MCP servers (docs/mcp-oauth.md, TeamCode #294). A server's OAuth settings (JSON, never
 * a secret) and the client secret's id, apart from the header credential's so that an earlier replica never sends it
 * as one; the client used with each server's authorization server; the tokens, one row per member of a per-member
 * server (made under the assignment of `assigned_at`) or one with no subject for a shared server, sealed and bound to
 * their row, with the refresh claim (`token_version`, `refresh_pending`, `refresh_started_at`) that serializes
 * refreshes across replicas; and the pending authorizations by the SHA-256 of their `state`. A server's delete takes
 * all of it.
 */
private val OAUTH_SQL: String =
    """
    ALTER TABLE mcp_relay_servers ADD COLUMN oauth TEXT;
    ALTER TABLE mcp_relay_servers ADD COLUMN oauth_client_secret_id UUID;
    CREATE TABLE mcp_relay_oauth_clients (
        server_id UUID PRIMARY KEY REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
        org_id UUID NOT NULL,
        issuer TEXT NOT NULL,
        registration TEXT NOT NULL,
        client_id TEXT NOT NULL,
        secret_sealed TEXT,
        client_auth TEXT NOT NULL,
        created_at TIMESTAMPTZ NOT NULL
    );
    CREATE TABLE mcp_relay_oauth_tokens (
        org_id UUID NOT NULL,
        server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
        subject_id UUID,
        assigned_at TIMESTAMPTZ,
        tokens_sealed TEXT NOT NULL,
        origin TEXT NOT NULL,
        state TEXT NOT NULL,
        failure TEXT,
        scope TEXT,
        required_scope TEXT,
        expires_at TIMESTAMPTZ,
        refreshable BOOLEAN NOT NULL,
        token_version INTEGER NOT NULL,
        refresh_pending BOOLEAN NOT NULL,
        refresh_started_at TIMESTAMPTZ,
        connected_by UUID,
        connected_at TIMESTAMPTZ NOT NULL,
        refreshed_at TIMESTAMPTZ NOT NULL
    );
    CREATE UNIQUE INDEX mcp_relay_oauth_tokens_subject ON mcp_relay_oauth_tokens (server_id, subject_id) NULLS NOT DISTINCT;
    CREATE INDEX mcp_relay_oauth_tokens_org ON mcp_relay_oauth_tokens (org_id, server_id, subject_id);
    CREATE TABLE mcp_relay_oauth_flows (
        id TEXT PRIMARY KEY,
        org_id UUID NOT NULL,
        member_id UUID NOT NULL,
        server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
        subject_id UUID,
        assigned_at TIMESTAMPTZ,
        verifier_sealed TEXT NOT NULL,
        origin TEXT NOT NULL,
        iss_required BOOLEAN NOT NULL,
        redirect_uri TEXT NOT NULL,
        scope TEXT,
        browser_hash TEXT NOT NULL,
        expires_at TIMESTAMPTZ NOT NULL,
        created_at TIMESTAMPTZ NOT NULL
    );
    CREATE INDEX mcp_relay_oauth_flows_server ON mcp_relay_oauth_flows (server_id, subject_id);
    CREATE INDEX mcp_relay_oauth_flows_member ON mcp_relay_oauth_flows (org_id, member_id, expires_at);
    """
        .trimIndent() + "\n" +
        listOf("mcp_relay_oauth_clients", "mcp_relay_oauth_tokens", "mcp_relay_oauth_flows")
            .joinToString("\n") { tenantTableSql(it) }

/** The schema of the MCP relay; its tables start with `mcp_relay_`, each confined to its org by row-level security. */
val McpRelayMigrations: List<SchemaMigration> = listOf(
    SchemaMigration(
        version = 1,
        name = "create_mcp_relay",
        sql = """
            CREATE TABLE mcp_relay_servers (
                id UUID PRIMARY KEY,
                org_id UUID NOT NULL,
                name TEXT NOT NULL,
                transport TEXT NOT NULL,
                url TEXT,
                credential_secret_id UUID,
                credential_header TEXT,
                stdio TEXT,
                sharing TEXT NOT NULL,
                version INTEGER NOT NULL,
                created_at TIMESTAMPTZ NOT NULL,
                UNIQUE (org_id, name)
            );
            CREATE TABLE mcp_relay_assignments (
                org_id UUID NOT NULL,
                server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
                member_id UUID,
                tools TEXT,
                credential_secret_id UUID,
                assigned_at TIMESTAMPTZ NOT NULL
            );
            CREATE UNIQUE INDEX mcp_relay_assignments_member ON mcp_relay_assignments (server_id, member_id) NULLS NOT DISTINCT;
            CREATE INDEX mcp_relay_assignments_org ON mcp_relay_assignments (org_id, member_id);
            CREATE TABLE mcp_relay_policies (
                id UUID PRIMARY KEY,
                org_id UUID NOT NULL,
                server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
                tool TEXT NOT NULL,
                conditions TEXT NOT NULL,
                effect TEXT NOT NULL,
                message TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL
            );
            CREATE INDEX mcp_relay_policies_server ON mcp_relay_policies (org_id, server_id, created_at);
            CREATE TABLE mcp_relay_settings (
                org_id UUID PRIMARY KEY,
                agent_prefix TEXT NOT NULL
            );
            CREATE TABLE mcp_relay_calls (
                id UUID PRIMARY KEY,
                org_id UUID NOT NULL,
                member_id UUID NOT NULL,
                server_id UUID NOT NULL,
                server_name TEXT NOT NULL,
                operation TEXT NOT NULL,
                tool TEXT,
                outcome TEXT NOT NULL,
                started_at TIMESTAMPTZ NOT NULL,
                duration_ms BIGINT NOT NULL,
                response_bytes BIGINT NOT NULL,
                policy_id UUID
            );
            CREATE INDEX mcp_relay_calls_org ON mcp_relay_calls (org_id, started_at DESC, id DESC);
            CREATE INDEX mcp_relay_calls_started ON mcp_relay_calls (started_at)
        """.trimIndent(),
    ),
    SchemaMigration(
        version = 2,
        name = "confine_mcp_relay_to_their_org",
        sql = listOf(
            TENANT_ROLE_SQL,
            tenantTableSql("mcp_relay_servers"),
            tenantTableSql("mcp_relay_assignments"),
            tenantTableSql("mcp_relay_policies"),
            tenantTableSql("mcp_relay_settings"),
            tenantTableSql("mcp_relay_calls"),
            // Retention deletes old calls of every org, and nothing else (McpRelayRepositoryImpl.purgeCalls); a DELETE
            // with a WHERE also needs the rows to pass a SELECT policy.
            "CREATE POLICY mcp_relay_calls_retention_read ON mcp_relay_calls FOR SELECT " +
                "USING (current_setting('$RETENTION_SETTING_V2', true) = 'on');",
            "CREATE POLICY mcp_relay_calls_retention ON mcp_relay_calls FOR DELETE " +
                "USING (current_setting('$RETENTION_SETTING_V2', true) = 'on');",
        ).joinToString("\n"),
    ),
    SchemaMigration(
        version = 3,
        name = "mcp_relay_calls_name_the_agent_launch",
        // The launch whose agent token made the call (server#108), null for a member's own credential.
        sql = "ALTER TABLE mcp_relay_calls ADD COLUMN launch_id TEXT",
    ),
    SchemaMigration(version = 4, name = "retention_through_the_router", sql = RETENTION_THROUGH_THE_ROUTER_SQL),
    // RLS audit R9: the router's policies hold only inside its own functions, as identity's
    // do; the owner, a member of `ostrom_router` to hand them over, no longer passes them.
    SchemaMigration(
        version = 5,
        name = "mcp_relay_router_policies_inside_functions_only",
        sql = """
            ALTER POLICY mcp_relay_calls_router_read ON mcp_relay_calls USING (current_user = 'ostrom_router');
            ALTER POLICY mcp_relay_calls_router_purge ON mcp_relay_calls USING (current_user = 'ostrom_router')
        """.trimIndent(),
    ),
    // The relay's limits, shared by every replica instead of each one's memory: the running operations (a slot frees
    // itself after its lease when its replica died) and the operations started each minute, by the database's clock.
    SchemaMigration(
        version = 6,
        name = "mcp_relay_slots_and_minutes",
        sql = """
            CREATE TABLE mcp_relay_slots (
                id UUID PRIMARY KEY,
                org_id UUID NOT NULL,
                server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
                member_id UUID NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL
            );
            CREATE INDEX mcp_relay_slots_server ON mcp_relay_slots (server_id, member_id, expires_at);
            CREATE TABLE mcp_relay_minutes (
                org_id UUID NOT NULL,
                server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
                minute BIGINT NOT NULL,
                member_id UUID NOT NULL,
                calls INTEGER NOT NULL,
                PRIMARY KEY (server_id, minute, member_id)
            )
        """.trimIndent() + ";\n" + tenantTableSql("mcp_relay_slots") + "\n" + tenantTableSql("mcp_relay_minutes"),
    ),
    SchemaMigration(version = 7, name = "mcp_relay_hosted_assignments", sql = HOSTED_ASSIGNMENTS_SQL),
    // The state of each hosted process as the minute sweep last saw it (TeamCode's mcp_stdio_states): one row per
    // server and member, the member null for a shared server's process; an idle process that never failed has none.
    SchemaMigration(
        version = 8,
        name = "mcp_relay_stdio_states",
        sql = """
            CREATE TABLE mcp_relay_stdio_states (
                org_id UUID NOT NULL,
                server_id UUID NOT NULL REFERENCES mcp_relay_servers (id) ON DELETE CASCADE,
                member_id UUID,
                process_key TEXT NOT NULL,
                state TEXT NOT NULL,
                failure TEXT,
                changed_at TIMESTAMPTZ NOT NULL
            );
            CREATE UNIQUE INDEX mcp_relay_stdio_states_process ON mcp_relay_stdio_states (server_id, member_id)
                NULLS NOT DISTINCT;
            CREATE INDEX mcp_relay_stdio_states_org ON mcp_relay_stdio_states (org_id, server_id, member_id)
        """.trimIndent() + ";\n" + tenantTableSql("mcp_relay_stdio_states"),
    ),
    // A member's own servers (TeamCode #269): the owner, empty for a team server, in the organization's one name
    // space (the unique (org_id, name) stays); and the team's setting that lets members declare a hosted command.
    SchemaMigration(
        version = 9,
        name = "mcp_relay_personal_servers",
        sql = """
            ALTER TABLE mcp_relay_servers ADD COLUMN owner_member_id UUID;
            CREATE INDEX mcp_relay_servers_owner ON mcp_relay_servers (org_id, owner_member_id, name)
                WHERE owner_member_id IS NOT NULL;
            CREATE INDEX mcp_relay_servers_team ON mcp_relay_servers (org_id, name) WHERE owner_member_id IS NULL;
            ALTER TABLE mcp_relay_settings ADD COLUMN member_hosted_mcp BOOLEAN NOT NULL DEFAULT false
        """.trimIndent(),
    ),
    // The calls page of one member or one server (`mcpCallsPage`) read in order and stopped at the page's size, where
    // the organization's index walked every call of the others first (TeamCode's `mcp_call_member` and
    // `mcp_call_server`).
    SchemaMigration(
        version = 10,
        name = "mcp_relay_calls_pages",
        sql = """
            CREATE INDEX mcp_relay_calls_member ON mcp_relay_calls (org_id, member_id, started_at DESC, id DESC);
            CREATE INDEX mcp_relay_calls_server ON mcp_relay_calls (org_id, server_name, started_at DESC, id DESC)
        """.trimIndent(),
    ),
    // A server's delete cascades to its policies by `server_id` alone: the index led by the organization could not
    // serve it (SchemaIndexesPostgresTest). A server's id is its organization's, so the page needs no `org_id` first.
    SchemaMigration(
        version = 11,
        name = "mcp_relay_policies_by_server",
        sql = """
            DROP INDEX mcp_relay_policies_server;
            CREATE INDEX mcp_relay_policies_server ON mcp_relay_policies (server_id, created_at, id)
        """.trimIndent(),
    ),
    SchemaMigration(version = 12, name = "mcp_relay_oauth", sql = OAUTH_SQL),
)
