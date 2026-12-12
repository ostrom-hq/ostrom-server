// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity.presentation

import run.ostrom.server.identity.domain.DeviceDetail
import run.ostrom.server.identity.domain.DeviceNotFoundException
import run.ostrom.server.identity.domain.ListedDevices
import run.ostrom.server.identity.domain.ServiceKeyNotFoundException
import run.ostrom.server.kernel.auth.AuthenticatedPrincipal
import run.ostrom.server.kernel.auth.OrgPrincipal
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.kernel.auth.authenticated
import run.ostrom.server.kernel.auth.requireOrgPrincipal
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.kernel.auth.requireRecentSignIn
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.patch
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

/**
 * The service keys of an organization (its owners and admins) and the caller's signed-in workstations. Every route
 * needs a browser session, like the personal tokens: a token never signs a machine out (S2-52). The service keys also
 * take the person's own CLI sign-in (`ostrom keys`, as TeamCode's), never a service key, an agent's token nor a
 * personal token, so a leaked one cannot spread. The organization of the keys is the one `Ostrom-Org` names, or the
 * caller's only one; the tokens of `ostrom login --admin` are listed and signed out only in the one `Ostrom-Org`
 * names, a member's own, any member's for an owner or an admin. A member of another organization, an unknown key or a
 * device the caller may not sign out is answered 404. With `devices.details.v1`, `include=folders,sessions` adds each
 * device's published folders and the sessions it hosts in the organization, and a session's own agent token
 * (`sessions:session`) lists its owner's devices (TeamCode #290).
 *
 * @param dependencies The use cases.
 */
fun Route.keysAndDevicesRoutes(dependencies: KeysAndDevicesRoutesDependencies) = with(dependencies) {
    authenticated {
        get<ServiceKeysApi> {
            call.requireInteractiveLogin()
            val member = call.requireOrgPrincipal(orgs, null)
            call.respond(ServiceKeysResponse(listServiceKeys(member).map { it.toServiceKeyResponse() }))
        }
        post<ServiceKeysApi, CreateServiceKeyRequest> { _, request ->
            val userId = call.requireInteractiveLogin().userId()
            val member = call.requireOrgPrincipal(orgs, null)
            call.requireRecentSignIn("create a service key")
            val issued = createServiceKey(member, userId, request.name, request.scopes, request.expiresInDays?.days)
            call.respond(HttpStatusCode.Created, issued.toCreatedServiceKeyResponse())
        }
        delete<ServiceKeysApi.Id> { params ->
            val userId = call.requireInteractiveLogin().userId()
            val member = call.requireOrgPrincipal(orgs, null)
            deleteServiceKey(member, userId, Uuid.parseOrNull(params.id) ?: throw ServiceKeyNotFoundException())
            call.respond(HttpStatusCode.NoContent)
        }
        get<DevicesApi> {
            val include = DeviceDetail.parse(call.request.queryParameters.getAll(INCLUDE).orEmpty())
            val ownerDevices = listSessionOwnerDevices.takeIf { call.requirePrincipal().kind == PrincipalKind.AGENT }
            val listed = if (ownerDevices != null) {
                ownerDevices(call.requirePrincipal())
            } else {
                val principal = call.requireInteractiveLogin()
                val member = call.namedMember(orgs)
                val devices = listDevices(principal.userId(), member, principal.cliToken())
                ListedDevices(devices) { (member ?: call.requireOrgPrincipal(orgs, null)).orgId }
            }
            call.respond(DevicesResponse(addDeviceDetails(listed, include).map { it.toDeviceResponse() }))
        }
        patch<DevicesApi.Id, RenameDeviceRequest> { params, request ->
            val principal = call.requireInteractiveLogin()
            val id = Uuid.parseOrNull(params.id) ?: throw DeviceNotFoundException(DEVICE_NOT_FOUND)
            val member = call.namedMember(orgs)
            val renamed = renameDevice(principal.userId(), id, request.name, member, principal.cliToken())
            call.respond(renamed.toDeviceResponse())
        }
        delete<DevicesApi.Id> { params ->
            val userId = call.requireInteractiveLogin().userId()
            val member = call.namedMember(orgs)
            signOutDevice(userId, Uuid.parseOrNull(params.id) ?: throw DeviceNotFoundException(), member)
            call.respond(HttpStatusCode.NoContent)
        }
        get<MemberDevicesApi> { params ->
            val include = DeviceDetail.parse(call.request.queryParameters.getAll(INCLUDE).orEmpty())
            call.requireInteractiveLogin()
            val caller = call.requireOrgPrincipal(orgs, null)
            val devices = ListedDevices(listMemberDevices(caller, params.memberId)) { caller.orgId }
            call.respond(DevicesResponse(addDeviceDetails(devices, include).map { it.toDeviceResponse() }))
        }
    }
}

/** The query parameter of the details a devices list adds (`devices.details.v1`). */
private const val INCLUDE = "include"

/** The `error.type` of a device that is not there for the caller where the contract names it. */
private const val DEVICE_NOT_FOUND = "device_not_found"

/** The CLI token a call is made with, for `current`; null for a browser session. */
private fun AuthenticatedPrincipal.cliToken(): Uuid? =
    Uuid.parseOrNull(credentialId.toString()).takeIf { workstation != null }

/**
 * The caller in the organization the request names in its `Ostrom-Org` header, where the tokens of
 * `ostrom login --admin` bound to it are read; null when it names none, never the caller's only organization by
 * default. A member of another organization is answered 404.
 */
private suspend fun ApplicationCall.namedMember(orgs: PrincipalOrgResolver): OrgPrincipal? =
    if (requirePrincipal().namedOrg == null) null else requireOrgPrincipal(orgs, null)
