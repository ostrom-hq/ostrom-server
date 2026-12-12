// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import io.ktor.server.application.ApplicationCall
import run.ostrom.server.kernel.auth.PrincipalKind
import run.ostrom.server.kernel.auth.requirePrincipal
import run.ostrom.server.runners.domain.InvalidCloudSessionRequestException
import run.ostrom.server.runners.domain.RemoteSessionRules
import run.ostrom.server.runners.domain.SessionAgents
import kotlin.uuid.Uuid

/**
 * The organization's directory (`?scope=org`, `runners.cloud.directory.v1`): any member, and a session's own agent
 * token ([SessionAgents]). It shows a session's id, name, owner and creation date only: a filter on what it does not
 * show (status, kind, label) would tell it anyway, so none is accepted.
 */
internal suspend fun CloudSessionsRoutesDependencies.directory(
    call: ApplicationCall,
    params: CloudSessionsApi,
): CloudSessionDirectoryPage {
    if (DIRECTORY_REFUSED_FILTERS.any { it in call.request.queryParameters }) {
        throw RemoteSessionRules.invalid(
            "invalid_query",
            "The organization's directory takes owner, before and limit only.",
        )
    }
    val principal = call.requirePrincipal()
    val caller = if (principal.kind == PrincipalKind.AGENT) {
        sessionAgents.resolve(principal).caller
    } else {
        orgResolver.callerOf(principal, CLOUD_READ)
    }
    val owner = atMostOnce("owner", params.owner)
    val before = params.before?.let {
        Uuid.parseOrNull(it) ?: throw InvalidCloudSessionRequestException("Malformed session id.")
    }
    return listSessionDirectory(caller, owner, before, params.limit).toResponse()
}

/** The filters of the caller's own list the directory refuses. */
private val DIRECTORY_REFUSED_FILTERS = listOf("status", "kind", "label")
