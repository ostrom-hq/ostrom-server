// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * A cloud session: an agent that runs in a pod (or a local Docker container) the server starts, with a workspace
 * that survives pauses. The session is the durable identity; each start of a pod is an execution, numbered by
 * [epoch], so that a runner of an older execution can never act on the session again.
 *
 * API routes only write [desiredState]; the reconciler moves [state] towards it.
 *
 * @property id The session id.
 * @property orgId The organization the session belongs to; every query filters on it.
 * @property ownerId The member the session runs for.
 * @property name A label chosen by the owner.
 * @property agent The agent the runner starts in the terminal.
 * @property repository The repository cloned into the workspace at the first start, if any.
 * @property state Where the session is.
 * @property desiredState Where the owner wants it.
 * @property phase A detail of [state] for humans (`starting_runner`, `idle_timeout`…); clients tolerate unknown
 *   values.
 * @property epoch The number of the current (or last) execution; 0 before the first one.
 * @property generation Incremented by every write, for compare-and-set.
 * @property failure Why the session failed, or why its last start or run stopped.
 * @property limits The bounds the session runs under, copied from the plan at creation.
 * @property createdAt When the session was created.
 * @property updatedAt When the session last changed.
 * @property executionStartedAt When the current execution was started, null while none runs.
 * @property readyAt When the runner of the current execution reported ready.
 * @property lastHeartbeatAt The last heartbeat of the current execution's runner.
 * @property lastActivityAt The last request to the model, terminal input, or the moment the session became ready.
 * @property pausedAt When the session was last paused.
 * @property terminatedAt When the session was terminated.
 * @property runnerTokenHash The SHA-256 (hex) of the current execution's runner token; null while none runs.
 * @property runnerStoppedAt When the runner of the current execution reported its agent stopped (pause drained).
 * @property pausingSince When the session entered `pausing`, for the pause deadline.
 * @property model The model the agent starts with, if chosen.
 * @property prompt The first message the agent receives at the first start, if any.
 * @property runnerId The registered runner its current execution was handed to: named on a read of the session
 *   ([GetCloudSessionUseCase]), never stored with it; null on the cluster's or this server's Docker.
 * @property githubAccess Whose GitHub access the session's Git and `gh` use.
 * @property backgroundSince When the current execution's runner started reporting the agent's background work without
 *   a break ([BackgroundWork]); null before any report.
 * @property backgroundSeenAt The last heartbeat of the current execution that reported background work.
 * @property environment The preparation recipe asked for at creation, never edited; null when none was
 *   ([CloudEnvironmentRules.effective] gives the one the runner prepares).
 * @property profile What a Kubernetes session runs on, copied from its cloud profile at creation; null on Docker and
 *   registered runners.
 * @property clusterUnreachableSince Since when the steps of the session have found its cluster unreachable without a
 *   break ([RuntimeUnreachableException]); null while it opens. Past a bound, its execution ends without the cluster.
 * @property transferId The accepted transfer the session is moving toward, from its acceptance until the owner changed
 *   or the transfer ended ([CloudTransfer]); the session pauses, then changes owner at that paused boundary.
 * @property untrustedWorkspace Whether another member's execution ran on the workspace since the owner's last ready
 *   one: set when the owner changes, cleared when an execution of the new owner is ready. The runner resets the
 *   agent's settings and each repository's Git configuration before it runs the setup and the agent.
 * @property expiresAt When a paused session is terminated with its workspace (TeamCode's `expiresAt`), from the
 *   instance's paused retention in force when it paused ([PausedRetention]); null while it is not paused, or when
 *   paused sessions are kept. Resuming clears it.
 * @property terminatedReason Why a terminated session ended: [TERMINATED_DELETED] or [TERMINATED_EXPIRED]; null
 *   before it is asked to end.
 * @property expiryBackfill Whether the session was paused before paused sessions expired and has not been given its
 *   expiry yet: set once by the upgrade, cleared by its first step, a pause or a resume. Never served.
 * @property mode How the agent is talked to, fixed at creation: a terminal, or a conversation.
 * @property effort The agent's effort (reasoning level), if chosen.
 * @property permissionBypass The owner's standing approval of tool uses, while it is on.
 * @property waiting Why the agent waits for a person, while it does.
 * @property workspaceDeletion The proof its workspace is gone, provider volume included, on a runtime that
 *   [proves it][RuntimeDriver.provesDeletion] (Kubernetes); null elsewhere, and before it ends.
 * @property kind Where it runs: a pod the server starts, its owner's own device ([SessionKind.REMOTE]), or the
 *   terminal of its owner's `ostrom <agent>` ([SessionKind.LOCAL]).
 * @property host The device a remote session runs on; null for a cloud or a local session.
 * @property createdBy Who created it (`runners.cloud.onbehalf.v1`); null for a session created before it was recorded.
 * @property launchId The `ostrom <agent>` launch a local session is attached to (`runners.cloud.local.v1`); null for
 *   every other kind.
 * @property automationId The automation whose run started it (TeamCode's `automationId`); null for any other session.
 * @property capacityWaitingSince Since when a start waits for its owner's running cap (phase
 *   [CloudSession.WAITING_CAPACITY], TeamCode's `waitingSince`): its place in the owner's queue, oldest first; null
 *   while it does not wait.
 * @property labels Its labels (`runners.cloud.labels.v1`, TeamCode's `labels`), checked by
 *   [run.ostrom.server.kernel.launches.LaunchLabelRules]: given at creation, written with the session, never changed.
 *   Like [runnerId], only the creation carries them: the reads of the repository leave them out (the reconciler, the
 *   runner channel and the heartbeats never need them), and an answer reads them with
 *   [CloudSessionsRepository.labels].
 */
data class CloudSession(
    val id: Uuid,
    val orgId: Uuid,
    val ownerId: String,
    val name: String,
    val agent: AgentKind,
    val repository: RepositorySpec?,
    val state: SessionState,
    val desiredState: DesiredState,
    val phase: String?,
    val epoch: Long,
    val generation: Long,
    val failure: SessionFailure?,
    val limits: SessionLimits,
    val createdAt: Instant,
    val updatedAt: Instant,
    val executionStartedAt: Instant? = null,
    val readyAt: Instant? = null,
    val lastHeartbeatAt: Instant? = null,
    val lastActivityAt: Instant? = null,
    val pausedAt: Instant? = null,
    val terminatedAt: Instant? = null,
    val runnerTokenHash: String? = null,
    val runnerStoppedAt: Instant? = null,
    val pausingSince: Instant? = null,
    val model: String? = null,
    val prompt: String? = null,
    val runnerId: Uuid? = null,
    val githubAccess: GitHubAccessMode = GitHubAccessMode.OWNER,
    val backgroundSince: Instant? = null,
    val backgroundSeenAt: Instant? = null,
    val environment: CloudEnvironmentSpec? = null,
    val profile: SessionProfile? = null,
    val clusterUnreachableSince: Instant? = null,
    val transferId: Uuid? = null,
    val untrustedWorkspace: Boolean = false,
    val expiresAt: Instant? = null,
    val terminatedReason: String? = null,
    val expiryBackfill: Boolean = false,
    val mode: SessionMode = SessionMode.TERMINAL,
    val effort: String? = null,
    val permissionBypass: PermissionBypass? = null,
    val waiting: CloudHumanWait? = null,
    val workspaceDeletion: WorkspaceDeletion? = null,
    val kind: SessionKind = SessionKind.CLOUD,
    val host: RemoteHost? = null,
    val createdBy: CloudAttribution? = null,
    val launchId: String? = null,
    val automationId: Uuid? = null,
    val capacityWaitingSince: Instant? = null,
    val labels: Map<String, String> = emptyMap(),
) {
    /** Its workspace's deletion while it is pending or blocked, and so looked at again until it is proven gone. */
    val cleanup: WorkspaceDeletion?
        get() = workspaceDeletion?.takeIf { it.state == DeletionState.PENDING || it.state == DeletionState.BLOCKED }

    /**
     * Whether the runner of the current start reported a failed preparation (or the server found one): the
     * session is never reported ready, and the reconciler stops the execution.
     */
    val preparationFailed: Boolean
        get() = (state == SessionState.CREATING || state == SessionState.RESUMING) &&
            failure?.code == CloudEnvironmentRules.PREPARATION_FAILED

    /** Constants and readers of the enclosing type. */
    companion object {
        /** A session its owner or an administrator deleted. */
        const val TERMINATED_DELETED: String = "deleted"

        /** A paused session whose retention ran out ([expiresAt]). */
        const val TERMINATED_EXPIRED: String = "expired"

        /** The phase of a start that waits for its owner's running cap (TeamCode's). */
        const val WAITING_CAPACITY: String = "waiting_capacity"
    }
}

/**
 * Who created a cloud session (`runners.cloud.onbehalf.v1`, TeamCode's attribution).
 *
 * @property initiatorId The member who made the request.
 * @property credentialId The id of the credential they used, never the token itself; null when the server itself
 *   created it (a workflow run, an automation).
 * @property effectiveMemberId The member it was created for, its first owner.
 */
data class CloudAttribution(val initiatorId: String, val credentialId: String?, val effectiveMemberId: String)

/**
 * Whose GitHub access a session's Git and `gh` use, through the runner's credential socket (the agent never holds a
 * token). A session runs for its owner only, so [OWNER] and [SHARED] hand out the same link today; [SHARED] says the
 * owner accepts that whoever shares the session's terminal acts with it.
 *
 * @property wire The stable name in the API and the database.
 */
enum class GitHubAccessMode(val wire: String) {
    /** The owner's linked account (the default). */
    OWNER("owner"),

    /** The owner's linked account, the terminal shared. */
    SHARED("shared"),

    /** No GitHub credential: public repositories only. */
    NONE("none"),
    ;

    /** Constants and readers of the enclosing type. */
    companion object {
        /**
         * @param wire A stored or requested name.
         * @return The mode, or null when the name is unknown.
         */
        fun fromWire(wire: String): GitHubAccessMode? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The states of a session. The reconciler alone moves a session between them, checked by [SessionStateMachine].
 *
 * @property wire The stable name in the API and the database.
 */
enum class SessionState(val wire: String) {
    /** Accepted; the workspace and the first execution are being started. */
    CREATING("creating"),

    /** The runner reported ready: the agent runs and terminals can attach. */
    RUNNING("running"),

    /** The runner is stopping the agent before its execution ends. */
    PAUSING("pausing"),

    /** No execution; the workspace is kept. */
    PAUSED("paused"),

    /** A new execution is starting on the kept workspace. */
    RESUMING("resuming"),

    /**
     * The owner is changing at a paused boundary: no execution, the recipient checked again, then one write changes
     * the owner. Refuses resumes, wakes and new transfers; bounded by [CompleteCloudTransferUseCase.DEADLINE].
     */
    TRANSFERRING("transferring"),

    /** Deleted: no execution, workspace deleted. Final. */
    TERMINATED("terminated"),

    /** Unusable: the first start failed. The workspace is deleted. Final. */
    FAILED("failed"),
    ;

    /** Whether the session holds or is about to hold an execution, and so counts towards the running cap. */
    val holdsExecution: Boolean get() = this == CREATING || this == RUNNING || this == PAUSING || this == RESUMING

    /** Whether the session is over. */
    val isFinal: Boolean get() = this == TERMINATED || this == FAILED

    /** Constants and readers of the enclosing type. */
    companion object {
        /**
         * Reads a state from its wire name.
         *
         * @param wire The stable name.
         *
         * @return The state.
         *
         * @throws IllegalArgumentException When the name is unknown.
         */
        fun fromWire(wire: String): SessionState =
            entries.firstOrNull { it.wire == wire } ?: throw IllegalArgumentException("Unknown session state $wire.")
    }
}

/**
 * Where the owner wants the session.
 *
 * @property wire The stable name in the API and the database.
 */
enum class DesiredState(val wire: String) {
    RUNNING("running"),
    PAUSED("paused"),
    TERMINATED("terminated"),
    ;

    /** Constants and readers of the enclosing type. */
    companion object {
        /**
         * Reads a desired state from its wire name.
         *
         * @param wire The stable name.
         *
         * @return The desired state.
         *
         * @throws IllegalArgumentException When the name is unknown.
         */
        fun fromWire(wire: String): DesiredState =
            entries.firstOrNull { it.wire == wire } ?: throw IllegalArgumentException("Unknown desired state $wire.")
    }
}

/**
 * The agents a cloud session can run. The runner image carries each of them; the runner starts [command] in the
 * session's terminal.
 *
 * @property wire The stable name in the API and the database.
 * @property command The program the runner starts.
 */
enum class AgentKind(val wire: String, val command: String) {
    CLAUDE("claude", "claude"),
    CODEX("codex", "codex"),
    OPENCODE("opencode", "opencode"),
    GEMINI("gemini", "gemini"),

    /** A plain shell, to prepare a workspace or debug an image. */
    SHELL("shell", "bash"),
    ;

    /** Constants and readers of the enclosing type. */
    companion object {
        /**
         * Reads an agent from its wire name.
         *
         * @param wire The stable name.
         *
         * @return The agent, or null when the name is unknown.
         */
        fun fromWire(wire: String): AgentKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A repository the runner clones into the workspace at the first start.
 *
 * @property url The HTTPS URL of a GitHub repository.
 * @property ref The branch, tag or commit to check out; the default branch when null.
 */
data class RepositorySpec(
    val url: String,
    val ref: String?,
)

/**
 * Why a session failed or stopped.
 *
 * @property code A stable snake_case key (`start_failed`, `execution_lost`, `idle_timeout`, `max_duration`,
 *   `hours_exhausted`, `preparation_failed`, `cluster_unavailable`, `namespace_not_allowed`, `storage_class_missing`,
 *   `storage_class_retains_volumes`; a workspace deletion's `volume_retained`, `volume_deletion_stalled`).
 * @property message A sentence for humans, never a raw error of the cluster nor a runner's text.
 * @property retryable Whether trying again may succeed, for `preparation_failed` (a clone, a fetch, GitHub).
 */
data class SessionFailure(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
)

/**
 * The bounds a session runs under, copied from the organization's plan when it is created so that a plan change
 * never alters a running session by surprise.
 *
 * @property idleTimeoutMinutes Minutes without a request to the model nor terminal input before the session pauses.
 * @property maxRunMinutes Minutes one execution may run before it pauses.
 * @property restrictedEgress Whether the pod's outbound traffic is limited (free plan).
 */
data class SessionLimits(
    val idleTimeoutMinutes: Int,
    val maxRunMinutes: Int,
    val restrictedEgress: Boolean,
)
