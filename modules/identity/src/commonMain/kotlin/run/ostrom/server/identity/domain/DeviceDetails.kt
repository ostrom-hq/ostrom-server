// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity.domain

import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException
import run.ostrom.server.kernel.sessions.HostedSessionCount
import run.ostrom.server.kernel.sessions.SessionDevices
import kotlin.uuid.Uuid

// `devices.details.v1` (TeamCode #290, e2830483): the devices list adds, on request, each device's published folders
// and the sessions it hosts, read for all the devices at once; and a session's own agent token lists its owner's
// devices, `current` marking the one its session runs on.

/**
 * What a devices list may add to each device (`?include=folders,sessions`, TeamCode's `DeviceDetail`).
 *
 * @property wire Its value in `include`.
 */
enum class DeviceDetail(val wire: String) {
    /** The folders its daemon published. */
    FOLDERS("folders"),

    /** The sessions it hosts, running and paused. */
    SESSIONS("sessions"),
    ;

    /** Constants and readers of the enclosing type. */
    companion object {
        /**
         * Reads `include`, sent once with commas or repeated; blank values are ignored.
         *
         * @param values Every value of the parameter.
         *
         * @return The details asked.
         *
         * @throws InvalidDeviceDetailException For an unknown one.
         */
        fun parse(values: List<String>): Set<DeviceDetail> =
            values.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.map { value ->
                entries.firstOrNull { it.wire == value } ?: throw InvalidDeviceDetailException()
            }.toSet()
    }
}

/** `include` names a detail the list does not have (400 `invalid_query`, TeamCode's). */
class InvalidDeviceDetailException : OstromException(
    ErrorKind.INVALID_REQUEST,
    "Use include=${DeviceDetail.entries.joinToString(",") { it.wire }}.",
    "invalid_query",
)

/** A session's agent token whose owner is no longer a member of its organization (403 `credential_scope`). */
class DevicesCredentialScopeException : OstromException(
    ErrorKind.FORBIDDEN,
    "This agent token's session has no owner in its organization any more.",
    "credential_scope",
)

/**
 * A devices list and the organization its hosted sessions are counted in.
 *
 * @property devices The devices.
 * @property orgId The organization, read only when the hosted sessions are asked.
 */
class ListedDevices(val devices: List<SignedInDevice>, val orgId: suspend () -> Uuid)

/** Lists the devices of a session's owner, for the session's own agent token. */
interface ListSessionOwnerDevicesUseCase {
    /**
     * Lists them as [ListDevicesUseCase] lists the owner's own (no elevated token), `current` set on the device the
     * session runs on only (none for a cloud session).
     *
     * @param principal A session's agent token (scope `sessions:session`).
     *
     * @return The devices, and the session's organization.
     *
     * @throws OstromException 403 `credential_scope` for an agent token without that scope, whose launch ended, that
     *   runs in no session, or whose owner left.
     */
    suspend operator fun invoke(principal: AuthenticatedPrincipal): ListedDevices
}

/**
 * [ListSessionOwnerDevicesUseCase] on the runners module's [SessionDevices], the member directory and the list.
 *
 * @param sessions Reads an agent token as its session's owner and device.
 * @param members The owner's person; without the orgs module, no owner is found.
 * @param list Lists a person's devices.
 */
class ListSessionOwnerDevicesUseCaseImpl(
    private val sessions: SessionDevices,
    private val members: MemberDirectory?,
    private val list: ListDevicesUseCase,
) : ListSessionOwnerDevicesUseCase {
    override suspend fun invoke(principal: AuthenticatedPrincipal): ListedDevices {
        val owner = sessions.owner(principal)
        val userId = members?.userIdOf(owner.orgId, owner.memberId) ?: throw DevicesCredentialScopeException()
        val devices = list(userId).map { it.copy(current = it.id == owner.deviceId) }
        return ListedDevices(devices) { owner.orgId }
    }
}

/** Adds the details a devices list asks for. */
interface AddDeviceDetailsUseCase {
    /**
     * Adds them to every line, read for all the devices at once: one read of the folders, one grouped count of the
     * hosted sessions in the organization.
     *
     * @param listed The devices, and their organization.
     * @param include The details.
     *
     * @return The devices with them: an empty list or zero counts where there is nothing.
     */
    suspend operator fun invoke(listed: ListedDevices, include: Set<DeviceDetail>): List<SignedInDevice>
}

/**
 * [AddDeviceDetailsUseCase] on the devices' folders and the runners module's hosted sessions; without that module, a
 * device hosts none.
 *
 * @param devices The registered devices and their folders.
 * @param sessions The hosted sessions, or null when no module binds them.
 */
class AddDeviceDetailsUseCaseImpl(
    private val devices: DevicesRepository,
    private val sessions: SessionDevices?,
) : AddDeviceDetailsUseCase {
    override suspend fun invoke(listed: ListedDevices, include: Set<DeviceDetail>): List<SignedInDevice> {
        val lines = listed.devices
        if (lines.isEmpty() || include.isEmpty()) return lines
        val ids = lines.map { it.id }
        val folders = if (DeviceDetail.FOLDERS in include) devices.folders(ids) else null
        val hosted = if (DeviceDetail.SESSIONS in include) sessions?.hosted(listed.orgId(), ids).orEmpty() else null
        return lines.map { device ->
            device.copy(
                folders = folders?.let { it[device.id].orEmpty() },
                hostedSessions = hosted?.let { it[device.id] ?: HostedSessionCount(0, 0) },
            )
        }
    }
}
