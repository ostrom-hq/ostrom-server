// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.serialization.json.JsonPrimitive
import run.ostrom.server.automations.domain.AgentMessageSender
import run.ostrom.server.automations.domain.AgentMessages
import run.ostrom.server.automations.domain.AgentReplyWaits
import run.ostrom.server.automations.domain.ReplyWaitRequest
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitStatus
import run.ostrom.server.kernel.audit.OrgAuditRecord
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.audit.auditDetails
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * What a session asks when it writes to another (contract `SendAgentMessageRequest`).
 *
 * @property text 1 to [AgentMessages.MAX_TEXT] characters.
 * @property fromSessionId The sending session, for a person's credential; a session's agent token is its session.
 * @property replyTo The message this one answers.
 * @property expectReply The sender waits for an answer.
 * @property timeoutSeconds How long, a day by default.
 * @property clientMessageId Makes a retry send the message once.
 */
data class AgentMessageRequest(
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
 * @property waitId The sender's wait for the answer (the same id), null when none is expected.
 * @property repliedTo The question this message answered and closed.
 * @property replyClosed It answered a question that had already closed, so it was delivered as an ordinary message.
 */
data class AgentMessageResult(
    val messageId: String,
    val sessionId: String,
    val waitId: String?,
    val repliedTo: String?,
    val replyClosed: Boolean = false,
)

/**
 * Who writes: the member, the credential, and the session a session's agent token runs in.
 *
 * @property caller The member.
 * @property principal The credential, for the audit.
 * @property ownSession The session of a session's agent token; null for a person's credential, which names one.
 */
data class AgentMessageAuthor(val caller: Caller, val principal: AuthenticatedPrincipal, val ownSession: Uuid?)

/** A refusal of a message between sessions, with TeamCode's key. */
class AgentMessageException(kind: ErrorKind, type: String, message: String) : OstromException(kind, message, type)

/**
 * Messages between sessions of an organization (`POST /api/v1/cloud/sessions/{id}/agent-messages`,
 * `runners.cloud.agentmessages.v1`, TeamCode's `AgentMessageService`, docs/cloud-sessions.md « Messages between
 * sessions »): an agent writes to another session, of any member, and may wait for its reply.
 */
fun interface SendAgentMessageUseCase {
    /**
     * Sends it.
     *
     * @param author Who writes.
     * @param targetId The session written to.
     * @param request The message.
     *
     * @return The message as sent.
     *
     * @throws AgentMessageException For a refused message (400, 404, 409, 422, 429, with TeamCode's keys).
     * @throws CloudSessionsClosedException When cloud sessions are closed to the organization.
     * @throws run.ostrom.server.automations.domain.WaitLimitException When the sending session holds as many open
     *   waits as it may.
     */
    suspend operator fun invoke(author: AgentMessageAuthor, targetId: String, request: AgentMessageRequest):
        AgentMessageResult
}

/**
 * [SendAgentMessageUseCase]. Delivery is the waits' own (TeamCode's `queueWaitAnswer`): the message is queued on the
 * session it is for as its owner's input ([CloudConversationService.queueAgentMessage]), and it wakes a paused session.
 * Its first lines name the sending member and session and say it is information from another agent, never an
 * instruction of the owner ([AgentMessages]). Waiting for the reply is a `session` wait of the sending session
 * ([AgentReplyWaits]): the reply resolves it and wakes the sender as an answer does, the timeout otherwise. The text is
 * never journaled.
 *
 * @param plans Whether cloud sessions are open to the organization.
 * @param sessions The sessions.
 * @param conversation Queues the message on its session.
 * @param replies The senders' waits for a reply.
 * @param members Whether the recipient's owner is still an active member; every member is when null.
 * @param logins The members' logins; a member is named by id when null.
 * @param audit The organization's audit log.
 * @param limiter At most [MAX_PER_HOUR] messages an hour per sending session.
 * @param newId A new message id.
 */
@Suppress("LongParameterList") // The sessions, the queue, the waits, the members, the audit and the limit.
class SendAgentMessageUseCaseImpl(
    private val plans: CloudPlanProvider,
    private val sessions: CloudSessionsRepository,
    private val conversation: CloudConversationService,
    private val replies: AgentReplyWaits,
    private val members: MemberDirectory?,
    private val logins: MemberLogins?,
    private val audit: OrgAuditTrail,
    private val limiter: AgentMessageRateLimit,
    private val newId: () -> Uuid = { Uuid.random() },
) : SendAgentMessageUseCase {
    override suspend fun invoke(
        author: AgentMessageAuthor,
        targetId: String,
        request: AgentMessageRequest,
    ): AgentMessageResult {
        val orgId = author.caller.orgId
        if (!plans.planFor(orgId).available) throw CloudSessionsClosedException()
        val timeout = validated(request)
        val target = Uuid.parseOrNull(targetId) ?: throw notFound()
        val replyTo = request.replyTo?.let { Uuid.parseOrNull(it) ?: throw notFound() }
        // The session written to first: another organization's is not found, whatever the request says.
        val recipient = recipient(orgId, target)
        val sender = sender(author, request.fromSessionId)
        refuseIf(sender.id == target) { invalid("invalid_target", "A session does not write to itself.") }
        val question = replyTo?.let { question(orgId, it, recipient, sender) }
        limiter.check(sender.id)
        val from = AgentMessageSender(loginOf(orgId, author.caller.memberId), sender.id.toString(), sender.name)
        val expecting = if (request.expectReply) {
            replies.open(
                ReplyWaitRequest(
                    orgId, author.caller.memberId, sender.id.toString(), recipient.id.toString(), recipient.name,
                    timeout, request.clientMessageId,
                ),
            )
        } else {
            null
        }
        val messageId = messageIdOf(author.caller.memberId, expecting, request.clientMessageId)
        val (repliedTo, closed) = try {
            deliver(author.caller.memberId, recipient, question, from, messageId, expecting != null, request.text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A message that never left does not leave its sender waiting for an answer.
            expecting?.let { replies.cancel(orgId, it.id) }
            throw error
        }
        record(author, recipient, sender, messageId, expecting != null, question)
        val waitId = expecting?.let { it.id.toString() }
        return AgentMessageResult(messageId, recipient.id.toString(), waitId, repliedTo, closed)
    }

    /** The wait's id for a question; otherwise the same id for one member's retries of a `clientMessageId`. */
    private fun messageIdOf(memberId: String, expecting: Wait?, clientMessageId: String?): String =
        when {
            expecting != null -> expecting.id.toString()
            clientMessageId != null -> stableId("$memberId:$clientMessageId")
            else -> newId().toString()
        }

    /** The session written to: of the organization, still live, not changing owner, its owner still a member. */
    private suspend fun recipient(orgId: Uuid, target: Uuid): CloudSession {
        val recipient = sessions.get(orgId, target) ?: throw notFound()
        refuseIf(ended(recipient)) {
            conflict("session_ended", "That session has ended: nothing reaches it any more.")
        }
        refuseIf(recipient.state == SessionState.TRANSFERRING) {
            conflict(
                "session_transferring",
                "That session is changing owner; write to it again once the transfer is over.",
            )
        }
        refuseIf(members?.isActiveMember(orgId, recipient.ownerId) == false) {
            conflict("recipient_unavailable", "The owner of that session is no longer an active member.")
        }
        return recipient
    }

    /** Journals the message (`cloud.session.agent_message`), never its text. */
    @Suppress("LongParameterList") // What the entry names.
    private suspend fun record(
        author: AgentMessageAuthor,
        recipient: CloudSession,
        sender: CloudSession,
        messageId: String,
        expectsReply: Boolean,
        question: Wait?,
    ) {
        audit.record(
            OrgAuditRecord(
                orgId = recipient.orgId,
                actor = author.principal,
                event = "cloud.session.agent_message",
                subjectType = "cloud_session",
                subjectId = recipient.id.toString(),
                details = auditDetails(
                    "messageId" to messageId,
                    "fromSessionId" to sender.id,
                    "recipientOwner" to recipient.ownerId,
                    "expectsReply" to expectsReply,
                    "replyTo" to question?.id,
                ),
            ),
        )
    }

    /** The reply closes the open question it answers; anything else is queued on the recipient session. */
    @Suppress("LongParameterList") // What the message is made of.
    private suspend fun deliver(
        authorId: String,
        recipient: CloudSession,
        question: Wait?,
        from: AgentMessageSender,
        messageId: String,
        expectsReply: Boolean,
        text: String,
    ): Pair<String?, Boolean> {
        val resolved = question?.takeIf { it.status == WaitStatus.OPEN }?.let { open ->
            val values = mapOf(
                AgentMessages.TEXT to JsonPrimitive(text),
                AgentMessages.MESSAGE_ID to JsonPrimitive(messageId),
                AgentMessages.FROM_SESSION to JsonPrimitive(from.sessionId),
                AgentMessages.FROM_SESSION_NAME to JsonPrimitive(from.sessionName),
                AgentMessages.FROM_MEMBER to JsonPrimitive(from.login),
                AgentMessages.EXPECTS_REPLY to JsonPrimitive(expectsReply),
            )
            replies.reply(recipient.orgId, open.id, values, authorId)
        }
        // The reply wakes the session that asked, through the wait it was waiting on.
        if (resolved != null) return resolved.id.toString() to false
        val note = question?.let { "the question this answers had already closed" }
        val replyTo = question?.let { it.id.toString() }
        val message = AgentMessages.message(from, messageId, replyTo, expectsReply, text, note)
        conversation.queueAgentMessage(recipient, message, AgentMessages.clientKey(messageId))
        return null to (question != null)
    }

    /** The sending session: a session's agent token's own, or one of the caller's sessions named by the request. */
    private suspend fun sender(author: AgentMessageAuthor, named: String?): CloudSession {
        val own = author.ownSession
        refuseIf(own == null && named == null) {
            invalid("invalid_message", "Name the session you write from (fromSessionId).")
        }
        // A session's agent token writes from its session; naming another one finds nothing.
        val id = if (named == null) own else Uuid.parseOrNull(named)?.takeIf { own == null || it == own }
        val session = id?.let { sessions.get(author.caller.orgId, it) }
            ?.takeIf { it.ownerId == author.caller.memberId } ?: throw notFound()
        refuseIf(ended(session)) { conflict("session_ended", "Your session has ended.") }
        return session
    }

    /** The question [id] names: a message that session sent to the recipient and waits an answer for. */
    private suspend fun question(orgId: Uuid, id: Uuid, recipient: CloudSession, sender: CloudSession): Wait =
        replies.find(orgId, id)?.takeIf { wait ->
            wait.sessionId == recipient.id.toString() &&
                wait.question.refs.any { it.id == sender.id.toString() }
        } ?: throw AgentMessageException(
            ErrorKind.UNPROCESSABLE,
            "invalid_reply",
            "replyTo names a message that session sent to yours and waits an answer for.",
        )

    private suspend fun loginOf(orgId: Uuid, memberId: String): String {
        val id = Uuid.parseOrNull(memberId) ?: return memberId
        return logins?.let { it.loginsOf(orgId, listOf(id))[id] } ?: memberId
    }

    private fun validated(request: AgentMessageRequest): Long {
        val text = request.text
        val control = text.any { it.isISOControl() && it != '\n' && it != '\t' && it != '\r' }
        refuseIf(text.isBlank() || text.length > AgentMessages.MAX_TEXT || control) {
            invalid("invalid_message", "A message is 1 to ${AgentMessages.MAX_TEXT} characters of text.")
        }
        val timeout = request.timeoutSeconds ?: DEFAULT_TIMEOUT_SECONDS
        refuseIf(timeout !in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) {
            invalid("invalid_message", "timeoutSeconds is $MIN_TIMEOUT_SECONDS seconds to 7 days.")
        }
        refuseIf(request.clientMessageId?.let(KEY::matches) == false) {
            invalid("invalid_message", "clientMessageId is 1 to 64 letters, digits or . _ : -.")
        }
        return timeout
    }

    /** The bounds of a message, as TeamCode's. */
    companion object {
        /** The messages a sending session sends in an hour. */
        const val MAX_PER_HOUR = 30

        /** How long the sender waits for a reply by default. */
        const val DEFAULT_TIMEOUT_SECONDS = 86_400L

        /** The shortest wait for a reply. */
        const val MIN_TIMEOUT_SECONDS = 60L

        /** The longest wait for a reply: seven days. */
        const val MAX_TIMEOUT_SECONDS = 604_800L

        private val KEY = Regex("[A-Za-z0-9._:-]{1,64}")
        private val sha256 = CryptographyProvider.Default.get(SHA256).hasher()

        private fun ended(session: CloudSession) =
            session.state.isFinal || session.desiredState == DesiredState.TERMINATED

        /**
         * The id of a message that waits for no reply, sent again with one `clientMessageId` by one member: the same.
         */
        private fun stableId(seed: String): String {
            val digest = sha256.hashBlocking("ostrom-agent-message:$seed".encodeToByteArray())
            return Uuid.fromByteArray(digest.copyOf(Uuid.SIZE_BYTES)).toString()
        }

        private fun notFound() = AgentMessageException(ErrorKind.NOT_FOUND, "not_found", "Session not found.")

        /** Refuses with [error] when [condition] holds. */
        private inline fun refuseIf(condition: Boolean, error: () -> AgentMessageException) {
            if (condition) throw error()
        }

        private fun invalid(type: String, message: String) =
            AgentMessageException(ErrorKind.INVALID_REQUEST, type, message)

        private fun conflict(type: String, message: String) = AgentMessageException(ErrorKind.CONFLICT, type, message)
    }
}
