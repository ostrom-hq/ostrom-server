// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import run.ostrom.core.api.models.CloudSessionScopes
import run.ostrom.server.kernel.auth.authenticated
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.kernel.http.bodyLimit
import run.ostrom.server.kernel.launches.LaunchLabelRules
import run.ostrom.server.runners.domain.CloudEnvironmentRules
import run.ostrom.server.runners.domain.CloudSession
import run.ostrom.server.runners.domain.SessionKind
import run.ostrom.server.runners.domain.SessionState
import run.ostrom.server.runners.domain.WorkspaceDeletion
import run.ostrom.server.runners.domain.CloudSessionNotFoundException
import run.ostrom.server.runners.domain.GitHubOwnerOnlyException
import run.ostrom.server.runners.domain.CreateCloudSessionPayload
import run.ostrom.server.runners.domain.InvalidCloudSessionRequestException
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.RepositorySpec
import run.ostrom.server.runners.domain.RunnerEnvironmentUseCase
import run.ostrom.server.runners.domain.RunnerExecutionRequest
import run.ostrom.server.runners.domain.RunnerGitHubRequest
import run.ostrom.server.runners.domain.RunnerGitHubToken
import run.ostrom.server.runners.domain.RunnerHeartbeat
import run.ostrom.server.runners.domain.RunnerPreparationNotServedException
import run.ostrom.server.runners.domain.RunnerUnauthenticatedException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The cloud session routes: management under `/api/v1/cloud/sessions` for members, and the runner channel under
 * `/api/v1/cloud/runner`, authenticated by the execution's runner token instead of a member's token.
 *
 * @param dependencies The use cases.
 */
fun Route.cloudSessionsRoutes(dependencies: CloudSessionsRoutesDependencies) = with(dependencies) {
    authenticated {
        get<CloudSessionsApi> { params ->
            when (atMostOnce("scope", params.scope)) {
                null, CloudSessionScopes.OWN -> Unit
                CloudSessionScopes.ORG -> return@get call.respond(directory(call, params))
                else -> throw RemoteSessionRules.invalid("invalid_query", "Use scope=own or scope=org.")
            }
            val caller = orgResolver.callerOf(call.requirePrincipal(), CLOUD_READ)
            val kinds = kinds(params.kind)
            val owner = atMostOnce("owner", params.owner)
            val states = states(params.status)
            val labels = LaunchLabelRules.filter(params.label)
            val before = params.before?.let { parseId(it) }
            val sessions = listCloudSessions(caller, before, params.limit, kinds, owner, states, labels)
            val limit = params.limit ?: DEFAULT_LIMIT
            call.respond(
                CloudSessionsResponse(
                    items = hosts.responses(sessions),
                    next = sessions.lastOrNull()?.let { last -> last.id.toString().takeIf { sessions.size == limit } },
                ),
            )
        }
        creationRoutes(dependencies)
        agentMessageRoutes(dependencies)
        get<CloudSessionsApi.Id> { params ->
            val caller = orgResolver.callerOf(call.requirePrincipal(), CLOUD_READ)
            call.respond(hosts.response(getCloudSession(caller, sessionId(params.id))))
        }
        delete<CloudSessionsApi.Id> { params ->
            val caller = call.cloudActor(orgResolver, resolveActor).ownSessionsOnly()
            val deleted = changeCloudSession.delete(caller, sessionId(params.id))
            call.respond(HttpStatusCode.Accepted, hosts.response(deleted))
        }
        post<CloudSessionsApi.Id.Pause> { params ->
            val caller = call.cloudActor(orgResolver, resolveActor).ownSessionsOnly()
            val paused = changeCloudSession.pause(caller, sessionId(params.parent.id))
            call.respond(HttpStatusCode.Accepted, hosts.response(paused))
        }
        post<CloudSessionsApi.Id.Resume> { params ->
            val caller = call.cloudActor(orgResolver, resolveActor).ownSessionsOnly()
            val resumed = changeCloudSession.resume(caller, sessionId(params.parent.id))
            call.respond(HttpStatusCode.Accepted, hosts.response(resumed))
        }
        bodyLimit(ACCESS_BODY_LIMIT) {
            put<CloudSessionsApi.Id.GitHub> { params ->
                val caller = call.cloudOwner(orgResolver, resolveActor) { GitHubOwnerOnlyException() }
                val request = call.receive<SetCloudSessionGitHubAccessRequest>()
                val id = sessionId(params.parent.id)
                val session = setGitHubAccess(caller, call.requirePrincipal(), id, request.access)
                call.respond(hosts.response(session))
            }
        }
    }
    runnerChannelRoutes(dependencies)
}

/** The runner channel, authenticated by the execution's runner token, checked before the body is read (S2-46). */
private fun Route.runnerChannelRoutes(dependencies: CloudSessionsRoutesDependencies) = with(dependencies) {
    bodyLimit(HEARTBEAT_BODY_LIMIT) {
        post<RunnerHeartbeatApi> {
            val token = call.runnerToken()
            // The token first, the body after (S2-46): an unknown token never makes the server read a byte.
            checkRunnerToken(token)
            val request = call.receive<RunnerHeartbeatRequest>()
            val heartbeat = RunnerHeartbeat(
                sessionId = parseId(request.sessionId),
                epoch = request.epoch,
                ready = request.ready,
                stopped = request.stopped,
                lastModelRequestAt = request.lastModelRequestAt?.let { parseInstant(it) },
                background = request.background,
            )
            val answer = runnerHeartbeat(token, heartbeat)
            call.respond(RunnerHeartbeatResponse(answer.instruction.wire, answer.state.wire))
        }
        // The owner's GitHub token for one Git or `gh` operation: never cached, never logged.
        post<RunnerGitHubApi> {
            val token = call.runnerToken()
            checkRunnerToken(token)
            val request = call.receive<RunnerGitHubTokenRequest>()
            val access = runnerGitHubToken(token, RunnerGitHubRequest(parseId(request.sessionId), request.epoch))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(
                when (access) {
                    is RunnerGitHubToken.Linked ->
                        RunnerGitHubTokenResponse(access.wire, access.token, access.expiresAt?.toString(), access.login)
                    else -> RunnerGitHubTokenResponse(access.wire)
                },
            )
        }
        // The owner's environment variables, resolved on every call: never cached, never logged.
        post<RunnerVariablesApi> {
            val token = call.runnerToken()
            checkRunnerToken(token)
            val request = call.receive<RunnerExecutionBody>()
            val values = runnerVariables(token, RunnerExecutionRequest(parseId(request.sessionId), request.epoch))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(RunnerVariablesResponse(values.variables, values.unavailable, values.secrets, values.oneTime))
        }
        runnerInference?.let { inferenceRoute(dependencies, it) }
    }
    if (runnerEnvironment != null) {
        preparationRoutes(dependencies, runnerEnvironment)
    } else {
        unservedPreparation(dependencies)
    }
}

/**
 * Without the preparation, its routes check the runner's token as the others do, then answer the contract's 404, a
 * JSON error the runner reads as "clone as before".
 */
private fun Route.unservedPreparation(dependencies: CloudSessionsRoutesDependencies) {
    bodyLimit(HEARTBEAT_BODY_LIMIT) {
        post<RunnerEnvironmentApi> {
            dependencies.checkRunnerToken(call.runnerToken())
            throw RunnerPreparationNotServedException()
        }
        post<RunnerPreparationApi> {
            dependencies.checkRunnerToken(call.runnerToken())
            throw RunnerPreparationNotServedException()
        }
    }
}

/** The runner's preparation (`runners.cloud.environment.v1`): what to prepare, and its phases or its failure. */
private fun Route.preparationRoutes(dependencies: CloudSessionsRoutesDependencies, use: RunnerEnvironmentUseCase) {
    bodyLimit(HEARTBEAT_BODY_LIMIT) {
        // What to prepare, with the owner's values: never cached, never logged.
        post<RunnerEnvironmentApi> {
            val token = call.runnerToken()
            dependencies.checkRunnerToken(token)
            val request = call.receive<RunnerExecutionBody>()
            val prepared = use.environment(token, RunnerExecutionRequest(parseId(request.sessionId), request.epoch))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(prepared.toResponse())
        }
        post<RunnerPreparationApi> {
            val token = call.runnerToken()
            dependencies.checkRunnerToken(token)
            val request = call.receive<RunnerPreparationRequest>()
            val answer = use.progress(token, request.toReport(parseId(request.sessionId)))
            call.respond(RunnerHeartbeatResponse(answer.instruction.wire, answer.state.wire))
        }
    }
}

/** A heartbeat is a few fields: 4 KiB is plenty (S2-46); a token request and an access change, fewer still. */
private const val HEARTBEAT_BODY_LIMIT = 4L * 1024
private const val ACCESS_BODY_LIMIT = 1024L

private const val DEFAULT_LIMIT = 20

/** A malformed id names no session: 404, like an unknown one. */
private fun sessionId(raw: String): Uuid = Uuid.parseOrNull(raw) ?: throw CloudSessionNotFoundException()

private fun parseId(raw: String): Uuid =
    Uuid.parseOrNull(raw) ?: throw InvalidCloudSessionRequestException("Malformed session id.")

private fun parseInstant(raw: String): Instant = try {
    Instant.parse(raw)
} catch (_: IllegalArgumentException) {
    throw InvalidCloudSessionRequestException("Malformed timestamp: use ISO 8601.")
}

/**
 * The runner token of a runner call: `Authorization: Bearer ostrom_runner_…`.
 *
 * @throws RunnerUnauthenticatedException When absent.
 */
internal fun ApplicationCall.runnerToken(): String {
    val header = request.headers[HttpHeaders.Authorization] ?: throw RunnerUnauthenticatedException()
    val token = header.removePrefix("Bearer ").trim()
    if (token == header || token.isEmpty()) throw RunnerUnauthenticatedException()
    return token
}

/** The domain's payload of a creation. */
internal fun CreateCloudSessionRequest.toPayload() = CreateCloudSessionPayload(
    name = name,
    agent = agent,
    repository = repo?.let { RepositorySpec(it, ref) },
    model = model,
    prompt = prompt,
    environment = environment?.toDomain(),
    // A malformed id names no profile (404 on Kubernetes), and is ignored where sessions run on none.
    profileId = profileId?.let { Uuid.parseOrNull(it) ?: Uuid.NIL },
    image = image,
    mode = mode,
    effort = effort,
    labels = labels.orEmpty(),
)

/** Maps a session to the API. */
fun CloudSession.toResponse() = CloudSessionResponse(
    id = id.toString(),
    name = name,
    owner = ownerId,
    agent = agent.wire,
    model = model,
    repo = repository?.url,
    ref = repository?.ref,
    status = state.wire,
    desiredStatus = desiredState.wire,
    phase = phase,
    epoch = epoch,
    failure = failure?.let {
        val preparation = it.code == CloudEnvironmentRules.PREPARATION_FAILED
        SessionFailureDto(it.code, it.message, it.retryable.takeIf { preparation })
    },
    limits = SessionLimitsDto(limits.idleTimeoutMinutes, limits.maxRunMinutes, limits.restrictedEgress),
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
    readyAt = readyAt?.toString(),
    lastActivityAt = lastActivityAt?.toString(),
    pausedAt = pausedAt?.toString(),
    expiresAt = expiresAt?.takeIf { state == SessionState.PAUSED }?.toString(),
    terminatedReason = terminatedReason?.takeIf { state == SessionState.TERMINATED },
    // `none` while a Kubernetes session holds its workspace; absent on Docker and registered runners.
    workspaceDeletion = (workspaceDeletion ?: WorkspaceDeletion().takeIf { profile != null })?.let { deletion ->
        CloudWorkspaceDeletionDto(
            state = deletion.state.wire,
            claimDeletedAt = deletion.claimDeletedAt?.toString(),
            volumeDeletedAt = deletion.volumeDeletedAt?.toString(),
            volumeHandle = deletion.volumeHandle,
            problem = deletion.problem?.let { SessionFailureDto(it.code, it.message, it.retryable) },
        )
    },
    endedAt = terminatedAt?.toString(),
    runnerId = runnerId?.toString(),
    githubAccess = githubAccess.wire,
    environment = environment?.toDto(),
    profile = profile?.origin?.let { CloudSessionProfileDto(it.id, it.version) },
    image = profile?.image,
    mode = mode.wire,
    effort = effort,
    permissionBypass = permissionBypass != null,
    waiting = waiting?.let { CloudSessionWaitingDto(it.reason, it.requestId, it.since.toString(), it.eventSeq) },
    transferId = transferId?.toString(),
    // Absent for a cloud session: a client from before remote sessions reads it as before.
    kind = kind.wire.takeIf { kind != SessionKind.CLOUD },
    createdBy = createdBy?.let { CloudAttributionDto(it.initiatorId, it.credentialId, it.effectiveMemberId) },
    launchId = launchId,
    automationId = automationId?.toString(),
)

internal const val MALFORMED_KEY = "Idempotency-Key: 1 to 128 characters of A-Za-z0-9._:-."
