// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

/** The clock's side of the waits that resolve by themselves: a time that came, an event that never arrived. */
interface ResolveDueWaitsUseCase {
    /**
     * One pass: resolves the open waits for a time or an event whose instant has come, of every organization, at most
     * [BATCH], and marks each for its session's wake.
     *
     * @return How many it resolved; another replica's pass may have resolved the others.
     */
    suspend fun pass(): Int

    /** The bounds of a pass. */
    companion object {
        /** The most waits one pass resolves. */
        const val BATCH = 50
    }
}

/**
 * [ResolveDueWaitsUseCase] (TeamCode's `WaitService.resolveDue`). Each wait is one conditional update on its being
 * open and due, so replicas that pass together, or an event and its timeout, resolve it once; the wake reads the
 * answer the update wrote (`wake_pending`), so nothing is owed between the two.
 *
 * @param repository Where waits are stored.
 * @param events Told of each resolution, as of an answer.
 * @param clock The time.
 */
class ResolveDueWaitsUseCaseImpl(
    private val repository: TimedWaitsRepository,
    private val events: WaitEvents,
    private val clock: Clock,
) : ResolveDueWaitsUseCase {
    override suspend fun pass(): Int {
        val now = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
        var failure: Exception? = null
        // One wait that fails stops none of the others; the first failure is thrown after the pass, to be logged.
        val resolved = repository.due(now, ResolveDueWaitsUseCase.BATCH).count { due ->
            try {
                settle(due, now)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = failure ?: error
                false
            }
        }
        // Secrets past their lifetime are deleted whether used or not (a handful of rows, by index).
        try {
            repository.purgeSecrets(now, ResolveDueWaitsUseCase.BATCH)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = failure ?: error
        }
        failure?.let { throw it }
        return resolved
    }

    private suspend fun settle(due: DueWait, now: Instant): Boolean {
        // An event and a reply from another session time out; a time is reached.
        val timedOut = due.resolver != WaitResolver.TIME
        val action = if (timedOut) TimedWaitRules.TIMED_OUT else TimedWaitRules.TIME_REACHED
        val answer = WaitAnswer(action, emptyMap(), TimedWaitRules.SYSTEM, now)
        val resolved = repository.settle(due.orgId, due.id, answer, due = true)
        return resolved?.also { events.resolved(it) } != null
    }
}
