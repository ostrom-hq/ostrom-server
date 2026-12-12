// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import run.ostrom.core.api.Idempotency
import run.ostrom.core.api.OnBehalfOf
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException

/** The session does not exist or belongs to another organization or member. */
class CloudSessionNotFoundException : OstromException(ErrorKind.NOT_FOUND, "Cloud session not found.")

/** This server prepares no cloud session (no organizations module): the runner clones as before. */
class RunnerPreparationNotServedException :
    OstromException(ErrorKind.NOT_FOUND, "This server prepares no cloud session.")

/** Messages between sessions without the automations module, which keeps the senders' waits: the route's 404. */
class AgentMessagesNotServedException :
    OstromException(ErrorKind.NOT_FOUND, "This server relays no messages between sessions.")

/**
 * The request is malformed.
 *
 * @param message What to fix.
 */
class InvalidCloudSessionRequestException(message: String) : OstromException(ErrorKind.INVALID_REQUEST, message)

/**
 * Refuses a malformed request.
 *
 * @param condition What a valid request satisfies.
 * @param message What to fix, built only when the request is refused.
 *
 * @throws InvalidCloudSessionRequestException When [condition] is false.
 */
internal inline fun ensureValid(condition: Boolean, message: () -> String) {
    if (!condition) throw InvalidCloudSessionRequestException(message())
}

/** The organization already runs as many sessions as its plan allows. */
class CloudSessionLimitException(max: Int) : OstromException(
    ErrorKind.PAYMENT_REQUIRED,
    "Your plan runs at most $max cloud sessions at once: pause or delete one first.",
)

/**
 * A member already keeps as many cloud sessions as the instance allows (`maxRetainedSessionsPerMember`, 409
 * `cloud_session_limit`, TeamCode's): a creation for them, or a transfer to them, waits until they delete one.
 *
 * @param message Whose sessions: the caller's, or a transfer's recipient's.
 */
class CloudSessionRetainedLimitException(message: String = OWN) :
    OstromException(ErrorKind.CONFLICT, message, CODE) {
    /** The messages and the key. */
    companion object {
        /** The stable `error.type`. */
        const val CODE: String = "cloud_session_limit"

        /** A creation for a member at the cap. */
        const val OWN: String = "The member already retains the maximum number of cloud sessions. Delete one first."

        /** A transfer to a recipient at the cap. */
        const val RECIPIENT: String =
            "The recipient already retains the maximum number of cloud sessions. They must delete one first."
    }
}

/**
 * The `Idempotency-Key` was already used with another request, or the session it created no longer exists (422
 * `idempotency_conflict`, TeamCode's).
 *
 * @param message Which.
 */
class CloudSessionIdempotencyConflictException(message: String) :
    OstromException(ErrorKind.UNPROCESSABLE, message, Idempotency.CONFLICT)

/** The organization used all the execution hours of its plan this period. */
class CloudHoursExhaustedException(hours: Int) : OstromException(
    ErrorKind.PAYMENT_REQUIRED,
    "Your plan's $hours cloud hours of this period are used up.",
)

/**
 * The session's state does not allow the action.
 *
 * @param message Why.
 */
class CloudSessionStateException(message: String) : OstromException(ErrorKind.CONFLICT, message)

/** The runner's credential is not the current execution's: it must stop and exit (`execution_fenced`, as declared). */
class ExecutionFencedException : OstromException(
    ErrorKind.CONFLICT,
    "This execution is no longer the session's current one.",
    "execution_fenced",
)

/** The runner's credential is unknown. */
class RunnerUnauthenticatedException : OstromException(ErrorKind.UNAUTHORIZED, "A valid runner token is required.")

/** The caller acts for no organization: answered like an unknown organization, so that none leaks. */
class NotAMemberException : OstromException(ErrorKind.NOT_FOUND, "Organization not found.")

/**
 * The caller's credential lacks the scope the action needs.
 *
 * @param scope The missing scope.
 */
class MissingScopeException(scope: String) : OstromException(
    ErrorKind.FORBIDDEN,
    "This credential lacks the $scope scope.",
)

/** Cloud sessions are not open to the organization on this server (audit S2-10). */
class CloudSessionsClosedException : OstromException(
    ErrorKind.FORBIDDEN,
    "Cloud sessions are not open to this organization on this server.",
)

/** Registering a runner is for the organization's owners and admins. */
class RunnerAdminRequiredException : OstromException(
    ErrorKind.FORBIDDEN,
    "Only an owner or an admin of the organization can register a runner.",
)

/** The runner does not exist, or belongs to another organization. */
class RunnerNotFoundException : OstromException(ErrorKind.NOT_FOUND, "Runner not found.")

/** The organization already has a runner of that name, whatever its case. */
class RunnerNameTakenException : OstromException(
    ErrorKind.CONFLICT,
    "This organization already has a runner of that name.",
)

/**
 * The organization already has as many runners as allowed.
 *
 * @param max The most runners an organization may register.
 */
class RunnerLimitException(max: Int) : OstromException(
    ErrorKind.CONFLICT,
    "An organization registers at most $max runners.",
)

/** Only the owner in person changes whose GitHub token a session holds: never an agent or a service key (403). */
class GitHubOwnerOnlyException : OstromException(
    ErrorKind.FORBIDDEN,
    "Only the session's owner, in person, changes its GitHub access.",
    "github_owner_only",
)

/** Removing a session's GitHub access needs it paused: a running execution may hold a token already. */
class SessionNotPausedException : OstromException(
    ErrorKind.CONFLICT,
    "Pause the session before removing its GitHub access.",
    "session_not_paused",
)

/**
 * The execution cannot run inference with a credential of the server (`inference_unavailable`, TeamCode's): a shell
 * session runs no agent, and an execution that opened no launch (or whose launch ended) has none to renew.
 */
class InferenceUnavailableException : OstromException(
    ErrorKind.CONFLICT,
    "This execution has no launch to run inference with: open its launch first.",
    "inference_unavailable",
)

/** The session no longer runs: its runner gets no environment variable. */
class VariablesUnavailableException : OstromException(
    ErrorKind.CONFLICT,
    "This session does not run: its environment variables are not served.",
    "variables_unavailable",
)

/** The runner asks for its preparation once its session no longer prepares (ready, paused, or failed already). */
class NotPreparingException : OstromException(
    ErrorKind.CONFLICT,
    "The session is not preparing an environment.",
    "not_preparing",
)

/** The session's environment cannot be prepared: the session records why, and its execution stops. */
class PreparationFailedException : OstromException(
    ErrorKind.CONFLICT,
    "The environment cannot be prepared.",
    CloudEnvironmentRules.PREPARATION_FAILED,
)

/** None of the organization's cloud profiles has this id (`runners.cloud.profiles.v1`). */
class SessionProfileNotFoundException : OstromException(
    ErrorKind.NOT_FOUND,
    "No cloud profile has this id: list the profiles you may use with GET /api/v1/cloud/profiles.",
    "cloud_profile_not_found",
)

/** The profile is not assigned to the session's owner, who is neither an owner nor an admin. */
class ProfileUnassignedException : OstromException(
    ErrorKind.FORBIDDEN,
    "This cloud profile is not assigned to you: list the profiles you may use, or ask an administrator.",
    "profile_unassigned",
)

/** No profile was named, and the owner may use none or several. */
class ProfileRequiredException : OstromException(
    ErrorKind.UNPROCESSABLE,
    "Name the cloud profile the session runs on (profileId): you may use none or several.",
    "profile_required",
)

/** The image is neither the profile's nor one of its allowed overrides. */
class ImageNotAllowedException : OstromException(
    ErrorKind.FORBIDDEN,
    "This image does not match the profile's allowed image overrides.",
    "image_not_allowed",
)

/** The profile's cluster is gone, or its credentials must be entered again. */
class ClusterUnavailableException : OstromException(
    ErrorKind.CONFLICT,
    "The profile's cluster is no longer configured, or its credentials must be entered again.",
    "cluster_unavailable",
)

/** The profile's cluster no longer allows its namespace. */
class NamespaceNotAllowedException : OstromException(
    ErrorKind.CONFLICT,
    "The profile's namespace is no longer allowed on its cluster.",
    "namespace_not_allowed",
)

/** The transfer does not exist, or the caller is neither its owner nor its recipient. */
class TransferNotFoundException : OstromException(ErrorKind.NOT_FOUND, "Transfer not found.")

/**
 * The transfer request is malformed or makes no sense.
 *
 * @param message What to fix.
 */
class InvalidTransferException(message: String) :
    OstromException(ErrorKind.INVALID_REQUEST, message, "invalid_transfer")

/** The instance only lets administrators transfer sessions. */
class TransferDisabledException : OstromException(
    ErrorKind.FORBIDDEN,
    "This instance does not allow members to transfer their sessions. Ask an administrator.",
    "transfer_disabled",
)

/**
 * Only the transfer's recipient, or its owner, decides it.
 *
 * @param message Who may.
 */
class TransferForbiddenException(message: String) :
    OstromException(ErrorKind.FORBIDDEN, message, "transfer_forbidden")

/** The session already has an open transfer. */
class TransferPendingException : OstromException(
    ErrorKind.CONFLICT,
    "The session already has an open transfer.",
    "transfer_pending",
)

/** The session is still being created: it runs with its owner's credentials and recipe. */
class SessionPreparingException : OstromException(
    ErrorKind.CONFLICT,
    "The session is still being prepared. Transfer it once it is ready.",
    "session_preparing",
)

/** The session is over. */
class SessionNotRunningException : OstromException(
    ErrorKind.CONFLICT,
    "The cloud session is terminated or being deleted.",
    "session_not_running",
)

/** An accepted transfer moves the session: only the transfer resumes it, for the recipient. */
class SessionTransferringException : OstromException(
    ErrorKind.CONFLICT,
    "The session is being transferred to another member.",
    "session_transferring",
)

/** The offer is past its validity. */
class TransferExpiredException : OstromException(
    ErrorKind.CONFLICT,
    "The offer expired. Ask the owner to offer the session again.",
    "transfer_expired",
)

/** The transfer is decided already. */
class TransferNotOpenException : OstromException(
    ErrorKind.CONFLICT,
    "The transfer is no longer open.",
    "transfer_not_open",
)

/** The owner is being changed: the transfer can no longer be cancelled. */
class TransferInProgressException : OstromException(
    ErrorKind.CONFLICT,
    "The owner is being changed; the transfer can no longer be cancelled.",
    "transfer_in_progress",
)

/**
 * The recipient cannot own the session.
 *
 * @param codes Every reason, as the failure codes of a transfer.
 */
class RecipientIneligibleException(codes: List<String>) : OstromException(
    ErrorKind.UNPROCESSABLE,
    "The recipient cannot own this session: ${codes.joinToString()}.",
    "recipient_ineligible",
)

/** The idempotency key was used with another request. */
class IdempotencyConflictException : OstromException(
    ErrorKind.UNPROCESSABLE,
    "This Idempotency-Key was already used with a different request.",
    "idempotency_conflict",
)

/** A transfer needs its `Idempotency-Key`. */
class IdempotencyKeyRequiredException : OstromException(
    ErrorKind.INVALID_REQUEST,
    "Send an Idempotency-Key of 1 to 128 characters of A-Za-z0-9._:-.",
    "idempotency_key_required",
)

/** The session changed while the request ran: retry it. */
class SessionBusyException : OstromException(
    ErrorKind.CONFLICT,
    "The cloud session changed concurrently. Retry the request.",
    "session_busy",
)

/** `Ostrom-On-Behalf-Of` was sent several times, or names no member id or login (400 `invalid_on_behalf`). */
class InvalidOnBehalfException : OstromException(
    ErrorKind.INVALID_REQUEST,
    "Send one member id or login in ${OnBehalfOf.HEADER}.",
    OnBehalfOf.INVALID,
)

/** Only an administrator acts on behalf of another member (403 `on_behalf_forbidden`). */
class OnBehalfForbiddenException : OstromException(
    ErrorKind.FORBIDDEN,
    "Only an administrator can act on behalf of another member.",
    OnBehalfOf.FORBIDDEN,
)

/** The member `Ostrom-On-Behalf-Of` names is not an active member of the organization (422). */
class InvalidEffectiveMemberException : OstromException(
    ErrorKind.UNPROCESSABLE,
    "The effective member must be an active member of the organization, named by id or login.",
    OnBehalfOf.INVALID_MEMBER,
)

/**
 * A session created on someone's behalf has no GitHub access until its owner allows it, so one whose environment
 * requires GitHub cannot be (422 `github_owner_consent`).
 */
class GitHubOwnerConsentException : OstromException(
    ErrorKind.UNPROCESSABLE,
    "This session requires GitHub, and a session created on someone's behalf has no GitHub access until its owner " +
        "allows it. Ask the owner to create the session.",
    OnBehalfOf.GITHUB_OWNER_CONSENT,
)

/**
 * The listing names another owner than the caller (`runners.cloud.sessions.owner.v1`, TeamCode's): nobody lists other
 * members' sessions, administrators included (403 `forbidden`).
 */
class CloudSessionsOwnerForbiddenException :
    OstromException(ErrorKind.FORBIDDEN, "Only your own sessions are listed.")

/**
 * A query parameter that is read once was sent several times (400 `invalid_query`, TeamCode's).
 *
 * @param name The parameter.
 */
class InvalidQueryException(name: String) :
    OstromException(ErrorKind.INVALID_REQUEST, "Send $name at most once.", "invalid_query")
