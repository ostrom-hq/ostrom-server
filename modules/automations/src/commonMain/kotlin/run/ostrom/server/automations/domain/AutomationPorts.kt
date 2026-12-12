// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The automations and their runs. A name is unique per owner: a duplicate is refused by the store (409). */
@Suppress("TooManyFunctions") // One port for the two tables of a feature, as WaitsRepository.
interface AutomationsRepository {
    /** Stores [automation] unless its owner has [maxPerOwner] already; false then. */
    suspend fun createWithinLimit(automation: Automation, maxPerOwner: Int): Boolean

    /** The automation [id] of [orgId]. */
    suspend fun get(orgId: Uuid, id: Uuid): Automation?

    /** The automation [id], whatever its organization (the webhook knows no organization before its proof). */
    suspend fun getById(id: Uuid): Automation?

    /** The automations of [orgId], of [owner] when given, newest first, after [before]. */
    suspend fun list(orgId: Uuid, owner: String?, before: Uuid?, limit: Int): List<Automation>

    /**
     * Writes [automation] if the stored one is still [expected] (same version and last change).
     *
     * @return The written automation, or null when it changed or is gone.
     */
    suspend fun update(automation: Automation, expected: Automation): Automation?

    /** Deletes the automation and its runs; false when there was none. */
    suspend fun delete(orgId: Uuid, id: Uuid): Boolean

    /**
     * Records [run], unless its automation already has a run with the same delivery key.
     *
     * @return [run], or the earlier run with its delivery key.
     */
    suspend fun insertRun(run: AutomationRun): AutomationRun

    /**
     * Writes the end of a queued [run] (started, with its session or workflow run, failed or skipped), and drops the
     * prompt it kept.
     *
     * @return False when the run is no longer queued (it was cancelled meanwhile): nothing is written.
     */
    suspend fun updateRun(run: AutomationRun): Boolean

    /**
     * Writes [run], ended by a cancel, if it is still in [expected].
     *
     * @return False when it is not (another replica or request ended it first): nothing is written.
     */
    suspend fun endRun(run: AutomationRun, expected: RunStatus): Boolean

    /** The run [id] of [automationId] (of [orgId]). */
    suspend fun findRun(orgId: Uuid, automationId: Uuid, id: Uuid): AutomationRun?

    /**
     * Keeps [prompt] with the queued run [runId] while it waits for its owner's capacity; any end of the run drops it.
     */
    suspend fun park(orgId: Uuid, runId: Uuid, prompt: String)

    /** The queued runs waiting for capacity, oldest first, at most [limit] across organizations. */
    suspend fun parked(limit: Int): List<AutomationRun>

    /**
     * Takes the prompt of a waiting run, once.
     *
     * @return The prompt, or null when another replica took it or the run is no longer queued.
     */
    suspend fun takeParked(orgId: Uuid, runId: Uuid): String?

    /** The sessions of the started runs of [owner]'s automations recorded since [since], newest first. */
    suspend fun startedSessions(orgId: Uuid, owner: String, since: Instant, limit: Int): List<String>

    /**
     * The started runs of workflow actions, whose workflow run has not ended yet as far as they know: those the
     * scheduler follows until their workflow run ends. At most [limit] of each organization, least recently followed
     * first, each marked followed at [now]: a run still waiting goes behind the others, so every run is seen in turn.
     */
    suspend fun followed(now: Instant, limit: Int): List<FollowedRun>

    /** The workflow run of the latest started run of [automationId] (of [orgId]) other than [except]. */
    suspend fun latestWorkflowRun(orgId: Uuid, automationId: Uuid, except: Uuid): String?

    /** The name of an automation of [orgId] whose action starts [workflowId], or null when none does. */
    suspend fun automationStarting(orgId: Uuid, workflowId: String): String?

    /** The run of [automationId] (of [orgId]) with [deliveryKey]. */
    suspend fun findRunByDelivery(orgId: Uuid, automationId: Uuid, deliveryKey: String): AutomationRun?

    /** The runs of [automationId], newest first, after [before]. */
    suspend fun listRuns(orgId: Uuid, automationId: Uuid, before: Uuid?, limit: Int): List<AutomationRun>

    /** Whether [id] is a run of [automationId], of [orgId]. */
    suspend fun hasRun(orgId: Uuid, automationId: Uuid, id: Uuid): Boolean

    /** How many runs of [automationId] (of [orgId]) from [sources] and in [statuses] were recorded since [since]. */
    suspend fun countRuns(
        orgId: Uuid,
        automationId: Uuid,
        since: Instant,
        sources: Set<RunSource>,
        statuses: Set<RunStatus>,
    ): Int

    /** The session of the latest started run of [automationId] (of [orgId]) other than [except]. */
    suspend fun latestSession(orgId: Uuid, automationId: Uuid, except: Uuid): String?

    /**
     * Claims the enabled crons due at [now] (at most [limit], each by one replica): for each, [decide] gives its next
     * slot and the run to record, both written in the claim's transaction. [decide] is plain computation (it runs
     * inside the transaction).
     *
     * @return The runs recorded, with their automation and slot.
     */
    suspend fun claimDue(
        now: Instant,
        limit: Int,
        decide: (Automation, Instant) -> CronClaim,
    ): List<ClaimedRun>

    /** Deletes the runs recorded before [before] (the history keeps 14 days). */
    suspend fun deleteRunsBefore(before: Instant)

    /**
     * Marks failed the runs still queued since before [before]: `capacity_timeout` for one that waited for its owner's
     * capacity, `interrupted` for the others; a waiting run's prompt is dropped.
     */
    suspend fun failQueuedBefore(before: Instant, now: Instant)
}

/**
 * A started run of a workflow action, which the scheduler follows until its workflow run ends.
 *
 * @property run The run.
 * @property workflowRunId Its workflow run.
 */
data class FollowedRun(val run: AutomationRun, val workflowRunId: String)

/**
 * What a due cron does.
 *
 * @property nextRunAt Its next slot (none when it never runs again).
 * @property run The run to record, or none when the slot is skipped.
 * @property pause Pauses the automation (its stored schedule no longer reads).
 */
data class CronClaim(val nextRunAt: Instant?, val run: AutomationRun?, val pause: Boolean = false)

/**
 * A cron run recorded by a claim.
 *
 * @property automation Its automation.
 * @property run The run, queued.
 * @property slot The slot it runs for.
 */
data class ClaimedRun(val automation: Automation, val run: AutomationRun, val slot: Instant)

/**
 * A cloud session to start for a run, as the automation's owner.
 *
 * @property orgId The organization.
 * @property owner The member it runs as.
 * @property automationId The automation (a label of the session).
 * @property runId The run.
 * @property name The session's name.
 * @property action The agent, model, effort and runtime cap.
 * @property prompt The rendered prompt.
 * @property test Whether the run is an administrator's test ([RunSource.TEST]), labelled as such on the session.
 */
data class LaunchRequest(
    val orgId: Uuid,
    val owner: String,
    val automationId: Uuid,
    val runId: Uuid,
    val name: String,
    val action: AutomationAction,
    val prompt: String,
    val test: Boolean = false,
)

/** What starting a session gave. */
sealed interface LaunchResult {
    /** The session exists. */
    data class Started(val sessionId: String) : LaunchResult

    /** It could not be created; [reason] is a stable code (`cloud_session_limit`…). */
    data class Refused(val reason: String) : LaunchResult
}

/** Starts the sessions of runs; bound by the module that serves cloud sessions. */
interface AutomationLauncher {
    /** Starts a session. */
    suspend fun launch(request: LaunchRequest): LaunchResult

    /** Whether the session still works (an overlapping trigger is then skipped, and it counts in its owner's cap). */
    suspend fun isWorking(orgId: Uuid, sessionId: String): Boolean

    /**
     * Pauses the session [sessionId] of [owner] (a cancelled run): the agent stops, the workspace stays.
     *
     * @return False when the session is gone or over, so there is nothing to pause.
     */
    suspend fun pause(orgId: Uuid, owner: String, sessionId: String): Boolean
}

/** Webhook secrets and signatures. */
interface WebhookSecrets {
    /** The secret of [automationId] at [generation] (`whsec_…`), derived again at each call, never stored. */
    suspend fun secret(automationId: Uuid, generation: Int): String

    /** HMAC-SHA256 of [data] keyed with [secret]. */
    suspend fun sign(secret: String, data: ByteArray): ByteArray

    /** The SHA-256 of [data], in hexadecimal. */
    suspend fun digest(data: ByteArray): String
}

/** How many automation runs of one member may work at once, a cloud setting of the organization. */
fun interface AutomationLimits {
    /**
     * The cap (TeamCode's `maxRunningAutomationsPerMember`, 2 by default): a run over it stays queued.
     *
     * @param orgId The organization.
     */
    suspend fun maxRunningPerMember(orgId: Uuid): Int
}
