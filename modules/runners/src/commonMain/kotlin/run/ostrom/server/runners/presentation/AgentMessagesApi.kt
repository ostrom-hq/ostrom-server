// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import kotlinx.serialization.Serializable
import run.ostrom.server.runners.domain.AgentMessageRequest
import run.ostrom.server.runners.domain.AgentMessageResult

/**
 * A message from one session to another (contract `SendAgentMessageRequest`, `runners.cloud.agentmessages.v1`).
 *
 * @property text 1 to 16 000 characters.
 * @property fromSessionId The sending session, one of the caller's own, for a person's credential; a session's own
 *   agent token is its session, whatever this says.
 * @property replyTo The `messageId` of the message this one answers.
 * @property expectReply The sender waits for an answer: a `session` wait of the sending session.
 * @property timeoutSeconds 60 to 604 800, a day by default.
 * @property clientMessageId Makes a retry send the message once: 1 to 64 letters, digits or `. _ : -`.
 */
@Serializable
data class SendAgentMessageRequest(
    val text: String,
    val fromSessionId: String? = null,
    val replyTo: String? = null,
    val expectReply: Boolean = false,
    val timeoutSeconds: Long? = null,
    val clientMessageId: String? = null,
)

/**
 * A message sent (contract `AgentMessage`).
 *
 * @property messageId What the other session answers with `replyTo`.
 * @property sessionId The session it was sent to.
 * @property waitId The sender's wait for the answer (the same id), absent when none is expected.
 * @property repliedTo The question this message answered and closed.
 * @property replyClosed It answered a question that had already closed, so it was delivered as an ordinary message.
 */
@Serializable
data class AgentMessage(
    val messageId: String,
    val sessionId: String,
    val waitId: String? = null,
    val repliedTo: String? = null,
    val replyClosed: Boolean = false,
)

/** The request, for the use case. */
fun SendAgentMessageRequest.toDomain() =
    AgentMessageRequest(text, fromSessionId, replyTo, expectReply, timeoutSeconds, clientMessageId)

/** Maps a message sent. */
fun AgentMessageResult.toResponse() = AgentMessage(messageId, sessionId, waitId, repliedTo, replyClosed)
