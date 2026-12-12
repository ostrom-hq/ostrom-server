// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import run.ostrom.core.api.Idempotency
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.runners.domain.IdempotencyKeyRequiredException
import run.ostrom.server.runners.domain.InvalidCloudSessionRequestException
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.SessionCredentialScopeException
import run.ostrom.server.runners.domain.SessionStartOutcome
import run.ostrom.server.runners.domain.SessionStartRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond

/**
 * `POST /api/v1/cloud/sessions` with `kind: remote` from a session's own agent token (TeamCode's start requests): a
 * session starting another for its owner, in a published folder of one of their devices. It names no other member, no
 * directory nor a conversation to resume, and sends an `Idempotency-Key`. The session is created at once (201, as any
 * creation) when the owner approves the asking session's tool uses in advance; otherwise the owner is asked (202, the
 * wait).
 *
 * @throws SessionCredentialScopeException When the server does not let sessions start sessions (403).
 * @throws run.ostrom.server.runners.domain.RemoteSessionException `invalid_session` (400) for a field a start request
 *   does not take.
 * @throws IdempotencyKeyRequiredException Without an `Idempotency-Key` (400).
 */
@Suppress("ThrowsCount") // One refusal for each check, in TeamCode's order.
internal suspend fun ApplicationCall.startRequested(
    dependencies: CloudSessionsRoutesDependencies,
    principal: AuthenticatedPrincipal,
    request: CreateCloudSessionRequest,
) {
    val start = dependencies.startSession
        ?: throw SessionCredentialScopeException("This server does not let sessions start sessions.")
    if (onBehalfOf() != null || request.directoryName != null || request.resumeSessionId != null) {
        throw RemoteSessionRules.invalid(
            "invalid_session",
            "A session starts a session in a published folder of one of its owner's devices: no other member, " +
                "directory or resumed conversation.",
        )
    }
    val draft = request.toRemoteDraft()
    val key = this.request.header(Idempotency.KEY_HEADER) ?: throw IdempotencyKeyRequiredException()
    if (!Idempotency.isValid(key)) throw InvalidCloudSessionRequestException(MALFORMED_KEY)
    val asked = SessionStartRequest(
        name = draft.name,
        agent = draft.agent,
        model = draft.model,
        effort = draft.effort,
        permissionMode = draft.permissionMode,
        message = draft.prompt,
        deviceId = draft.deviceId,
        folderId = draft.folderId,
        labels = draft.labels,
    )
    when (val outcome = start(principal, asked, key)) {
        is SessionStartOutcome.Started -> {
            val created = outcome.creation
            if (created.replayed) response.header(Idempotency.REPLAYED_HEADER, "true")
            val status = if (created.replayed) HttpStatusCode.Accepted else HttpStatusCode.Created
            respond(status, dependencies.hosts.response(created.session))
        }
        is SessionStartOutcome.AwaitingApproval -> {
            if (outcome.replayed) response.header(Idempotency.REPLAYED_HEADER, "true")
            respond(HttpStatusCode.Accepted, CloudSessionApproval(outcome.waitId.toString()))
        }
    }
}
