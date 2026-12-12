// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.kernel.sessions

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import kotlin.uuid.Uuid

/**
 * What the devices list needs of the sessions (`devices.details.v1`, TeamCode #290): the member a session's agent
 * token acts for and the device its session runs on, so it lists its owner's devices, and how many sessions each
 * device hosts in an organization (`?include=sessions`). The runners module binds it; unbound, the identity module
 * lists no device to an agent token and counts no hosted session.
 */
interface SessionDevices {
    /**
     * Reads a session's agent token (scope `sessions:session`) as its owner.
     *
     * @param principal An agent token's principal.
     *
     * @return Its organization, member and the device its session runs on.
     *
     * @throws run.ostrom.server.kernel.errors.OstromException 403 `credential_scope` when the principal is no agent
     *   token with that scope, its launch ended, or it runs in no session.
     */
    suspend fun owner(principal: AuthenticatedPrincipal): SessionOwner

    /**
     * Counts the sessions each device hosts in an organization, in one read: every live status but paused, and
     * paused; ended ones are not counted.
     *
     * @param orgId The organization.
     * @param deviceIds The devices.
     *
     * @return Every device's counts, zero for one that hosts none.
     */
    suspend fun hosted(orgId: Uuid, deviceIds: Collection<Uuid>): Map<Uuid, HostedSessionCount>
}

/**
 * The member a session's agent token acts for.
 *
 * @property orgId Its organization.
 * @property memberId The member who owns the session.
 * @property deviceId The device the session runs on; null for a cloud session.
 */
data class SessionOwner(val orgId: Uuid, val memberId: String, val deviceId: Uuid?)

/**
 * The sessions a device hosts (TeamCode's `HostedSessions`).
 *
 * @property running Every live status but paused.
 * @property paused Paused.
 */
data class HostedSessionCount(val running: Int, val paused: Int)
