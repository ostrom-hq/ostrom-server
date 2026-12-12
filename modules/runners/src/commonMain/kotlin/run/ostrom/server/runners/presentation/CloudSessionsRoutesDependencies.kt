// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.runners.presentation

import run.ostrom.server.kernel.auth.PrincipalOrgResolver
import run.ostrom.server.runners.domain.CheckRunnerTokenUseCase
import run.ostrom.server.runners.domain.ChangeCloudSessionUseCase
import run.ostrom.server.runners.domain.CreateCloudSessionUseCase
import run.ostrom.server.runners.domain.CreateLocalSessionUseCase
import run.ostrom.server.runners.domain.CreateRemoteSessionUseCase
import run.ostrom.server.runners.domain.HostRemoteSessionUseCase
import run.ostrom.server.runners.domain.GetCloudSessionUseCase
import run.ostrom.server.runners.domain.ListCloudSessionsUseCase
import run.ostrom.server.runners.domain.ListSessionDirectoryUseCase
import run.ostrom.server.runners.domain.SendAgentMessageUseCase
import run.ostrom.server.runners.domain.StartSessionUseCase
import run.ostrom.server.runners.domain.SessionAgents
import run.ostrom.server.runners.domain.RunnerEnvironmentUseCase
import run.ostrom.server.runners.domain.ResolveCloudActorUseCase
import run.ostrom.server.runners.domain.ResolveCloudActorUseCaseImpl
import run.ostrom.server.runners.domain.RunnerInferenceUseCase
import run.ostrom.server.runners.domain.RunnerGitHubTokenUseCase
import run.ostrom.server.runners.domain.RunnerHeartbeatUseCase
import run.ostrom.server.runners.domain.RunnerVariablesUseCase
import run.ostrom.server.runners.domain.SetCloudSessionGitHubAccessUseCase

/**
 * What the cloud session routes need.
 *
 * @property createCloudSession Creates a session.
 * @property getCloudSession Reads one.
 * @property listCloudSessions Lists the caller's.
 * @property changeCloudSession Pauses, resumes, deletes.
 * @property checkRunnerToken Checks a runner token before the body of its call is read.
 * @property runnerHeartbeat The runner channel.
 * @property orgResolver The member a request acts for.
 * @property setGitHubAccess Sets whose GitHub access a session uses.
 * @property runnerGitHubToken Hands a runner its owner's GitHub token.
 * @property runnerVariables Hands a runner its owner's environment variables.
 * @property runnerEnvironment Hands a runner what to prepare, and records its preparation; null without the orgs
 *   module, whose routes are then not served.
 * @property createRemoteSession Creates a remote session on the caller's device.
 * @property hostRemoteSession Starts a remote session's next execution on its host.
 * @property hosts Shows each remote session's device.
 * @property runnerInference Hands a runner its execution's inference credential; null without the launches module,
 *   whose route is then not served (404: the agent runs with its own provider configuration).
 * @property resolveActor The member a write acts for (`Ostrom-On-Behalf-Of`); the header is ignored by default.
 * @property createLocalSession Opens the local session of the caller's launch (kind `local`).
 * @property listSessionDirectory Reads the organization's directory (`?scope=org`).
 * @property sessionAgents Reads a session's agent token as its session.
 * @property sendAgentMessage Writes to another session; null without the automations module's waits, whose route is
 *   then not served.
 * @property startSession A session's request to start another (`runners.cloud.startrequests.v1`); null without the
 *   automations module's waits or the devices' daemons, and a session's agent token then creates nothing (403).
 */
data class CloudSessionsRoutesDependencies(
    val createCloudSession: CreateCloudSessionUseCase,
    val getCloudSession: GetCloudSessionUseCase,
    val listCloudSessions: ListCloudSessionsUseCase,
    val changeCloudSession: ChangeCloudSessionUseCase,
    val checkRunnerToken: CheckRunnerTokenUseCase,
    val runnerHeartbeat: RunnerHeartbeatUseCase,
    val orgResolver: PrincipalOrgResolver,
    val setGitHubAccess: SetCloudSessionGitHubAccessUseCase,
    val runnerGitHubToken: RunnerGitHubTokenUseCase,
    val runnerVariables: RunnerVariablesUseCase,
    val runnerEnvironment: RunnerEnvironmentUseCase? = null,
    val createRemoteSession: CreateRemoteSessionUseCase,
    val hostRemoteSession: HostRemoteSessionUseCase,
    val hosts: RemoteHostViews,
    val runnerInference: RunnerInferenceUseCase? = null,
    val resolveActor: ResolveCloudActorUseCase = ResolveCloudActorUseCaseImpl(null),
    val createLocalSession: CreateLocalSessionUseCase,
    val listSessionDirectory: ListSessionDirectoryUseCase,
    val sessionAgents: SessionAgents,
    val sendAgentMessage: SendAgentMessageUseCase? = null,
    val startSession: StartSessionUseCase? = null,
)
