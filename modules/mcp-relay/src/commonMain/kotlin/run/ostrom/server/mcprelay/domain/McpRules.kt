// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.domain

import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.kernel.text.SafePattern

/** Validation of what an admin declares; the MCP host checks the stdio rules again. */
@Suppress("TooManyFunctions") // One check per part of a declaration, as TeamCode's.
object McpRules {
    /** The most team servers per org. */
    const val MAX_SERVERS: Int = 64

    /** The most personal servers per member (TeamCode's 20 personal variants). */
    const val MAX_PERSONAL_SERVERS: Int = 20

    /** The most personal servers an administrator's review lists. */
    const val MAX_PERSONAL_LISTED: Int = 500

    /** The most servers one member reaches: every team server and their own. */
    const val MAX_REACHED: Int = MAX_SERVERS + MAX_PERSONAL_SERVERS

    /** The most tools listed per server and allowlisted per assignment. */
    const val MAX_TOOLS: Int = 256

    /** Names kept for the routes next to `POST /api/v1/mcp/{server}`. */
    val RESERVED_NAMES: Set<String> = setOf("servers", "settings", "calls", "usage", "hosted", "connections", "oauth")

    /** The most argument policies per server. */
    const val MAX_POLICIES: Int = 64

    private const val MAX_URL = 2048

    /** A client identifier: printable ASCII without spaces (RFC 6749 VSCHAR), at most 2048 (a metadata URL). */
    private val clientIdPattern = Regex("[\\x21-\\x7E]{1,2048}")
    private const val MAX_ARGS = 32
    private const val MAX_ARG = 512
    private const val MAX_VARIABLES = 48
    private const val MAX_SECRET_VARIABLES = 16
    private const val MAX_VALUE = 1024
    private const val MAX_CONDITIONS = 16
    private const val MAX_MESSAGE = 500
    private const val MAX_PATH = 256

    private val serverName = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val toolName = Regex("[A-Za-z0-9_.-]{1,128}")
    private val prefix = Regex("[a-z0-9][a-z0-9_-]{0,31}")
    private val variable = Regex("[A-Z][A-Z0-9_]{0,63}")
    private val npmPackage =
        Regex("(@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*@\\d+\\.\\d+\\.\\d+([-+][0-9A-Za-z.+-]+)?")
    private val pypiPackage = Regex("[A-Za-z0-9][A-Za-z0-9._-]*(\\[[A-Za-z0-9,._-]+])?==\\d+(\\.\\d+)*([a-z0-9.+-]*)")
    private val secretReference = Regex("\\$\\{([A-Z0-9_]+)}")
    private val headerName = Regex("[A-Za-z0-9-]{1,64}")
    private val forbiddenHeaders = setOf(
        "host",
        "cookie",
        "content-length",
        "content-type",
        "mcp-session-id",
        "mcp-protocol-version",
        "transfer-encoding",
        "connection",
    )
    private val reservedPrefixes = listOf(
        "LD_", "OSTROM_", "TEAMCODE_", "NPM_CONFIG_", "UV_", "PIP_", "NODE_", "PYTHON", "COREPACK_", "SSL", "CURL_",
        "DYLD_",
        // The server's environment variants refuse these too (EnvironmentRules); `BASH_FUNC_` names an exported shell
        // function.
        "ANTHROPIC_", "CLAUDE_", "OPENAI_", "CODEX_", "XDG_", "GIT_CONFIG_", "BASH_FUNC_",
    )
    private val reservedNames = setOf(
        "PATH", "HOME", "TMPDIR", "LANG", "SHELL", "USER", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "ALL_PROXY",
        "GLIBC_TUNABLES", "REQUESTS_CA_BUNDLE",
        // The server's further names (EnvironmentRules): the loader and the runtimes, the shell, Git, SSH and gh, an
        // agent's tools. The MCP host refuses the same, and at least what the server refuses.
        "ELECTRON_RUN_AS_NODE", "PERL5DB", "CLASSPATH", "DOTNET_STARTUP_HOOKS", "CORECLR_PROFILER",
        "CORECLR_PROFILER_PATH", "CORECLR_ENABLE_PROFILING", "GCONV_PATH", "OLDPWD", "SHELLOPTS", "BASHOPTS", "CDPATH",
        "GLOBIGNORE", "PS4", "ZDOTDIR", "GIT_TERMINAL_PROMPT", "GH_CONFIG_DIR", "GIT_ASKPASS", "SSH_ASKPASS",
        "GIT_PROXY_COMMAND", "GIT_EXTERNAL_DIFF", "GIT_PAGER", "GIT_EDITOR", "GIT_SEQUENCE_EDITOR", "GIT_TEMPLATE_DIR",
        "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES",
        "GIT_COMMON_DIR", "RIPGREP_CONFIG_PATH", "GIT_SSL_NO_VERIFY", "GIT_SSL_CAINFO", "GIT_SSL_CAPATH",
        "GIT_ALLOW_PROTOCOL", "GIT_SSH", "GIT_SSH_COMMAND", "GIT_EXEC_PATH", "GIT_CONFIG_GLOBAL", "IFS", "ENV",
        "BASH_ENV", "PROMPT_COMMAND", "LOGNAME", "PWD", "TMP", "TEMP", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS", "PERL5OPT", "PERL5LIB", "RUBYOPT", "RUBYLIB", "SSL_CERT_FILE", "SSL_CERT_DIR",
        "NODE_EXTRA_CA_CERTS", "CURL_CA_BUNDLE", "SSLKEYLOGFILE",
    )
    private val valueless = setOf(ConditionOperator.EXISTS, ConditionOperator.ABSENT)

    /** Whether a tool name is one the relay serves (upstream tools with other names are skipped). */
    fun isToolName(name: String): Boolean = toolName.matches(name)

    /**
     * Checks a server definition.
     *
     * @throws InvalidMcpServerException On the first broken rule.
     */
    fun requireServer(server: McpServer) {
        rule(
            !OstromMcpServers.isOwn(server.name),
            "Agents would see `${server.name.trim().lowercase()}` as `${OstromMcpServers.labelOf(server.name)}`, " +
                "Ostrom's own MCP server, which every agent already has: choose another name.",
        )
        rule(
            serverName.matches(server.name) && server.name !in RESERVED_NAMES,
            "A server name is 1 to 64 characters of a-z 0-9 . _ - and starts with a letter or digit (not `servers`).",
        )
        server.credentialHeader?.let {
            rule(headerName.matches(it) && it.lowercase() !in forbiddenHeaders, "The credential header is not allowed.")
        }
        when (server.transport) {
            McpTransport.HTTP -> requireHttp(server)
            McpTransport.STDIO -> requireStdioServer(server)
        }
    }

    private fun requireHttp(server: McpServer) {
        val url = server.url ?: invalid("An HTTP server needs its URL.")
        val wellFormed = url.startsWith("https://") && url.length <= MAX_URL
        rule(
            wellFormed &&
                url.none {
                    it.isWhitespace() || it.isISOControl()
                },
            "An HTTP server URL starts with https:// and has at most $MAX_URL characters.",
        )
        rule(server.stdio == null, "An HTTP server has no command.")
        server.oauth?.let { requireOAuth(server, it) }
    }

    /** TeamCode's `validateOAuth` (docs/mcp-oauth.md): what an OAuth setup may hold. */
    @Suppress("CyclomaticComplexMethod") // One rule per line, as TeamCode's.
    private fun requireOAuth(server: McpServer, oauth: McpOAuthSettings) {
        val hasSecret = oauth.clientSecretId != null
        rule(
            server.credentialHeader == null && server.credentialSecretId == null,
            "An OAuth MCP server receives its token in the Authorization header: remove its credential and header.",
        )
        oauth.clientId?.let {
            rule(clientIdPattern.matches(it), "Use a client ID of printable characters without spaces (at most 2048).")
        }
        oauth.scope?.let {
            rule(
                McpOAuthService.isScope(it),
                "Write scopes as space-separated OAuth scope tokens (at most 1024 characters).",
            )
        }
        rule(
            !hasSecret || oauth.clientId != null,
            "A client secret belongs to a client ID: enter both, or neither to let Ostrom register itself.",
        )
        rule(
            !(oauth.clientAuth == McpClientAuth.NONE && hasSecret),
            "A client that authenticates with none has no secret.",
        )
        rule(
            oauth.clientAuth == null || oauth.clientAuth == McpClientAuth.NONE || hasSecret,
            "${oauth.clientAuth?.wire} needs the client secret.",
        )
        when (oauth.grant) {
            McpOAuthGrant.AUTHORIZATION_CODE -> rule(
                oauth.tokenEndpoint == null,
                "The token endpoint of a sign-in flow is discovered from the MCP server.",
            )
            McpOAuthGrant.CLIENT_CREDENTIALS -> {
                rule(
                    server.sharing == McpSharing.SHARED,
                    "A service account is one identity for everyone assigned: use the shared scope.",
                )
                // With a secret, the rules above already refuse `none`.
                rule(oauth.clientId != null && hasSecret, "Client credentials need the client ID and its secret.")
                oauth.tokenEndpoint?.let {
                    rule(
                        it.startsWith("https://") && it.length <= MAX_URL &&
                            it.none { c -> c.isWhitespace() || c.isISOControl() },
                        "The token endpoint starts with https:// and has at most $MAX_URL characters.",
                    )
                }
            }
        }
    }

    private fun requireStdioServer(server: McpServer) {
        val spec = server.stdio ?: invalid("A stdio server needs its command.")
        rule(server.oauth == null, "OAuth applies to remote HTTPS MCP servers only.")
        rule(
            server.url == null && server.credentialSecretId == null && server.credentialHeader == null,
            "A stdio server takes its credentials as secret variables, not a URL or header.",
        )
        requireStdio(spec)
    }

    private fun requireStdio(spec: StdioSpec) {
        val pinned = when (spec.launcher) {
            StdioLauncher.NPM -> npmPackage.matches(spec.packageName)
            StdioLauncher.PYPI -> pypiPackage.matches(spec.packageName)
        }
        rule(pinned, "The package is pinned to one exact version (name@1.2.3 for npm, name==1.2.3 for PyPI).")
        rule(
            spec.args.size <= MAX_ARGS &&
                spec.args.none {
                    it.length > MAX_ARG || it.any(Char::isISOControl)
                },
            "At most $MAX_ARGS arguments of at most $MAX_ARG characters, without control characters.",
        )
        requireVariables(spec)
        for (reference in secretReference.findAll(spec.args.joinToString(" "))) {
            val name = reference.groupValues[1]
            rule(name in spec.secretEnv, "\${$name} must name a secret variable.")
        }
    }

    private fun requireVariables(spec: StdioSpec) {
        rule(spec.env.size + spec.secretEnv.size <= MAX_VARIABLES, "At most $MAX_VARIABLES variables.")
        rule(spec.env.keys.none { it in spec.secretEnv.keys }, "A variable is either visible or secret.")
        for (name in spec.env.keys + spec.secretEnv.keys) {
            rule(
                variable.matches(name) &&
                    name !in reservedNames &&
                    reservedPrefixes.none {
                        name.startsWith(it)
                    },
                "The variable $name is not allowed.",
            )
        }
        rule(
            spec.env.values.none {
                it.length > MAX_VALUE || '\u0000' in it
            },
            "A variable value has at most $MAX_VALUE characters, without NUL.",
        )
        rule(spec.secretEnv.size <= MAX_SECRET_VARIABLES, "At most $MAX_SECRET_VARIABLES secret variables.")
    }

    /**
     * Checks an allowlist.
     *
     * @throws InvalidMcpServerException When it is too long or names an invalid tool.
     */
    fun requirePolicy(policy: ToolPolicy) {
        val tools = policy.tools.orEmpty()
        rule(
            tools.size <= MAX_TOOLS &&
                tools.all {
                    isToolName(it)
                },
            "An allowlist has at most $MAX_TOOLS valid tool names.",
        )
    }

    /**
     * Checks an argument policy.
     *
     * @throws InvalidMcpServerException On the first broken rule.
     */
    fun requireArgumentPolicy(policy: ArgumentPolicy) {
        rule(policy.tool == ArgumentPolicy.ANY_TOOL || isToolName(policy.tool), "The policy names an invalid tool.")
        rule(policy.conditions.size <= MAX_CONDITIONS, "At most $MAX_CONDITIONS conditions per policy.")
        rule(
            policy.message.isNotBlank() && policy.message.length <= MAX_MESSAGE,
            "A policy explains itself in 1 to $MAX_MESSAGE characters.",
        )
        for (condition in policy.conditions) {
            rule(
                condition.path.isNotBlank() && condition.path.length <= MAX_PATH,
                "A condition path has 1 to $MAX_PATH characters.",
            )
            if (condition.operator in valueless) continue
            val value = condition.value
            if (value == null || value.length > MAX_VALUE) {
                invalid("This condition needs a value of at most $MAX_VALUE characters.")
            }
            rule(
                condition.operator != ConditionOperator.MATCHES || SafePattern.isSafe(value),
                "A pattern may not repeat a group that repeats or alternates, refer back to a group, nor repeat " +
                    "without bound more than twice (it could run for minutes).",
            )
        }
    }

    /**
     * Checks the agent prefix.
     *
     * @throws InvalidMcpServerException When it is not 1 to 32 characters of a-z 0-9 _ -.
     */
    fun requirePrefix(value: String) {
        rule(
            prefix.matches(value),
            "The prefix is 1 to 32 characters of a-z 0-9 _ - and starts with a letter or digit.",
        )
    }

    /**
     * The name the agent gives a server: `<prefix>-<server>`, with `.` replaced since agents refuse it.
     *
     * @param prefix The org's prefix.
     * @param server The server name.
     */
    fun agentName(prefix: String, server: String): String = "$prefix-${server.replace('.', '_')}"
}

/** Refuses with [message] unless [holds]. */
private fun rule(holds: Boolean, message: String) {
    if (!holds) invalid(message)
}

private fun invalid(message: String): Nothing = throw InvalidMcpServerException(message)

/** A malformed server, assignment, policy or setting. */
class InvalidMcpServerException(message: String) : OstromException(ErrorKind.INVALID_REQUEST, message)

/** No server with this id in the org. */
class McpServerNotFoundException : OstromException(ErrorKind.NOT_FOUND, "MCP server not found.")

/** The org already has a server with this name, or one the agent would see under the same name. */
class McpServerNameTakenException(message: String = "An MCP server with this name already exists.") :
    OstromException(ErrorKind.CONFLICT, message)

/** The secret named by a server or assignment is not an org secret. */
class McpSecretNotFoundException : OstromException(ErrorKind.INVALID_REQUEST, "The credential names an unknown secret.")

/** A stdio server is declared but no MCP host is configured. */
class McpHostDisabledException :
    OstromException(
        ErrorKind.CONFLICT,
        "No MCP host is configured on this server (OSTROM_MCP_HOST_URL), so it cannot run a stdio server.",
    )

/** A member's personal server: an administrator may review, promote or delete it, never change or assign it. */
class McpServerPersonalException :
    OstromException(
        ErrorKind.CONFLICT,
        "This MCP server is a member's own: promote it before changing or assigning it.",
        "mcp_server_personal",
    )

/** Too many servers: [limit] personal ones per member, or the team's when a promotion would exceed it. */
class McpServerLimitException(message: String) : OstromException(ErrorKind.CONFLICT, message, "mcp_server_limit")

/** A member declared a hosted stdio server while the team's `memberHostedMcp` setting is off. */
class McpHostedNotAllowedException :
    OstromException(
        ErrorKind.FORBIDDEN,
        "Members may not declare a hosted MCP command here: an administrator allows it in the MCP settings.",
        "hosted_not_allowed",
    )

/** A member's server that cannot become a team server as it is. */
class McpServerNotPromotedException(reason: String) :
    OstromException(ErrorKind.CONFLICT, "This MCP server is not promoted. $reason")
