// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import run.ostrom.server.runners.domain.Caller
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.serialization.json.Json

private val sha256 = CryptographyProvider.Default.get(SHA256).hasher()

/**
 * The SHA-256 (hex) of the canonical request a creation's `Idempotency-Key` is kept with (TeamCode's create): the
 * decoded body with its labels sorted, then the member it is created for.
 */
internal fun requestDigest(request: CreateCloudSessionRequest, caller: Caller): String {
    val labels = request.labels?.let { given -> given.entries.sortedBy { it.key }.associate { it.key to it.value } }
    val sorted = request.copy(labels = labels)
    val canonical = Json.encodeToString(CreateCloudSessionRequest.serializer(), sorted) + "\n" + caller.memberId
    return sha256.hashBlocking(canonical.encodeToByteArray()).toHexString()
}
