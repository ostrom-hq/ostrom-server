// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations.domain

/**
 * What the server does when a person answers a wait of a kind it made, before the session is woken (TeamCode's
 * `WaitAnswerReaction`): a session's request to start another (`runners.cloud.startrequests.v1`), which the runners
 * module binds. The answer is stored first without waking its session; [answered] runs, its line is kept with the
 * wait ([Wait.outcome]) and the wake message ends with it (`result: <line>`), then the session is woken. When the
 * server stopped in between, the same answer sent again runs it again: it must be idempotent per wait.
 */
interface WaitAnswerReaction {
    /**
     * @param wait A wait, open or answered.
     * @return Whether it is a wait this reaction answers to.
     */
    fun reacts(wait: Wait): Boolean

    /**
     * Acts on the answer of a wait it [reacts] to.
     *
     * @param wait The wait, answered.
     * @return What was done, or why it could not be, in one line; null when there was nothing to do (a refusal).
     */
    suspend fun answered(wait: Wait): String?
}

/** No reaction: the module that would bind one runs without what it needs. */
object NoWaitAnswerReaction : WaitAnswerReaction {
    override fun reacts(wait: Wait): Boolean = false

    override suspend fun answered(wait: Wait): String? = null
}
