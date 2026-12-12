// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.kernel.launches

import run.ostrom.core.api.models.CloudSessionLabels
import run.ostrom.server.kernel.errors.ErrorKind
import run.ostrom.server.kernel.errors.OstromException

/**
 * The rules of labels, TeamCode's `LabelRules` (domain/team/Labels.kt), shared as there by launches
 * (docs/agent-sessions.md, "Labels and the run identifier") and cloud sessions (docs/cloud-sessions.md,
 * `runners.cloud.labels.v1`): at most [MAX] non-secret pairs, a lowercase key of 1 to 63 characters (`[a-z0-9]`, then
 * `[a-z0-9._/-]`, ending with `[a-z0-9]`), a value of up to 256 characters without control characters. The CLI parses
 * `--label` with ostrom-core's [CloudSessionLabels], the server checks with [check]: the same rules on both sides.
 */
object LaunchLabelRules {
    /** The most labels a launch carries. */
    const val MAX: Int = CloudSessionLabels.MAX

    /** The longest value. */
    const val MAX_VALUE: Int = CloudSessionLabels.MAX_VALUE

    private val KEY = CloudSessionLabels.KEY

    /**
     * Checks a label set.
     *
     * @param labels The labels.
     *
     * @return The same labels.
     *
     * @throws InvalidLabelException When there are more than [MAX], a key is malformed, or a value is too long or
     *   holds a control character.
     */
    fun check(labels: Map<String, String>): Map<String, String> {
        val problem = when {
            labels.size > MAX -> "labels: at most $MAX."
            labels.keys.any { !KEY.matches(it) } ->
                "label key: 1 to 63 characters, lowercase letters or digits, " +
                    "then letters, digits, '.', '_', '/' or '-', ending with a letter or a digit."
            labels.values.any { !CloudSessionLabels.isValue(it) } ->
                "label value: up to $MAX_VALUE characters, without control characters."
            else -> null
        }
        if (problem != null) throw InvalidLabelException(problem)
        return labels
    }

    /**
     * Reads the `label` filters of a request: each a `key=value` ([parse]), the last value of a repeated key winning,
     * at most [MAX] of them.
     *
     * @param texts The filters.
     *
     * @return The labels a launch must carry.
     *
     * @throws InvalidLabelException When one is malformed or there are more than [MAX].
     */
    fun filter(texts: List<String>): Map<String, String> = check(texts.associate(::parse))

    /**
     * Reads a `key=value` filter: the key is everything before the first `=`, the value may contain `=`.
     *
     * @param text The filter.
     *
     * @return The key and the value.
     *
     * @throws InvalidLabelException When it has no `=`, or its key or value is malformed.
     */
    fun parse(text: String): Pair<String, String> {
        val at = text.indexOf('=')
        if (at < 0) throw InvalidLabelException("label: key=value.")
        val pair = text.substring(0, at) to text.substring(at + 1)
        check(mapOf(pair))
        return pair
    }
}

/**
 * A label of a launch or a cloud session is malformed, or there are too many (`invalid_label`).
 *
 * @param reason Which, and what it must be.
 */
class InvalidLabelException(reason: String) : OstromException(ErrorKind.INVALID_REQUEST, reason, "invalid_label")
