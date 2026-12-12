// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay

import run.ostrom.server.mcprelay.domain.ArgumentCondition
import run.ostrom.server.mcprelay.domain.ArgumentPolicy
import run.ostrom.server.mcprelay.domain.ConditionOperator
import run.ostrom.server.mcprelay.domain.InvalidMcpServerException
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpOAuthGrant
import run.ostrom.server.mcprelay.domain.McpOAuthSettings
import run.ostrom.server.mcprelay.domain.McpRules
import run.ostrom.server.mcprelay.domain.McpServer
import run.ostrom.server.mcprelay.domain.McpSharing
import run.ostrom.server.mcprelay.domain.McpTransport
import run.ostrom.server.mcprelay.domain.OstromMcpServers
import run.ostrom.server.mcprelay.domain.PolicyEffect
import run.ostrom.server.mcprelay.domain.StdioLauncher
import run.ostrom.server.mcprelay.domain.StdioSpec
import run.ostrom.server.mcprelay.domain.ToolPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

/** What an admin may declare: every rule refuses on its own, and a valid declaration passes. */
class McpRulesTest {
    private val http = Relay.server()
    private val secret = Uuid.random()
    private val stdio = Relay.server("mysql", transport = McpTransport.STDIO).copy(
        stdio = StdioSpec(
            StdioLauncher.PYPI,
            "mcp-mysql==1.2.0",
            listOf("--dsn", "\${MYSQL_DSN}"),
            mapOf("MYSQL_MODE" to "ro"),
            mapOf("MYSQL_DSN" to secret),
        ),
    )

    private fun refused(server: McpServer) {
        assertFailsWith<InvalidMcpServerException>(server.toString()) { McpRules.requireServer(server) }
    }

    private fun McpServer.withStdio(change: StdioSpec.() -> StdioSpec) = copy(stdio = requireNotNull(stdio).change())

    @Test
    fun validServersPass() {
        McpRules.requireServer(http)
        McpRules.requireServer(http.copy(credentialHeader = "X-Api-Key"))
        McpRules.requireServer(stdio)
        McpRules.requireServer(
            stdio.withStdio {
                copy(launcher = StdioLauncher.NPM, packageName = "@scope/server-mysql@1.2.3-beta.1", args = emptyList())
            },
        )
    }

    @Test
    fun aServerNameIsShortLowerCaseAndNotReserved() {
        refused(http.copy(name = "Grafana"))
        refused(http.copy(name = "settings"))
        refused(http.copy(name = "a".repeat(65)))
    }

    @Test
    fun ostromIsOstromsOwnServerWhateverItsCaseAndSpaces() {
        // The relay of `ostrom claude` serves `ostrom` itself (the waits): an org server of that name is never reached.
        val spellings = mapOf(
            "ostrom" to "`ostrom` as `ostrom`",
            "OSTROM" to "`ostrom` as `ostrom`",
            " Ostrom " to "`ostrom` as `ostrom`",
            "ostrom\t" to "`ostrom` as `ostrom`",
            // Every session package declares it too, and the launcher labels `workflow` `ostrom-workflow`.
            "ostrom-workflow" to "`ostrom-workflow` as `ostrom-workflow`",
            "Ostrom-Workflow" to "`ostrom-workflow` as `ostrom-workflow`",
            "workflow" to "`workflow` as `ostrom-workflow`",
        )
        for ((name, seen) in spellings) {
            val refused = assertFailsWith<InvalidMcpServerException>(name) {
                McpRules.requireServer(http.copy(name = name))
            }
            assertEquals(
                "Agents would see $seen, Ostrom's own MCP server, which every agent already has: choose another name.",
                refused.message,
            )
        }
        for (name in listOf("ostrom-docs", "ostrom.workflow", "workflows", "docs")) {
            McpRules.requireServer(http.copy(name = name))
        }
        assertEquals("ostrom-a_b", OstromMcpServers.labelOf("a.b"))
    }

    @Test
    fun aCredentialHeaderIsWellFormedAndNotAProtocolHeader() {
        refused(http.copy(credentialHeader = "X Api"))
        refused(http.copy(credentialHeader = "Cookie"))
    }

    @Test
    fun anHttpServerHasAnHttpsUrlWithoutSpacesAndNoCommand() {
        refused(http.copy(url = null))
        refused(http.copy(url = "http://mcp.example.com"))
        refused(http.copy(url = "https://" + "a".repeat(2048)))
        refused(http.copy(url = "https://mcp.example.com/a b"))
        refused(http.copy(url = "https://mcp.example.com/a\u0007"))
        refused(http.copy(stdio = stdio.stdio))
    }

    @Test
    fun aStdioServerHasACommandAndNeitherUrlNorSharedCredentialNorHeader() {
        refused(stdio.copy(stdio = null))
        refused(stdio.copy(url = "https://mcp.example.com"))
        refused(stdio.copy(credentialSecretId = secret))
        refused(stdio.copy(credentialHeader = "X-Api-Key"))
    }

    @Test
    fun aPackageIsPinnedAndItsArgumentsAreBounded() {
        refused(stdio.withStdio { copy(packageName = "mcp-mysql") })
        refused(stdio.withStdio { copy(launcher = StdioLauncher.NPM, packageName = "server-mysql@latest") })
        refused(stdio.withStdio { copy(args = List(33) { "a" }) })
        refused(stdio.withStdio { copy(args = listOf("a".repeat(513))) })
        refused(stdio.withStdio { copy(args = listOf("a\nb")) })
        refused(stdio.withStdio { copy(args = listOf("\${OTHER}")) })
    }

    @Test
    fun variablesAreFewWellNamedNotReservedAndEitherVisibleOrSecret() {
        refused(stdio.withStdio { copy(env = (1..48).associate { "V$it" to "x" }) })
        refused(stdio.withStdio { copy(env = mapOf("MYSQL_DSN" to "x")) })
        refused(stdio.withStdio { copy(env = mapOf("lower" to "x")) })
        refused(stdio.withStdio { copy(env = mapOf("PATH" to "x")) })
        refused(stdio.withStdio { copy(env = mapOf("LD_PRELOAD" to "x")) })
        // What else steers the loader, a runtime, the shell, Git, SSH and gh, or an agent's tools.
        for (name in listOf(
            "DOTNET_STARTUP_HOOKS", "CLASSPATH", "SHELLOPTS", "ZDOTDIR", "GIT_ASKPASS", "SSH_ASKPASS",
            "GIT_PROXY_COMMAND", "GIT_DIR", "GH_CONFIG_DIR", "RIPGREP_CONFIG_PATH", "BASH_FUNC_X", "GIT_SSL_NO_VERIFY",
            "GIT_ALLOW_PROTOCOL", "GCONV_PATH", "GIT_CONFIG_COUNT", "XDG_CONFIG_HOME", "ANTHROPIC_BASE_URL",
            "CLAUDE_CONFIG_DIR",
            "OPENAI_API_KEY", "CODEX_HOME",
        )) {
            refused(stdio.withStdio { copy(env = mapOf(name to "x")) })
        }
        // What teams set every day stays theirs.
        McpRules.requireServer(
            stdio.withStdio { copy(env = mapOf("GIT_AUTHOR_NAME" to "a", "SSH_KEY_NAME" to "k")) },
        )
        refused(stdio.withStdio { copy(env = mapOf("MODE" to "a".repeat(1025))) })
        refused(stdio.withStdio { copy(env = mapOf("MODE" to "a\u0000")) })
        refused(stdio.withStdio { copy(args = emptyList(), secretEnv = (1..17).associate { "S$it" to secret }) })
    }

    @Test
    fun anAllowlistIsBoundedAndNamesValidTools() {
        McpRules.requirePolicy(ToolPolicy(null))
        McpRules.requirePolicy(ToolPolicy(setOf("query_loki_logs")))
        assertFailsWith<InvalidMcpServerException> { McpRules.requirePolicy(ToolPolicy(setOf("bad tool"))) }
        assertFailsWith<InvalidMcpServerException> {
            McpRules.requirePolicy(ToolPolicy((0..256).map { "t$it" }.toSet()))
        }
    }

    private fun policy(tool: String = "query", message: String = "No.", vararg conditions: ArgumentCondition) =
        ArgumentPolicy(
            Uuid.random(),
            Relay.orgA,
            Uuid.random(),
            tool,
            conditions.toList(),
            PolicyEffect.DENY,
            message,
            Relay.epoch,
        )

    @Test
    fun anArgumentPolicyNamesAToolExplainsItselfAndBoundsItsConditions() {
        McpRules.requireArgumentPolicy(policy(ArgumentPolicy.ANY_TOOL))
        McpRules.requireArgumentPolicy(
            policy(
                "query",
                "No.",
                ArgumentCondition("db", ConditionOperator.EXISTS),
                ArgumentCondition("db", ConditionOperator.MATCHES, "^prod"),
            ),
        )
        val refusals = listOf(
            policy("bad tool"),
            policy(message = " "),
            policy(message = "a".repeat(501)),
            policy("q", "No.", *Array(17) { ArgumentCondition("db", ConditionOperator.EXISTS) }),
            policy("q", "No.", ArgumentCondition(" ", ConditionOperator.EXISTS)),
            policy("q", "No.", ArgumentCondition("a".repeat(257), ConditionOperator.EXISTS)),
            policy("q", "No.", ArgumentCondition("db", ConditionOperator.EQUALS)),
            policy("q", "No.", ArgumentCondition("db", ConditionOperator.EQUALS, "a".repeat(1025))),
            policy("q", "No.", ArgumentCondition("db", ConditionOperator.MATCHES, "(a+)+")),
        )
        for (refused in refusals) {
            assertFailsWith<InvalidMcpServerException>(refused.toString()) { McpRules.requireArgumentPolicy(refused) }
        }
    }

    @Test
    fun thePrefixIsShortAndLowerCaseAndNamesTheAgentsServer() {
        McpRules.requirePrefix("teamcode")
        assertFailsWith<InvalidMcpServerException> { McpRules.requirePrefix("Team") }
        assertEquals("ostrom-grafana_ro", McpRules.agentName("ostrom", "grafana.ro"))
    }

    @Test
    fun anOAuthSetupHoldsOnlyWhatItsGrantUses() {
        val code = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE)
        val signIn = http.copy(oauth = code)
        McpRules.requireServer(signIn)
        McpRules.requireServer(
            signIn.copy(
                oauth = code.copy(
                    clientId = "client",
                    clientSecretId = secret,
                    scope = "a b",
                    clientAuth = McpClientAuth.CLIENT_SECRET_POST,
                ),
            ),
        )
        McpRules.requireServer(signIn.copy(oauth = code.copy(clientId = "public", clientAuth = McpClientAuth.NONE)))
        refused(signIn.copy(credentialHeader = "X-Api-Key"))
        refused(signIn.copy(credentialSecretId = secret))
        refused(signIn.copy(oauth = code.copy(clientId = "with space")))
        refused(signIn.copy(oauth = code.copy(scope = "bad\"scope")))
        refused(signIn.copy(oauth = code.copy(clientSecretId = secret)))
        refused(
            signIn.copy(oauth = code.copy(clientId = "c", clientSecretId = secret, clientAuth = McpClientAuth.NONE)),
        )
        refused(signIn.copy(oauth = code.copy(clientId = "c", clientAuth = McpClientAuth.CLIENT_SECRET_BASIC)))
        refused(signIn.copy(oauth = code.copy(tokenEndpoint = "https://auth.example.com/token")))
        refused(stdio.copy(oauth = code))

        val service = McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, "client", secret)
        val account = http.copy(sharing = McpSharing.SHARED, oauth = service)
        McpRules.requireServer(account)
        McpRules.requireServer(account.copy(oauth = service.copy(tokenEndpoint = "https://auth.example.com/token")))
        refused(account.copy(sharing = McpSharing.PER_MEMBER))
        refused(account.copy(oauth = service.copy(clientSecretId = null)))
        refused(account.copy(oauth = service.copy(clientId = null, clientSecretId = null)))
        refused(account.copy(oauth = service.copy(tokenEndpoint = "http://auth.example.com/token")))
        refused(account.copy(oauth = service.copy(tokenEndpoint = "https://auth.example.com/" + "t".repeat(2048))))
        refused(account.copy(oauth = service.copy(tokenEndpoint = "https://auth.example.com/a b")))
        refused(account.copy(oauth = service.copy(tokenEndpoint = "https://auth.example.com/\u0001")))
    }
}

