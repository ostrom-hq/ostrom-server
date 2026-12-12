// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import run.ostrom.core.api.models.CloudSessionLabels
import run.ostrom.server.automations.domain.StartRequestWait
import run.ostrom.server.automations.domain.StartRequestWaits
import run.ostrom.server.automations.domain.Wait
import run.ostrom.server.automations.domain.WaitAction
import run.ostrom.server.automations.domain.WaitAnswerReaction
import run.ostrom.server.automations.domain.WaitField
import run.ostrom.server.automations.domain.WaitFieldType
import run.ostrom.server.automations.domain.WaitRef
import run.ostrom.server.automations.domain.WaitSpec
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.DaemonFolder
import run.ostrom.server.kernel.auth.DeviceDaemons
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.auth.OwnedDevice
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * What a session asks when it starts another one (`POST /api/v1/cloud/sessions`, `kind: remote`, with its own agent
 * token): the device, folder, model and permission mode may be left out, and then come from the asking session.
 *
 * @property name A label; the folder's name when absent.
 * @property agent The agent's wire name.
 * @property model The model, the asking session's when it runs the same agent.
 * @property effort The agent's effort, if chosen.
 * @property permissionMode `ask` or `bypass`; the asking session's own when absent.
 * @property message What the new session is for, its first message.
 * @property deviceId One of the owner's devices; the asking session's when absent.
 * @property folderId One of that device's published folders; the asking session's when it runs on the same device.
 * @property labels The new session's labels, besides [SessionStartsImpl.PARENT_LABEL], which names the asking session.
 */
data class SessionStartRequest(
    val name: String?,
    val agent: String,
    val model: String?,
    val effort: String?,
    val permissionMode: String?,
    val message: String?,
    val deviceId: String?,
    val folderId: String?,
    val labels: Map<String, String> = emptyMap(),
)

/** What came of a session's request to start another. */
sealed interface SessionStartOutcome {
    /**
     * The owner approves the asking session's tool uses in advance ([PermissionBypass]): the session was created.
     *
     * @property creation The session, and whether the request replays an earlier one.
     */
    data class Started(val creation: KeyedCreation) : SessionStartOutcome

    /**
     * The owner is asked first.
     *
     * @property waitId The wait they answer; the asking session is woken with what came of it.
     * @property replayed Whether an earlier request with the same key opened it.
     */
    data class AwaitingApproval(val waitId: Uuid, val replayed: Boolean) : SessionStartOutcome
}

/**
 * A refusal of a session's request to start another, with TeamCode's key.
 *
 * @param kind The HTTP status it maps to.
 * @param type The stable key.
 * @param message What to do.
 */
class SessionStartException(kind: ErrorKind, type: String, message: String) : OstromException(kind, message, type)

/** A session starting another session of its owner (`runners.cloud.startrequests.v1`). */
fun interface StartSessionUseCase {
    /**
     * Starts it at once, or asks the owner first.
     *
     * @param principal The asking session's agent token.
     * @param request What it asks for.
     * @param key The request's `Idempotency-Key`.
     * @return The session started, or the owner's wait.
     * @throws SessionCredentialScopeException When the principal is not a session's own agent token (403).
     * @throws SessionStartException `session_not_running` (409), `invalid_effective_member` (422),
     *   `invalid_device`, `invalid_folder`, `invalid_message`, `invalid_permission_mode` (400) or
     *   `permission_mode_above_parent` (403).
     * @throws RemoteSessionException The refusals of a remote session's creation (its device, folder and draft).
     * @throws run.ostrom.server.automations.domain.WaitLimitException When the asking session holds as many open
     *   waits as it may.
     */
    suspend operator fun invoke(
        principal: AuthenticatedPrincipal,
        request: SessionStartRequest,
        key: String,
    ): SessionStartOutcome
}

/**
 * Sessions started by a session (TeamCode's `SessionStarts`, docs/cloud-sessions.md « Sessions started by a
 * session »). Nothing here creates a session itself: [CreateRemoteSessionUseCase], the path of
 * `POST /api/v1/cloud/sessions`, does, with its own checks (an own device, its daemon online, a published folder)
 * and its idempotency, as the owner on the server credential [CREDENTIAL]. Before that, the owner approves through
 * an ordinary wait of the asking session, whose fields hold what will be started (they may edit the name, message,
 * agent, model and permission mode; device and folder are fixed), with three actions: refuse, approve, or approve
 * and turn on the asking session's [PermissionBypass], the standing approval of its tool uses, after which its
 * requests are created at once. A started session never inherits it.
 *
 * The child's permission mode never exceeds the asking session's: a remote session's own mode, `bypass` for a cloud
 * session (its pod runs without prompts), `ask` for a local one (the server does not know how `ostrom <agent>` was
 * launched). It is checked again when the answer arrives, from the wait's session, so a wait shaped like this one by
 * other means gains nothing.
 *
 * Ostrom's wait options are plain values: the device and folder options are their ids, their names in the fields' help.
 * The started session carries the label [PARENT_LABEL], the asking session's id, and its first message ends with a
 * line naming the asking session, so that it knows whom to report to (TeamCode's). The request's own labels are kept
 * when it is created at once; a start the owner approves carries [PARENT_LABEL] only, as TeamCode's.
 *
 * @param agents Reads the asking session's agent token.
 * @param sessions The sessions.
 * @param create Creates the session.
 * @param conversation Turns the asking session's standing approval on.
 * @param waits Opens the owner's wait.
 * @param daemons The daemons of the owner's devices; null where the identity module keeps none, and no session is
 *   started (`device_target_unsupported`).
 * @param members The owner's account and whether they are still an active member; null where the orgs module is
 *   absent, and no owner is (`invalid_effective_member`).
 * @param logins The owner's login, named in the first message.
 * @param clock The time.
 */
@Suppress("LongParameterList") // One port per collaborator, wired in the composition root.
class SessionStartsImpl(
    private val agents: SessionAgents,
    private val sessions: CloudSessionsRepository,
    private val create: CreateRemoteSessionUseCase,
    private val conversation: CloudConversationService,
    private val waits: StartRequestWaits,
    private val daemons: DeviceDaemons?,
    private val members: MemberDirectory?,
    private val logins: MemberLogins,
    private val clock: Clock,
) : StartSessionUseCase, WaitAnswerReaction {
    override suspend fun invoke(
        principal: AuthenticatedPrincipal,
        request: SessionStartRequest,
        key: String,
    ): SessionStartOutcome {
        val agent = agents.resolve(principal)
        val parent = sessions.get(agent.caller.orgId, agent.sessionId)
            ?.takeIf { it.ownerId == agent.caller.memberId } ?: throw CloudSessionNotFoundException()
        if (parent.state.isFinal || parent.desiredState == DesiredState.TERMINATED) {
            throw SessionStartException(ErrorKind.CONFLICT, "session_not_running", "This session has ended.")
        }
        val owner = owner(parent)
        val target = target(parent, request)
        val ceiling = ceiling(parent)
        val mode = checkedMode(request.permissionMode ?: ceiling, ceiling)
        val message = request.message?.takeIf { it.isNotBlank() }
            ?: throw invalid("invalid_message", "Send the prompt: what the new session is for.")
        if (message.length > MAX_MESSAGE) {
            throw invalid("invalid_message", "The prompt is at most $MAX_MESSAGE characters.")
        }
        val model = request.model ?: parent.model?.takeIf { request.agent == parent.agent.wire }
        val choice = Choice(request.name, request.agent, model, request.effort, mode, message, request.labels)
        val draft = draft(parent, owner, choice, target)
        RemoteSessionRules.validateRemote(draft)
        // The same checks creation makes, before the owner is asked about a device or folder refused anyway.
        val device = onlineDevice(owner, target.first)
        val folder = DeviceDaemonRules.publishedFolder(device, target.second)
        if (parent.permissionBypass != null) {
            val keyed = keyed("request:${owner.memberId}:$key", draft)
            return SessionStartOutcome.Started(create(owner.caller, owner.principal, draft, keyed))
        }
        val name = request.name ?: folder.name
        val title = "Start \"${line(name)}\" on ${line(device.name)}?"
        val body = "Session **${line(parent.name)}** asks to start a new session on **${line(device.name)}**, in " +
            "**${line(folder.label ?: folder.name)}**. Its first message is below; you may edit it before " +
            "approving. **Approve and don't ask again** also approves every later tool use of this session, " +
            "including the sessions it starts (its permission bypass, which you can turn off in the console)."
        val question = WaitSpec(
            title = title.take(MAX_TITLE),
            body = body,
            fields = fields(choice.copy(name = name), ceiling, device, folder),
            actions = ACTIONS,
            refs = listOf(WaitRef("session", parent.id.toString(), title = line(parent.name))),
        )
        val asked = waits.open(StartRequestWait(parent.orgId, owner.memberId, parent.id.toString(), question, key))
        return SessionStartOutcome.AwaitingApproval(asked.wait.id, asked.replayed)
    }

    override fun reacts(wait: Wait): Boolean = isStart(wait)

    /** The owner answered a start request: nothing on refusal; otherwise the session is created (once). */
    override suspend fun answered(wait: Wait): String? {
        val answer = wait.answer?.takeIf { it.action == APPROVE || it.action == APPROVE_ALWAYS } ?: return null
        return try {
            approved(wait, answer.values, answer.action == APPROVE_ALWAYS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: OstromException) {
            "the session could not be started: ${refused.message} (${refused.type})"
        }
    }

    private suspend fun approved(wait: Wait, values: Map<String, JsonElement>, always: Boolean): String {
        val parent = Uuid.parseOrNull(wait.sessionId.orEmpty())?.let { sessions.get(wait.orgId, it) }
            ?.takeIf { it.ownerId == wait.assignee }
            ?: throw SessionStartException(
                ErrorKind.NOT_FOUND,
                "not_found",
                "The session that asked is gone or changed owner.",
            )
        val owner = owner(parent)
        fun value(id: String): String? {
            val chosen = values[id] ?: wait.question.fields.firstOrNull { it.id == id }?.default
            return chosen?.text()?.takeIf { it.isNotBlank() }
        }
        val mode = checkedMode(value(MODE), ceiling(parent))
        val message = required(value(MESSAGE), "invalid_message", "The first message is empty.")
        val deviceId = required(value(DEVICE), "invalid_device", "The request names no device.")
        val choice = Choice(
            value(NAME) ?: "Started by ${parent.name}",
            value(AGENT) ?: parent.agent.wire,
            value(MODEL),
            null,
            mode,
            message,
        )
        val draft = draft(parent, owner, choice, deviceId to value(FOLDER).orEmpty())
        val device = onlineDevice(owner, deviceId)
        if (always) conversation.setPermissionBypass(owner.caller, owner.principal, parent.id, true)
        val created = create(owner.caller, owner.principal, draft, keyed("wait:${wait.id}", draft)).session
        val standing = if (always) "; your later start requests are approved without asking" else ""
        return "started session \"${line(created.name)}\" (${created.id}) on ${line(device.name)}$standing. " +
            "Write to it with send_message."
    }

    /** The owner's device, its daemon online, as creation checks it. */
    private suspend fun onlineDevice(owner: Owner, deviceId: String): OwnedDevice {
        val daemons = daemons ?: throw RemoteSessionRules.invalid(
            "device_target_unsupported",
            "This server does not start remote sessions on another device.",
        )
        return DeviceDaemonRules.onlineDevice(daemons, owner.userId, deviceId, clock.now())
    }

    /** The device and folder: the asking session's by default, its folder only on its own device. */
    private fun target(parent: CloudSession, request: SessionStartRequest): Pair<String, String> {
        val own = parent.host?.deviceId?.toString()
        val sameDevice = request.deviceId == null || request.deviceId == own
        val deviceId = request.deviceId ?: own ?: throw invalid(
            "invalid_device",
            "This session runs on no device of yours: name the deviceId to start the session on.",
        )
        val folderId = request.folderId ?: parent.host?.folderId?.takeIf { sameDevice }
            ?: throw invalid("invalid_folder", "Name the folderId, one of the folders the device published.")
        return deviceId to folderId
    }

    /** The asking session's owner, still an active member with an account, acting through [CREDENTIAL]. */
    private suspend fun owner(parent: CloudSession): Owner {
        val orgId = parent.orgId
        val memberId = parent.ownerId
        val userId = members?.let { directory ->
            directory.userIdOf(orgId, memberId)?.takeIf { directory.isActiveMember(orgId, memberId) }
        }
            ?: throw SessionStartException(
                ErrorKind.UNPROCESSABLE,
                "invalid_effective_member",
                "The session's owner is no longer an active member.",
            )
        val login = logins.loginsOf(orgId, listOfNotNull(Uuid.parseOrNull(memberId))).values.firstOrNull() ?: memberId
        val principal = AuthenticatedPrincipal(
            subjectId = userId.toString(),
            kind = PrincipalKind.USER,
            scopes = emptySet(),
            credentialId = CREDENTIAL,
            orgId = orgId.toString(),
        )
        return Owner(memberId, userId, login, Caller(orgId, memberId, credentialId = CREDENTIAL), principal)
    }

    private fun draft(parent: CloudSession, owner: Owner, choice: Choice, target: Pair<String, String>) =
        RemoteSessionDraft(
            name = choice.name,
            agent = choice.agent,
            model = choice.model,
            effort = choice.effort,
            prompt = choice.message.trimEnd() + "\n\n---\nThis session was started at the request of session \"" +
                line(parent.name) + "\" (" + parent.id + ") of " + owner.login +
                ". Report to it with send_message when you have something for it.",
            permissionMode = choice.mode,
            deviceId = target.first,
            folderId = target.second,
            // Sorted, so that the draft, and the digest of its key, do not depend on the request's order.
            labels = (choice.labels + (PARENT_LABEL to parent.id.toString())).entries.sortedBy { it.key }
                .associate { it.key to it.value },
        )

    private fun fields(choice: Choice, ceiling: String, device: OwnedDevice, folder: DaemonFolder) = listOf(
        WaitField(NAME, WaitFieldType.TEXT, "Name", default = JsonPrimitive(choice.name), maxLength = MAX_NAME),
        WaitField(
            MESSAGE, WaitFieldType.TEXT, "First message", help = "What the new session is asked to do.",
            default = JsonPrimitive(choice.message), maxLength = MAX_MESSAGE,
        ),
        WaitField(
            DEVICE, WaitFieldType.CHOICE, "Device", help = line(device.name),
            default = JsonPrimitive(device.id.toString()), options = listOf(device.id.toString()),
        ),
        WaitField(
            FOLDER, WaitFieldType.CHOICE, "Folder", help = line(folder.label ?: folder.name),
            default = JsonPrimitive(folder.id), options = listOf(folder.id),
        ),
        WaitField(
            AGENT, WaitFieldType.CHOICE, "Agent", help = "claude: Claude Code; codex: Codex.",
            default = JsonPrimitive(choice.agent), options = AGENTS,
        ),
        WaitField(
            MODEL, WaitFieldType.TEXT, "Model", help = "Empty: the agent's default.",
            default = choice.model?.let(::JsonPrimitive), maxLength = MAX_MODEL,
        ),
        WaitField(
            MODE, WaitFieldType.CHOICE, "Permissions", help = "ask: ask before each tool use; bypass: no prompts.",
            default = JsonPrimitive(choice.mode), options = MODES.take(MODES.indexOf(ceiling) + 1),
        ),
    )

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    /** What the owner chooses, or the request asks for. */
    private data class Choice(
        val name: String?,
        val agent: String,
        val model: String?,
        val effort: String?,
        val mode: String,
        val message: String,
        val labels: Map<String, String> = emptyMap(),
    )

    /** The owner of the asking session, as creation reads them. */
    private data class Owner(
        val memberId: String,
        val userId: Uuid,
        val login: String,
        val caller: Caller,
        val principal: AuthenticatedPrincipal,
    )

    /** The keys and limits of start requests. */
    companion object {
        /** The credential the sessions started this way are created with: the server, for the owner. */
        const val CREDENTIAL = "session-starts"

        /** The label naming the session that asked for this one (TeamCode's `teamcode.parent`). */
        const val PARENT_LABEL = CloudSessionLabels.PARENT
        const val REFUSE = "refuse"
        const val APPROVE = "approve"
        const val APPROVE_ALWAYS = "approve_always"
        const val NAME = "name"
        const val MESSAGE = "message"
        const val DEVICE = "start_device"
        const val FOLDER = "start_folder"
        const val AGENT = "agent"
        const val MODEL = "model"
        const val MODE = "permission_mode"

        /**
         * The longest first message: room for the lines naming the asking session under a remote session's prompt
         * limit (20 000 here; TeamCode keeps 30 000 under its 32 000).
         */
        const val MAX_MESSAGE = 18_000

        private const val MAX_NAME = 120
        private const val MAX_MODEL = 100
        private const val MAX_LINE = 200

        /** The longest title of a wait. */
        private const val MAX_TITLE = 200
        private val AGENTS = listOf(AgentKind.CLAUDE.wire, AgentKind.CODEX.wire)

        /** The permission modes, from the least to the most permissive. */
        private val MODES = listOf(RemoteSessionRules.ASK, RemoteSessionRules.BYPASS)

        private val ACTIONS = listOf(
            WaitAction(REFUSE, "Refuse", style = "danger"),
            WaitAction(APPROVE, "Approve", style = "primary"),
            WaitAction(APPROVE_ALWAYS, "Approve and don't ask again"),
        )
        private val HASHER = CryptographyProvider.Default.get(SHA256).hasher()

        /**
         * @param wait A wait.
         * @return Whether it is a start request's: a session's, with its device and folder fields and its three
         *   actions.
         */
        fun isStart(wait: Wait): Boolean = wait.sessionId != null &&
            wait.question.fields.any { it.id == DEVICE } && wait.question.fields.any { it.id == FOLDER } &&
            wait.question.actions.map { it.id }.toSet() == setOf(REFUSE, APPROVE, APPROVE_ALWAYS)

        /**
         * How far the child's permission mode may go: the asking session's own.
         *
         * @param parent The asking session.
         * @return `bypass` for a cloud session, a remote session's own mode, `ask` for a local session.
         */
        fun ceiling(parent: CloudSession): String = when (parent.kind) {
            SessionKind.CLOUD -> RemoteSessionRules.BYPASS
            SessionKind.REMOTE -> parent.host?.permissionMode ?: RemoteSessionRules.ASK
            SessionKind.LOCAL -> RemoteSessionRules.ASK
        }

        /** @return [mode], one of [MODES] and at most [ceiling]. */
        private fun checkedMode(mode: String?, ceiling: String): String {
            val rank = MODES.indexOf(mode)
            if (rank < 0) throw invalid("invalid_permission_mode", "Use the permission mode ask or bypass.")
            if (rank > MODES.indexOf(ceiling)) {
                throw SessionStartException(
                    ErrorKind.FORBIDDEN,
                    "permission_mode_above_parent",
                    "A session starts sessions with at most its own permission mode.",
                )
            }
            return MODES[rank]
        }

        private fun invalid(type: String, message: String) =
            SessionStartException(ErrorKind.INVALID_REQUEST, type, message)

        /** @return [value], or a 400 [type] when the answer leaves it out. */
        private fun required(value: String?, type: String, message: String): String =
            value ?: throw invalid(type, message)

        private fun line(text: String) = text.filterNot { it.isISOControl() }.take(MAX_LINE)

        /**
         * The creation's key and request digest: the key hashed (a request's own key is up to 128 characters, kept
         * whole), the digest of the draft.
         */
        private fun keyed(key: String, draft: RemoteSessionDraft): Pair<String, String> =
            HASHER.hashBlocking(key.encodeToByteArray()).toHexString() to
                HASHER.hashBlocking(draft.toString().encodeToByteArray()).toHexString()
    }
}
