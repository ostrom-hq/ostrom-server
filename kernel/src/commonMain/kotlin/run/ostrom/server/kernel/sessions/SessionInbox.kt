// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.kernel.sessions

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal

/**
 * The messages queued on a session that no runner reads (TeamCode #292, docs/sessions.md « A local run as a
 * recipient »): a message from another session to a local session is queued like any session's input, and its
 * `ostrom <agent>` launch reads it at its stops through the waits' wake (`POST /api/v1/waits/wake`), with the answers
 * to its waits. The runners module binds it; unbound, nothing is queued for a launch.
 */
fun interface SessionInbox {
    /**
     * Hands over what is queued for the session an agent token runs in, each message once, oldest first.
     *
     * @param principal An agent token's principal.
     * @param limit The most messages.
     *
     * @return The messages; none for a session a runner reads (cloud, remote), or a token that runs in no session.
     */
    suspend fun take(principal: AuthenticatedPrincipal, limit: Int): List<String>
}
