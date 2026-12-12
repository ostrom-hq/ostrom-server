// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity.presentation

import run.ostrom.server.identity.domain.AddDeviceDetailsUseCase
import run.ostrom.server.identity.domain.CreateServiceKeyUseCase
import run.ostrom.server.identity.domain.DeleteServiceKeyUseCase
import run.ostrom.server.identity.domain.ListDevicesUseCase
import run.ostrom.server.identity.domain.ListMemberDevicesUseCase
import run.ostrom.server.identity.domain.ListServiceKeysUseCase
import run.ostrom.server.identity.domain.ListSessionOwnerDevicesUseCase
import run.ostrom.server.identity.domain.RenameDeviceUseCase
import run.ostrom.server.identity.domain.SignOutDeviceUseCase
import run.ostrom.server.kernel.auth.PrincipalOrgResolver

/**
 * The dependencies of the service-key and device routes.
 *
 * @property orgs Resolves the organization a request acts in and the caller's role there.
 * @property createServiceKey Creates a service key.
 * @property listServiceKeys Lists them.
 * @property deleteServiceKey Deletes one.
 * @property listDevices Lists the caller's workstations.
 * @property signOutDevice Signs one out.
 * @property renameDevice Renames a registered one.
 * @property listMemberDevices Lists a member's, for an owner or an admin.
 * @property addDeviceDetails Adds the folders and hosted sessions a list asks for (`devices.details.v1`).
 * @property listSessionOwnerDevices Lists a session's owner's devices for its agent token; null without the runners
 *   module, when no agent token lists any.
 */
data class KeysAndDevicesRoutesDependencies(
    val orgs: PrincipalOrgResolver,
    val createServiceKey: CreateServiceKeyUseCase,
    val listServiceKeys: ListServiceKeysUseCase,
    val deleteServiceKey: DeleteServiceKeyUseCase,
    val listDevices: ListDevicesUseCase,
    val signOutDevice: SignOutDeviceUseCase,
    val renameDevice: RenameDeviceUseCase,
    val listMemberDevices: ListMemberDevicesUseCase,
    val addDeviceDetails: AddDeviceDetailsUseCase,
    val listSessionOwnerDevices: ListSessionOwnerDevicesUseCase? = null,
)
