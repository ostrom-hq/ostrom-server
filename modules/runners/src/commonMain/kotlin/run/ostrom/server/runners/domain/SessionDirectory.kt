// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.domain

import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.errors.Pages
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * One session of the organization's directory: only what lets an agent or a person find it and write to it.
 *
 * @property id The session.
 * @property name Its name.
 * @property ownerId The member who owns it.
 * @property ownerLogin The owner's login; null when it could not be read.
 * @property createdAt When it was created.
 */
data class DirectoryEntry(
    val id: Uuid,
    val name: String,
    val ownerId: String,
    val ownerLogin: String?,
    val createdAt: Instant,
)

/**
 * A page of the directory, newest first.
 *
 * @property entries The sessions.
 * @property next The `before` of the following page; null on the last one.
 */
data class DirectoryPage(val entries: List<DirectoryEntry>, val next: Uuid?)

/**
 * The organization's directory of sessions (`GET /api/v1/cloud/sessions?scope=org`, `runners.cloud.directory.v1`,
 * TeamCode's team directory, docs/cloud-sessions.md « Team directory »): every member's sessions of any kind that
 * still run or are paused, so the agents and the people of the organization find a session and write to it. Any member
 * reads it, and a session's own agent token: it shows a session's id, name, owner and creation date and nothing else,
 * and knowing an id opens no other route.
 */
interface ListSessionDirectoryUseCase {
    /**
     * Reads a page.
     *
     * @param caller The member, or the member a session's agent token acts for.
     * @param owner One owner, by member id or login (any case); one nobody has lists nothing.
     * @param before The `next` of the previous page.
     * @param limit 1 to [MAX_PAGE]; [MAX_PAGE] when null.
     *
     * @return The page.
     *
     * @throws RemoteSessionException `invalid_query` (400) for an [owner] that is neither a member id nor a login.
     * @throws InvalidCloudSessionRequestException When [limit] is out of bounds.
     * @throws run.ostrom.server.kernel.errors.InvalidPageException When [before] names no session of the organization.
     */
    suspend operator fun invoke(caller: Caller, owner: String?, before: Uuid?, limit: Int?): DirectoryPage

    /** The bounds of a page. */
    companion object {
        /** The largest page, and the size without a `limit`. */
        const val MAX_PAGE = 50
    }
}

/**
 * [ListSessionDirectoryUseCase] on the repository's bounded reads, one per live status ([DIRECTORY_STATES]), and the
 * members' logins (one read for the page).
 *
 * @param repository The sessions.
 * @param logins The members' logins.
 */
class ListSessionDirectoryUseCaseImpl(
    private val repository: CloudSessionsRepository,
    private val logins: MemberLogins,
) : ListSessionDirectoryUseCase {
    override suspend fun invoke(caller: Caller, owner: String?, before: Uuid?, limit: Int?): DirectoryPage {
        val size = limit ?: ListSessionDirectoryUseCase.MAX_PAGE
        ensureValid(size in 1..ListSessionDirectoryUseCase.MAX_PAGE) {
            "The limit must be between 1 and ${ListSessionDirectoryUseCase.MAX_PAGE}."
        }
        val ownerId = owner?.let { ownerIdOf(caller, it) }
        // One more than the page: the following page exists only when it was read. An owner nobody has reads none.
        val rows = if (owner != null && ownerId == null) {
            emptyList()
        } else {
            repository.directory(caller.orgId, ownerId, before, size + 1, DIRECTORY_STATES)
        }
        // A cursor that names no session of the organization is refused, whoever the owner.
        Pages.checked("before", before, rows) { repository.get(caller.orgId, it) != null }
        val page = rows.take(size)
        val ids = page.mapNotNullTo(mutableSetOf()) { Uuid.parseOrNull(it.ownerId) }
        val names = if (ids.isEmpty()) emptyMap() else logins.loginsOf(caller.orgId, ids)
        val entries = page.map { row ->
            DirectoryEntry(row.id, row.name, row.ownerId, Uuid.parseOrNull(row.ownerId)?.let(names::get), row.createdAt)
        }
        // More were read than the page holds, so the page is full and its last entry is the cursor.
        return DirectoryPage(entries, if (rows.size > size) entries.last().id else null)
    }

    /** The member [reference] names: a member id as it is, a login through the organization's members. */
    private suspend fun ownerIdOf(caller: Caller, reference: String): String? {
        Uuid.parseOrNull(reference)?.let { return it.toString() }
        if (!OWNER_LOGIN.matches(reference)) {
            throw RemoteSessionRules.invalid("invalid_query", "Name the owner by member id or login.")
        }
        val login = reference.lowercase()
        return logins.idsOf(caller.orgId, listOf(login))[login]?.toString()
    }
}

/** A login as the identity module makes them (letters, digits and dashes, up to 39), in any case. */
private val OWNER_LOGIN = Regex("^[A-Za-z0-9][A-Za-z0-9-]{0,38}$")

/** The statuses the directory lists: a session that still runs or is paused, never an ended one. */
val DIRECTORY_STATES: List<SessionState> = listOf(
    SessionState.CREATING,
    SessionState.RUNNING,
    SessionState.PAUSING,
    SessionState.PAUSED,
    SessionState.RESUMING,
)

/**
 * A row of the directory as the repository reads it: only the columns the directory shows.
 *
 * @property id The session.
 * @property name Its name.
 * @property ownerId Its owner.
 * @property createdAt When it was created.
 */
data class DirectoryRow(val id: Uuid, val name: String, val ownerId: String, val createdAt: Instant)

/**
 * How many sessions of one status a device hosts, as [CloudSessionsRepository.hostedCounts] reads them.
 *
 * @property deviceId The device (the column is nullable; a counted row always has one).
 * @property state The status.
 * @property count How many.
 */
data class HostedRow(val deviceId: Uuid?, val state: SessionState, val count: Int)
