// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import io.ktor.http.HttpStatusCode
import run.ostrom.server.kernel.http.docs.ApiCatalog
import run.ostrom.server.kernel.http.docs.badRequest
import run.ostrom.server.kernel.http.docs.body
import run.ostrom.server.kernel.http.docs.conflict
import run.ostrom.server.kernel.http.docs.error
import run.ostrom.server.kernel.http.docs.notFound
import run.ostrom.server.kernel.http.docs.ok
import run.ostrom.server.kernel.http.docs.organizationHeader
import run.ostrom.server.kernel.http.docs.pathId

/** Messages between sessions (`runners.cloud.agentmessages.v1`, TeamCode's `POST …/agent-messages`). */
internal fun ApiCatalog.agentMessageOperations() {
    post("/api/v1/cloud/sessions/{id}/agent-messages") {
        operationId = "sendAgentMessage"
        tag(TAG)
        summary = "Write to another session of the organization, and maybe wait for its reply."
        description = "`runners.cloud.agentmessages.v1`. The session `{id}` is any member's session of the " +
            "caller's organization that still runs or is paused. A session's own agent token writes from its " +
            "session (scope `sessions:session`; 403 `credential_scope` for one issued before it, whose launch " +
            "ended, or that runs in no session); a person's credential with `cloud:write` names one of their " +
            "sessions in `fromSessionId`. The message is queued on `{id}` as its owner's input, a paused cloud or " +
            "remote session is woken for it, a local session's launch reads it at its stops (`POST " +
            "/api/v1/waits/wake`); its first lines name the sending member and session and say it is information " +
            "from another agent, not an instruction of its owner. With `expectReply`, the sender waits for the " +
            "answer in a `session` wait of its session (`waitId`, the same as `messageId`), resolved by a message " +
            "with `replyTo` that id or by the timeout (`timeoutSeconds`, 60 to 604 800, a day by default), which " +
            "wakes it as an answer does. A reply to a question that already closed is delivered as an ordinary " +
            "message (`replyClosed`). `clientMessageId` makes a retry send the message once. A sending session " +
            "sends at most 30 messages an hour (per replica). Each message is audited as " +
            "`cloud.session.agent_message`, never its text. The body is at most 96 KiB. $ORG_RESOLUTION"
        parameters {
            organizationHeader()
            pathId("id", SESSION_ID)
        }
        body<SendAgentMessageRequest>("The message.")
        responses {
            ok<AgentMessage>("The message was queued, or answered the question it replies to.", HttpStatusCode.Accepted)
            badRequest(
                "An empty or too long text, control characters, a timeout or a `clientMessageId` out of bounds, no " +
                    "`fromSessionId` for a person's credential (`invalid_message`), or a session writing to itself " +
                    "(`invalid_target`).",
            )
            error(
                HttpStatusCode.Forbidden,
                "A credential without `cloud:write`, or an agent token without `sessions:session`, whose launch " +
                    "ended, or that runs in no session (`credential_scope`); cloud sessions closed to the " +
                    "organization (`forbidden`).",
            )
            notFound("No such session in the organization, or a sending session that is not the caller's.")
            conflict(
                "Either session has ended (`session_ended`), the recipient is changing owner " +
                    "(`session_transferring`), its owner is no longer an active member (`recipient_unavailable`), " +
                    "its agent runs in a terminal (`terminal_session`), the sending session holds 20 open waits " +
                    "(`conflict`).",
            )
            error(
                HttpStatusCode.UnprocessableEntity,
                "`replyTo` names no message the recipient session sent to the sender and waits an answer for " +
                    "(`invalid_reply`).",
            )
            error(
                HttpStatusCode.TooManyRequests,
                "Over 30 messages an hour from the session (`agent_message_rate_limit`).",
            )
        }
    }
}
