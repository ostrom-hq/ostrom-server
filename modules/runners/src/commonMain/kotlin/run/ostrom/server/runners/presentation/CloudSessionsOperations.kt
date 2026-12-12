// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import io.ktor.http.HttpStatusCode
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.ReferenceOr
import io.ktor.openapi.Responses
import io.ktor.openapi.jsonSchema
import run.ostrom.server.kernel.http.docs.ApiCatalog
import run.ostrom.server.kernel.http.docs.badRequest
import run.ostrom.server.kernel.http.docs.body
import run.ostrom.server.kernel.http.docs.conflict
import run.ostrom.server.kernel.http.docs.error
import run.ostrom.server.kernel.http.docs.headerText
import run.ostrom.server.kernel.http.docs.notFound
import run.ostrom.server.kernel.http.docs.ok
import run.ostrom.server.kernel.http.docs.organizationHeader
import run.ostrom.server.kernel.http.docs.pathId
import run.ostrom.server.kernel.http.docs.queryLimit
import run.ostrom.server.kernel.http.docs.queryList
import run.ostrom.server.kernel.http.docs.queryText

private const val STATE_CHANGE = "A session whose state does not allow it, or that changed meanwhile " +
    "(`conflict`, `session_busy`)."

private const val WAITING_CAPACITY = "Past its owner's running cap (the instance's `maxRunningSessionsPerMember`, 0 " +
    "for none), a start waits in `creating` or `resuming` with phase `waiting_capacity`, and the owner's waiting " +
    "starts go oldest first as their running sessions pause."

/** The cloud sessions a member manages: listing, creating, reading, stopping, pausing, resuming, and their access. */
internal fun ApiCatalog.cloudSessionOperations() {
    cloudSessionListing()
    cloudSessionCreation()
    cloudSessionReading()
    cloudSessionStop()
    cloudSessionPause()
    cloudSessionResume()
    cloudSessionHosting()
    cloudSessionGitHubAccess()
    agentMessageOperations()
}

private fun ApiCatalog.cloudSessionListing() {
    get("/api/v1/cloud/sessions") {
        operationId = "listCloudSessions"
        tag(TAG)
        summary = "The caller's cloud agent sessions, newest first."
        description = "With `runners.cloud.remote.v1`, `kind` (repeatable) chooses the kinds listed, `cloud`, " +
            "`remote` or `local` (`runners.cloud.local.v1`; 400 `invalid_kind` otherwise); without it, cloud " +
            "sessions only, so a client from before remote sessions never lists one it cannot show. A page of " +
            "`limit` sessions (20 by default) is followed by `next` while there may be more. With " +
            "`runners.cloud.sessions.owner.v1` (TeamCode's `owner`), `owner` is the caller's member id, or absent; " +
            "another member's id, a login or `all` is 403 `forbidden`, administrators included. `status` " +
            "(repeatable, TeamCode's `state`) lists only sessions in these statuses: `creating`, `running`, " +
            "`pausing`, `paused`, `resuming`, `transferring`, `terminated` or `failed` (400 `invalid_state` " +
            "otherwise); every status without it. A session an automation started names it in `automationId`, a " +
            "session a workflow run's agent node started names that run in `runId` (Ostrom's own). " +
            LABEL_FILTER + DIRECTORY + ORG_RESOLUTION
        parameters {
            organizationHeader()
            queryText("scope", "`own` (the caller's sessions, the default) or `org` (the organization's directory).")
            queryList("kind", "The kind of session to list, `cloud`, `remote` or `local`; repeat it to list several.")
            queryText("owner", "The caller's member id; anything else is refused.")
            queryList(
                "status",
                "A status of session to list, `creating`, `running`, `pausing`, `paused`, `resuming`, " +
                    "`transferring`, `terminated` or `failed`; repeat it to list several.",
            )
            queryList("label", "Only sessions with these labels, each as `key=value`; repeat it for several.")
            queryText("before", "The `next` of the previous page.")
            queryLimit("How many sessions a page holds.", maximum = 50)
        }
        responses {
            HttpStatusCode.OK {
                description = "A page of the caller's sessions (`CloudSessionsResponse`), or of the organization's " +
                    "directory with `scope=org` (`CloudSessionDirectoryPage`), newest first, with the cursor of the " +
                    "next."
                schema = JsonSchema(
                    anyOf = listOf(
                        ReferenceOr.Value(jsonSchema<CloudSessionsResponse>()),
                        ReferenceOr.Value(jsonSchema<CloudSessionDirectoryPage>()),
                    ),
                )
            }
            badRequest(
                "An unknown `kind` (`invalid_kind`) or `status` (`invalid_state`), a `label` that is not a " +
                    "well-formed `key=value` or more than 16 of them (`invalid_label`), `owner` or `scope` sent " +
                    "more than once, an unknown `scope`, a filter with `scope=org`, or an `owner` of the directory " +
                    "that is neither a member id nor a login (`invalid_query`).",
            )
            error(
                HttpStatusCode.Forbidden,
                "`owner` names anyone but the caller (`forbidden`); with `scope=org`, an agent token without " +
                    "`sessions:session`, whose launch ended or that runs in no session (`credential_scope`).",
            )
            notFound("The caller is no member of an organization the request can act in (`not_found`).")
        }
    }
}

/** The label filter's part of the listing's description. */
private const val LABEL_FILTER = "With `runners.cloud.labels.v1` (TeamCode's), `label` (repeatable, `key=value`, the " +
    "value after the first `=`, at most 16) lists only the sessions carrying every one of these labels. "

/** The directory's part of the listing's description. */
private const val DIRECTORY = "With `runners.cloud.directory.v1`, `scope=org` reads the organization's directory " +
    "instead (TeamCode's team directory): every member's sessions of any kind that still run or are paused " +
    "(`creating`, `running`, `pausing`, `paused`, `resuming`), newest first, each with its id, name, owner, owner's " +
    "login and creation date only. Any member reads it, and a session's own agent token (scope `sessions:session`; " +
    "403 `credential_scope` for one issued before it, whose launch ended, or that runs in no session). `owner` names " +
    "one member by id or login (one nobody has lists nothing), `before` and `limit` (1 to 50, 50 by default) page " +
    "it; `status`, `kind` and `label` are refused (400 `invalid_query`), since a filter on what it does not show " +
    "would tell it anyway. `scope=own`, or none, is the caller's list as below. "

private fun ApiCatalog.cloudSessionCreation() {
    post("/api/v1/cloud/sessions") {
        operationId = "createCloudSession"
        tag(TAG)
        summary = "Start a cloud agent session."
        description = "`kind` is `cloud` (the default: a pod the server starts) or `remote` " +
            "(`runners.cloud.remote.v1`: a session on the caller's own device, with its own fields). A cloud session " +
            "takes none of a remote session's fields (400 `invalid_session`); a remote session takes no repository, " +
            "environment, profile or image (400 `invalid_session`) and always runs in mode `conversation` (400 " +
            "`invalid_mode`). `local` (`runners.cloud.local.v1`) opens the session of the caller's own running " +
            "`ostrom <agent>` launch (`launchId`, 400 `invalid_launch` when absent or malformed, 404 " +
            "`launch_not_found` when unknown, ended or another person's) and takes nothing else (400 " +
            "`invalid_session`); a second request for the same launch answers `202` with the first session and " +
            "`Idempotency-Replayed: true`, whatever the key. With an `Idempotency-Key` " +
            "(`runners.cloud.idempotency.v1`), the key is scoped to the organization, the initiating member and the " +
            "route, and the server stores a SHA-256 of the canonical request in the transaction that creates the " +
            "session, for 24 hours. The same key with the same request answers `202` with the session's current view " +
            "and `Idempotency-Replayed: true`, creating nothing; the same key with another request is 422 " +
            "`idempotency_conflict`; concurrent requests with one key create one session and the others replay. A " +
            "malformed key is 400 `invalid_request`. The key is optional. A cloud session a member creates counts " +
            "toward the retained cap of its owner (the instance's `maxRetainedSessionsPerMember`, 0 for none): the " +
            "sessions they keep, neither terminated nor failed, paused ones included. $WAITING_CAPACITY $LABELS " +
            "$STARTS " +
            ORG_RESOLUTION
        parameters {
            onBehalfHeader()
            organizationHeader()
            headerText(
                "Idempotency-Key",
                "1 to 128 characters of `A-Za-z0-9._:-`; one fresh key per press of Start, reused for each retry " +
                    "of it.",
            )
        }
        body<CreateCloudSessionRequest>("The agent, and what it starts with.")
        responses { creationResponses() }
    }
}

/** The answers of a creation. */
private fun Responses.Builder.creationResponses() {
    ok<CloudSessionResponse>("The session, created.", HttpStatusCode.Created)
    HttpStatusCode.Accepted {
        description = "The session this `Idempotency-Key` created, as it is now, with " +
            "`Idempotency-Replayed: true` (`CloudSessionResponse`); or, for a session's request to start " +
            "another, the owner's wait (`CloudSessionApproval`), `Idempotency-Replayed: true` when an " +
            "earlier request with the key opened it."
        schema = JsonSchema(
            anyOf = listOf(
                ReferenceOr.Value(jsonSchema<CloudSessionResponse>()),
                ReferenceOr.Value(jsonSchema<CloudSessionApproval>()),
            ),
        )
    }
    badRequest("A malformed `Idempotency-Key`, an unknown `kind`, fields that do not fit the kind " +
        "(`invalid_request`, `invalid_kind`, `invalid_session`, `invalid_mode`, `invalid_launch`), or malformed " +
        "labels (`invalid_label`); for a " +
        "session's request, no `Idempotency-Key` (`idempotency_key_required`), no device or folder to " +
        "start on (`invalid_device`, `invalid_folder`), no prompt or a longer one (`invalid_message`), or " +
        "an unknown permission mode (`invalid_permission_mode`).")
    error(HttpStatusCode.PaymentRequired, "The plan runs as many cloud sessions as it allows, or its " +
        "cloud hours of the period are used up (`payment_required`).")
    error(HttpStatusCode.Forbidden, "A cloud profile not assigned to the owner (`profile_unassigned`), an " +
        "image the profile does not allow (`image_not_allowed`), or cloud sessions closed to the " +
        "organization (`forbidden`); for a session's request, an agent token without `sessions:session`, " +
        "whose launch ended, that runs in no session, or a server that does not let sessions start sessions " +
        "(`credential_scope`), or a permission mode above the asking session's " +
        "(`permission_mode_above_parent`).")
    notFound("No cloud profile has the `profileId` (`cloud_profile_not_found`), no running launch of the " +
        "caller's has the `launchId` (`launch_not_found`), the caller is no member of an organization " +
        "the request can act in (`not_found`), or, for a session's request, the device is not one of its " +
        "owner's (`device_not_found`).")
    conflict("The profile's cluster is gone or its namespace is no longer allowed (`cluster_unavailable`, " +
        "`namespace_not_allowed`), the owner already keeps the instance's `maxRetainedSessionsPerMember` " +
        "cloud sessions, paused ones included (`cloud_session_limit`), or, for a session's request, the " +
        "asking session has ended (`session_not_running`), the device is offline (`device_offline`), or " +
        "the asking session holds as many open waits as it may (`conflict`).")
    error(HttpStatusCode.UnprocessableEntity, "The `Idempotency-Key` was used with another request " +
        "(`idempotency_conflict`), no profile was named while the owner may use several or none " +
        "(`profile_required`), a remote session without a device (`remote_requires_device`), or a session " +
        "created for another member with an environment that needs GitHub, which its owner has not " +
        "allowed yet (`github_owner_consent`); for a session's request, its owner is no longer an active " +
        "member (`invalid_effective_member`) or the folder is not published (`folder_not_published`).")
}

/** The labels' part of the creation's description. */
private const val LABELS = "With `runners.cloud.labels.v1` (TeamCode's), `labels` are the session's: at most 16 " +
    "pairs, lowercase keys of 1 to 63 characters (letters, digits, `.`, `_`, `/`, `-`, starting and ending with a " +
    "letter or a digit), values of at most 256 characters without control characters, not secret (400 " +
    "`invalid_label` otherwise); they are part of the request an `Idempotency-Key` is kept with, whatever their " +
    "order, and are returned with the session, never changed."

/** A session's request to start another, in the creation's description. */
private const val STARTS = "With `runners.cloud.startrequests.v1`, a session's own agent token (scope " +
    "`sessions:session`) sends `kind: remote` to start a session for its owner in a published folder of one of " +
    "their devices (TeamCode's start requests): the device, folder and model default to the asking session's (the " +
    "folder only on the same device), the permission mode to the asking session's, which it never exceeds (`bypass` " +
    "for a cloud session, a remote session's own mode, `ask` for a local one); `prompt` is required, at most " +
    "18 000 characters, and the `Idempotency-Key` too; no `Ostrom-On-Behalf-Of`, `directoryName` or " +
    "`resumeSessionId`. When the owner approves the asking session's tool uses in advance (its permission bypass), " +
    "the session is created at once (`201`); otherwise the owner is asked through a wait of the asking session " +
    "(`202`, `CloudSessionApproval`), whose answer creates it (approve, or approve and turn the asking session's " +
    "bypass on) and wakes the asking session with a `result:` line saying what was started. The session carries the " +
    "label `ostrom.parent`, the asking session's id (with `runners.cloud.labels.v1`; a session created at once keeps " +
    "the request's own labels too), and its first message ends with lines naming the asking session. "

private fun ApiCatalog.cloudSessionReading() {
    get("/api/v1/cloud/sessions/{id}") {
        operationId = "getCloudSession"
        tag(TAG)
        summary = "A cloud session."
        description = "The session as it is now; `runId` names the workflow run whose agent node started it " +
            "(Ostrom's own), absent otherwise. $ORG_RESOLUTION"
        parameters {
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        responses {
            ok<CloudSessionResponse>("The session.")
            notFound(NO_SESSION)
        }
    }
}

private fun ApiCatalog.cloudSessionStop() {
    delete("/api/v1/cloud/sessions/{id}") {
        operationId = "stopCloudSession"
        tag(TAG)
        summary = "Terminate a cloud session; its workspace is deleted."
        description = "The session goes to `terminated` once the reconciler stops it, and its workspace is " +
            "deleted. Once terminated, the waits its agent asked in it that are still open are cancelled. " +
            "$ORG_RESOLUTION"
        parameters {
            onBehalfHeader()
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        responses {
            ok<CloudSessionResponse>("Accepted, the reconciler stops it.", HttpStatusCode.Accepted)
            notFound(NO_SESSION)
            conflict(STATE_CHANGE)
        }
    }
}

private fun ApiCatalog.cloudSessionPause() {
    post("/api/v1/cloud/sessions/{id}/pause") {
        operationId = "pauseCloudSession"
        tag(TAG)
        summary = "Pause a cloud session; the workspace is kept."
        description = "The agent stops and its pod is gone; the workspace is kept until the session expires or is " +
            "resumed. A local session is 409 `local_session`: it lives as long as its launch. $ORG_RESOLUTION"
        parameters {
            onBehalfHeader()
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        responses {
            ok<CloudSessionResponse>("Accepted, the reconciler pauses it.", HttpStatusCode.Accepted)
            notFound(NO_SESSION)
            conflict(STATE_CHANGE)
        }
    }
}

private fun ApiCatalog.cloudSessionResume() {
    post("/api/v1/cloud/sessions/{id}/resume") {
        operationId = "resumeCloudSession"
        tag(TAG)
        summary = "Resume a paused cloud session, within the plan's running cap and hours."
        description = "The reconciler starts a new execution on the kept workspace. A session an accepted transfer " +
            "is moving only resumes through that transfer. A remote session its device refused (`terminated`, " +
            "`host_refused`) is reopened by resuming it: `paused`, wanted `running`, and its device's queue hands it " +
            "out again; any other ended session answers 409 `conflict`. $WAITING_CAPACITY $ORG_RESOLUTION"
        parameters {
            onBehalfHeader()
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        responses {
            ok<CloudSessionResponse>("Accepted, the reconciler starts a new execution.", HttpStatusCode.Accepted)
            error(HttpStatusCode.PaymentRequired, "The plan runs as many cloud sessions as it allows, or its " +
                "cloud hours of the period are used up (`payment_required`).")
            notFound(NO_SESSION)
            conflict("A session that is not paused, one being transferred (`session_transferring`), a local one, " +
                "which its own launch hosts again (`local_session`), or one that changed meanwhile (`conflict`, " +
                "`session_busy`).")
        }
    }
}

private fun ApiCatalog.cloudSessionHosting() {
    post("/api/v1/cloud/sessions/{id}/host") {
        operationId = "hostCloudSession"
        tag(TAG)
        summary = "Open the next execution of a remote session, from its device."
        description = "With `runners.cloud.remote.v1`. The owner's own sign-in, from the session's device only: " +
            "opens a new epoch with a pending execution and answers the organization, that epoch and the " +
            "session; the previous live execution ends as `replaced`. The host then calls the runner " +
            "channel with that epoch and the same sign-in, which the server accepts for the current epoch " +
            "only (409 `execution_fenced` for an older one). A local session (`runners.cloud.local.v1`) is " +
            "hosted by its launch from any device of its owner's sign-in; a paused one (`host_offline`) resumes, " +
            "a deleted one is 409 `session_not_running`. $ORG_RESOLUTION"
        parameters {
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        responses {
            ok<CloudHostResponse>("The organization, the new epoch and the session.")
            notFound(NO_SESSION)
            conflict("A cloud session (`not_remote`), another device (`remote_host_mismatch`), a session whose " +
                "device was removed (`remote_host_removed`), or a pause in progress, to retry " +
                "(`session_pausing`).")
            error(HttpStatusCode.UnprocessableEntity, "A service key or a sign-in without a device " +
                "(`remote_requires_device`).")
        }
    }
}

private fun ApiCatalog.cloudSessionGitHubAccess() {
    put("/api/v1/cloud/sessions/{id}/github") {
        operationId = "setCloudSessionGithubAccess"
        tag(TAG)
        summary = "Change the session's GitHub access: `owner`, `shared` or `none`."
        description = "`runners.cloud.github.v1`. Only the owner, signed in (console, app) or with the CLI's " +
            "login, never a service key or an agent acting for them (403 `github_owner_only`); anyone else, " +
            "404. Turning access off waits for a pause (409 `session_not_paused`), because a running agent " +
            "keeps a token it already received until it expires; turning it on or sharing applies from the " +
            "runner's next token renewal. The body is at most 1 KiB. $ORG_RESOLUTION"
        parameters {
            onBehalfHeader(ownerOnly = true)
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        body<SetCloudSessionGitHubAccessRequest>("The access: `owner`, `shared` or `none`.")
        responses {
            ok<CloudSessionResponse>("The session, with its new access.")
            error(HttpStatusCode.Forbidden, "Not the owner in person (`github_owner_only`).")
            notFound(NO_SESSION)
            conflict("Removing the access of a session that is not paused (`session_not_paused`), or a remote or " +
                "local session, which uses its device's own access (`github_access_unsupported`).")
        }
    }
}
