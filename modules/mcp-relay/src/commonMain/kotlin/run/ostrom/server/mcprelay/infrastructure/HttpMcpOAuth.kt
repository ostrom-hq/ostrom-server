// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.mcprelay.infrastructure

import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.mcprelay.domain.McpAuthorizationServer
import run.ostrom.server.mcprelay.domain.McpBearerChallenge
import run.ostrom.server.mcprelay.domain.McpClientAuth
import run.ostrom.server.mcprelay.domain.McpClientRegistration
import run.ostrom.server.mcprelay.domain.McpOAuthClient
import run.ostrom.server.mcprelay.domain.McpOAuthException
import run.ostrom.server.mcprelay.domain.McpOAuthPort
import run.ostrom.server.mcprelay.domain.McpOAuthService
import run.ostrom.server.mcprelay.domain.McpOAuthTokens
import run.ostrom.server.mcprelay.domain.McpResourceDiscovery
import run.ostrom.server.mcprelay.domain.McpTokenResult
import run.ostrom.server.mcprelay.domain.RelayMcpMessageUseCaseImpl
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.URLParserException
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.discard
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Parses the Bearer challenges of `WWW-Authenticate` headers (RFC 6750 3, RFC 9728 5.1): `error`, `scope` and
 * `resource_metadata` of the first Bearer challenge. Values longer than 2048 characters are dropped.
 */
object BearerChallenges {
    /**
     * Parses them.
     *
     * @param status The refusal's status.
     * @param headers The `WWW-Authenticate` values.
     */
    fun parse(status: Int, headers: List<String>): McpBearerChallenge {
        for (header in headers) {
            val params = bearerParams(header) ?: continue
            return McpBearerChallenge(status, params["error"], params["scope"], params["resource_metadata"])
        }
        return McpBearerChallenge(status, null, null, null)
    }

    /** The parameters of the Bearer challenge in one header value, or null without one. */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements") // A small tokenizer.
    private fun bearerParams(header: String): Map<String, String>? {
        var index = 0
        var inBearer = false
        val params = mutableMapOf<String, String>()
        fun separator(c: Char) = c == ' ' || c == '\t' || c == ','
        while (index < header.length) {
            while (index < header.length && separator(header[index])) index++
            val start = index
            while (index < header.length && header[index] !in TOKEN_END) index++
            val token = header.substring(start, index)
            if (token.isEmpty()) {
                index++
                continue
            }
            val afterToken = index
            while (index < header.length && header[index] == ' ') index++
            val isParam = index < header.length && header[index] == '=' &&
                !(index + 1 < header.length && header[index + 1] == '=')
            if (isParam) {
                // An auth-param of the current challenge.
                index++
                while (index < header.length && header[index] == ' ') index++
                val value = StringBuilder()
                if (index < header.length && header[index] == '"') {
                    index++
                    while (index < header.length && header[index] != '"') {
                        if (header[index] == '\\' && index + 1 < header.length) index++
                        value.append(header[index])
                        index++
                    }
                    index++
                } else {
                    while (index < header.length && header[index] != ',' && header[index] != ' ') {
                        value.append(header[index])
                        index++
                    }
                }
                if (inBearer && value.length <= MAX_VALUE) params.getOrPut(token.lowercase()) { value.toString() }
            } else {
                // A new challenge: its scheme.
                index = afterToken
                if (inBearer) return params
                inBearer = token.equals("Bearer", ignoreCase = true)
            }
        }
        return if (inBearer) params else null
    }

    private const val MAX_VALUE = 2048
    private const val TOKEN_END = " =,"
}

/**
 * The OAuth network side of the MCP relay (docs/mcp-oauth.md): discovery (RFC 9728, RFC 8414, OpenID Connect),
 * dynamic registration (RFC 7591), token requests (RFC 6749, with `resource` from RFC 8707) and revocation (RFC 7009).
 * Every URL must be HTTPS and pass [guard]; [http] is the relay's upstream client, whose pinned resolution checks the
 * address it dials (no DNS rebinding) and which follows no redirect. Answers are bounded to 64 KiB, each exchange to
 * [timeout], and no response body ever reaches an error message or a log.
 *
 * @param http The upstream client.
 * @param guard Refuses private destinations.
 * @param clock The time an `expires_in` counts from.
 * @param timeout The longest one exchange may take.
 */
@Suppress("TooManyFunctions") // The whole OAuth network side in one adapter, as TeamCode's.
class HttpMcpOAuth(
    private val http: HttpClient,
    private val guard: UpstreamAddressGuard,
    private val clock: Clock = Clock.System,
    private val timeout: Duration = 10.seconds,
) : McpOAuthPort {
    override suspend fun discover(endpoint: String): McpResourceDiscovery {
        val endpointUrl = checked(endpoint, "MCP endpoint")
        val challenge = probe(endpoint)
        val metadataUrl = challenge.resourceMetadata
        val metadata = if (metadataUrl != null) {
            fetchJson(checked(metadataUrl, "resource metadata URL").toString())
        } else {
            wellKnown(endpointUrl, "oauth-protected-resource").firstNotNullOfOrNull { fetchOptional(it) }
        } ?: throw discovery(
            "The MCP server publishes no OAuth protected resource metadata, " +
                "so Ostrom cannot find its authorization server.",
        )
        val resource = metadata.string("resource")
            ?: throw discovery("The MCP server's resource metadata names no resource.")
        if (!covers(resource, checked(resource, "resource"), endpointUrl)) {
            throw discovery("The MCP server's resource metadata is for another resource than its endpoint.")
        }
        val issuer = metadata.strings("authorization_servers").firstOrNull()
            ?: throw discovery("The MCP server's resource metadata names no authorization server.")
        val server = authorizationServer(issuer)
        val challengeScope = challenge.scope?.takeIf { it.isNotBlank() }
        return McpResourceDiscovery(resource, challengeScope, metadata.strings("scopes_supported"), server)
    }

    override suspend fun register(
        server: McpAuthorizationServer,
        redirectUri: String,
        clientName: String,
    ): McpOAuthClient {
        val endpoint = server.registrationEndpoint ?: throw McpOAuthException(
            ErrorKind.CONFLICT,
            "mcp_oauth_client_required",
            "This authorization server does not offer dynamic registration.",
        )
        checked(endpoint, "registration endpoint")
        val methods = server.tokenAuthMethods
        val method = if (methods.isEmpty() || "none" in methods) "none" else McpOAuthService.authFor(true, methods).wire
        val body = buildJsonObject {
            put("client_name", clientName)
            putJsonArray("redirect_uris") { add(redirectUri) }
            putJsonArray("grant_types") {
                add("authorization_code")
                add("refresh_token")
            }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", method)
            // MCP client registration: a remote, browser-redirected client declares itself a web application.
            put("application_type", "web")
        }
        val answer = exchange("registration endpoint") {
            http.preparePost(endpoint) {
                accept(ContentType.Application.Json)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.execute { response ->
                if (response.status != HttpStatusCode.Created && response.status != HttpStatusCode.OK) {
                    response.discard()
                    throw unavailable(
                        "mcp_oauth_registration",
                        "The authorization server refused Ostrom's registration (HTTP ${response.status.value}).",
                    )
                }
                parseObject(readBounded(response))
            }
        }
        val clientId = answer.string("client_id")?.takeIf { it.length in 1..MAX_URL }
            ?: throw unavailable(
                "mcp_oauth_registration",
                "The authorization server's registration answer has no client ID.",
            )
        val secret = answer.string("client_secret")?.takeIf { it.isNotEmpty() }
        val auth = when (secret) {
            null -> McpClientAuth.NONE
            else -> McpClientAuth.of(answer.string("token_endpoint_auth_method").orEmpty())
                ?.takeIf { it != McpClientAuth.NONE } ?: McpOAuthService.authFor(true, methods)
        }
        return McpOAuthClient(clientId, secret, auth, McpClientRegistration.DYNAMIC)
    }

    override suspend fun token(
        tokenEndpoint: String,
        client: McpOAuthClient,
        parameters: Map<String, String>,
    ): McpTokenResult {
        checked(tokenEndpoint, "token endpoint")
        return exchange("token endpoint") {
            http.preparePost(tokenEndpoint) { authenticated(client, parameters) }.execute { response ->
                val status = response.status
                when (status) {
                    HttpStatusCode.OK -> McpTokenResult.Issued(tokens(parseObject(readBounded(response))))
                    // An OAuth error answer (RFC 6749 5.2): only its code is kept, never its description.
                    HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized -> {
                        val error = try {
                            parseObject(readBounded(response)).string("error")
                        } catch (_: McpOAuthException) {
                            null
                        }
                        val code = if (error == null) "invalid_request" else McpOAuthService.errorCode(error)
                        McpTokenResult.Rejected(code)
                    }
                    else -> {
                        response.discard()
                        throw unavailable(
                            UNREACHABLE,
                            "The authorization server's token endpoint answered HTTP ${status.value}.",
                        )
                    }
                }
            }
        }
    }

    override suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String) {
        try {
            checked(revocationEndpoint, "revocation endpoint")
            withTimeoutOrNull(timeout) {
                http.preparePost(revocationEndpoint) {
                    authenticated(client, mapOf("token" to token, "token_type_hint" to hint))
                }.execute { it.discard() }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Best effort: the tokens are no longer stored.
        }
    }

    /** An unauthenticated `initialize`: an OAuth-protected server answers 401 with its Bearer challenge. */
    private suspend fun probe(endpoint: String): McpBearerChallenge = exchange("MCP endpoint") {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", RelayMcpMessageUseCaseImpl.PROTOCOL_VERSIONS.first())
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "ostrom-relay")
                    put("version", "oauth-discovery")
                }
            }
        }
        http.preparePost(endpoint) {
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }.execute { response ->
            val headers = response.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty()
            val challenge = BearerChallenges.parse(response.status.value, headers)
            response.discard()
            challenge
        }
    }

    /** RFC 8414 3.1 then OpenID Connect discovery, in the MCP specification's order; the issuer must match exactly. */
    @Suppress("ThrowsCount") // Each unusable metadata document is its own refusal.
    private suspend fun authorizationServer(issuer: String): McpAuthorizationServer {
        val url = checked(issuer, "authorization server")
        if ('?' in issuer || '#' in issuer) {
            throw discovery("The authorization server's issuer is not a valid issuer URL.")
        }
        val base = origin(url)
        val path = url.encodedPath.trimEnd('/')
        val candidates = if (path.isEmpty()) {
            listOf("$base/.well-known/oauth-authorization-server", "$base/.well-known/openid-configuration")
        } else {
            listOf(
                "$base/.well-known/oauth-authorization-server$path",
                "$base/.well-known/openid-configuration$path",
                "$base$path/.well-known/openid-configuration",
            )
        }
        val metadata = candidates.firstNotNullOfOrNull { fetchOptional(it) }
            ?: throw discovery("The authorization server publishes no metadata Ostrom can read.")
        if (metadata.string("issuer") != issuer) {
            throw discovery("The authorization server's metadata names another issuer.")
        }
        suspend fun endpoint(name: String) = metadata.string(name)?.also { checked(it, name.replace('_', ' ')) }
        val tokenEndpoint = endpoint("token_endpoint")
            ?: throw discovery("The authorization server publishes no token endpoint.")
        return McpAuthorizationServer(
            issuer, endpoint("authorization_endpoint"), tokenEndpoint, endpoint("registration_endpoint"),
            endpoint("revocation_endpoint"), metadata.strings("scopes_supported"),
            metadata.strings("code_challenge_methods_supported"),
            metadata.strings("token_endpoint_auth_methods_supported"),
            (metadata["client_id_metadata_document_supported"] as? JsonPrimitive)?.booleanOrNull == true,
            (metadata["authorization_response_iss_parameter_supported"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }

    private fun tokens(answer: JsonObject): McpOAuthTokens {
        val access = answer.string("access_token")?.takeIf { it.isNotEmpty() && it.length <= MAX_TOKEN }
            ?: throw unavailable("mcp_oauth_token", "The authorization server's token answer has no access token.")
        val type = answer.string("token_type")
        if (type != null && !type.equals("Bearer", ignoreCase = true)) {
            throw unavailable(
                "mcp_oauth_token",
                "The authorization server issued a token type Ostrom cannot send (${type.take(TYPE_SHOWN)}).",
            )
        }
        val expiresIn = (answer["expires_in"] as? JsonPrimitive)?.longOrNull
            ?.takeIf { it > 0 }
        return McpOAuthTokens(
            access,
            answer.string("refresh_token")?.takeIf { it.isNotEmpty() && it.length <= MAX_TOKEN },
            expiresIn?.let { clock.now() + minOf(it, MAX_EXPIRES_IN_SECONDS).seconds },
            answer.string("scope"),
        )
    }

    /**
     * RFC 6749 2.3.1: Basic with form-encoded credentials, or the ID and secret in the body; a public client its ID.
     */
    private fun HttpRequestBuilder.authenticated(client: McpOAuthClient, parameters: Map<String, String>) {
        accept(ContentType.Application.Json)
        val secret = client.secret
        val form = Parameters.build {
            parameters.forEach { (name, value) -> append(name, value) }
            when {
                secret == null || client.auth == McpClientAuth.NONE -> append("client_id", client.clientId)
                client.auth == McpClientAuth.CLIENT_SECRET_POST -> {
                    append("client_id", client.clientId)
                    append("client_secret", secret)
                }
                else -> Unit
            }
        }
        if (secret != null && client.auth == McpClientAuth.CLIENT_SECRET_BASIC) {
            val pair = "${McpOAuthService.formEncode(client.clientId)}:${McpOAuthService.formEncode(secret)}"
            header(HttpHeaders.Authorization, "Basic " + Base64.encode(pair.encodeToByteArray()))
        }
        setBody(FormDataContent(form))
    }

    /** A metadata document; a non-success answer or one that is not a JSON object is refused. */
    private suspend fun fetchJson(url: String): JsonObject {
        checked(url, "metadata URL")
        return exchange("metadata") {
            http.prepareGet(url) { accept(ContentType.Application.Json) }.execute { response ->
                if (!response.status.isSuccess()) {
                    response.discard()
                    throw discovery(
                        "The MCP server's resource metadata could not be read (HTTP ${response.status.value}).",
                    )
                }
                parseObject(readBounded(response))
            }
        }
    }

    /** A well-known document that may be absent: null for any refusal but an unreachable server. */
    private suspend fun fetchOptional(url: String): JsonObject? = try {
        fetchJson(url)
    } catch (failure: McpOAuthException) {
        if (failure.type == UNREACHABLE) throw failure
        null
    }

    /** RFC 9728 3.1: the well-known URI inserted before the path, then at the root. */
    private fun wellKnown(endpoint: Url, suffix: String): List<String> {
        val base = origin(endpoint)
        val path = endpoint.encodedPath.trimEnd('/')
        return listOfNotNull("$base/.well-known/$suffix$path".takeIf { path.isNotEmpty() }, "$base/.well-known/$suffix")
    }

    /**
     * The resource's origin and a path prefix of the endpoint (on a segment boundary): its tokens are for this server.
     */
    private fun covers(text: String, resource: Url, endpoint: Url): Boolean {
        if (origin(resource) != origin(endpoint) || '?' in text || '#' in text) return false
        val prefix = resource.encodedPath.trimEnd('/')
        val path = endpoint.encodedPath.trimEnd('/')
        return prefix.isEmpty() || path == prefix || path.startsWith("$prefix/")
    }

    private fun origin(url: Url) = "${url.protocol.name}://${url.host.lowercase()}:${url.port}"

    @Suppress("ThrowsCount") // Unparsable, not HTTPS, or private: three different answers.
    private fun checked(url: String, what: String): Url {
        val parsed = try {
            Url(url)
        } catch (_: URLParserException) {
            throw discovery("The $what is not a valid URL.")
        }
        val shape = url.length <= MAX_URL && url.startsWith("https://") && parsed.user == null &&
            url.none { it.isWhitespace() || it.isISOControl() }
        if (!shape) throw discovery("The $what must be an HTTPS URL.")
        if (!guard.allows(url)) throw discovery("The $what resolves to a private or reserved address.")
        return parsed
    }

    /** Bounds one exchange in time and turns network failures into a 503 that names only [what]. */
    private suspend fun <T> exchange(what: String, block: suspend () -> T): T = try {
        val held = withTimeoutOrNull(timeout) { Holder(block()) }
            ?: throw unavailable(UNREACHABLE, "The $what did not answer in time.")
        held.value
    } catch (failure: McpOAuthException) {
        throw failure
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        throw unavailable(UNREACHABLE, "The $what could not be reached.")
    }

    private class Holder<T>(val value: T)

    private suspend fun readBounded(response: HttpResponse): String {
        val bytes = response.bodyAsChannel().readRemaining(MAX_BYTES + 1L).readByteArray()
        if (bytes.size > MAX_BYTES) throw discovery("An authorization answer exceeds Ostrom's limit.")
        return bytes.decodeToString()
    }

    private suspend fun HttpResponse.discard() {
        bodyAsChannel().discard(MAX_BYTES.toLong())
    }

    private fun parseObject(text: String): JsonObject = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: throw discovery("An authorization answer is not a JSON object.")

    private fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.strings(name: String) =
        (this[name] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()

    private fun discovery(message: String) = unavailable("mcp_oauth_discovery", message)

    private fun unavailable(type: String, message: String) = McpOAuthException(ErrorKind.UNAVAILABLE, type, message)
}

private const val MAX_BYTES = 64 * 1024
private const val UNREACHABLE = "mcp_oauth_unreachable"
private const val MAX_URL = 2048
private const val MAX_TOKEN = 16_384
private const val TYPE_SHOWN = 40

/** A year: longer lifetimes are read as this, so arithmetic never overflows. */
private const val MAX_EXPIRES_IN_SECONDS = 365L * 24 * 3600
