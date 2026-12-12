// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import kotlinx.serialization.Serializable
import run.ostrom.server.runners.domain.DirectoryPage

/**
 * One session of the organization's directory (contract `CloudSessionDirectoryEntry`, `runners.cloud.directory.v1`):
 * only what lets an agent or a person find it and write to it, no status, device, folder, transcript or todo.
 *
 * @property id The session's id.
 * @property name Its name.
 * @property ownerId The member who owns it.
 * @property ownerLogin The owner's login; absent only when the member could not be read.
 * @property createdAt ISO creation.
 */
@Serializable
data class CloudSessionDirectoryEntry(
    val id: String,
    val name: String,
    val ownerId: String,
    val ownerLogin: String? = null,
    val createdAt: String,
)

/**
 * A page of the directory, newest first (contract `CloudSessionDirectoryPage`): a type of its own, so that a field
 * added to a session never reaches the directory by accident.
 *
 * @property items The sessions.
 * @property next The `before` of the following page, absent on the last one.
 */
@Serializable
data class CloudSessionDirectoryPage(val items: List<CloudSessionDirectoryEntry>, val next: String? = null)

/** Maps a page of the directory. */
fun DirectoryPage.toResponse() = CloudSessionDirectoryPage(
    items = entries.map {
        CloudSessionDirectoryEntry(it.id.toString(), it.name, it.ownerId, it.ownerLogin, it.createdAt.toString())
    },
    next = next?.toString(),
)
