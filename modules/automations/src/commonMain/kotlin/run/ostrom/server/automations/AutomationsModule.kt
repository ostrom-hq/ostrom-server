// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.automations

import run.ostrom.core.api.models.ServerFeatures
import run.ostrom.server.automations.domain.AnswerWaitUseCase
import run.ostrom.server.automations.domain.AutomationLauncher
import run.ostrom.server.automations.domain.AutomationLimits
import run.ostrom.server.automations.domain.AutomationWorkflows
import run.ostrom.server.automations.domain.NoWorkflows
import run.ostrom.server.automations.domain.WorkflowsStartedByAutomations
import run.ostrom.server.automations.domain.CancelSessionWaitsUseCaseImpl
import run.ostrom.server.automations.domain.AutomationsRepository
import run.ostrom.server.automations.domain.ImportAutomationsUseCase
import run.ostrom.server.automations.domain.ImportAutomationsUseCaseImpl
import run.ostrom.server.automations.domain.ManageAutomationsUseCase
import run.ostrom.server.automations.domain.ManageAutomationsUseCaseImpl
import run.ostrom.server.automations.domain.RunAutomationsUseCase
import run.ostrom.server.automations.domain.RunAutomationsUseCaseImpl
import run.ostrom.server.automations.domain.WebhookSecrets
import run.ostrom.server.automations.domain.AnswerWaitUseCaseImpl
import run.ostrom.server.automations.domain.AskWaitUseCase
import run.ostrom.server.automations.domain.AskWaitUseCaseImpl
import run.ostrom.server.automations.domain.ReadWaitsUseCase
import run.ostrom.server.automations.domain.ReadWaitsUseCaseImpl
import run.ostrom.server.automations.domain.ReceiveWaitEventUseCase
import run.ostrom.server.automations.domain.ReceiveWaitEventUseCaseImpl
import run.ostrom.server.automations.domain.ResolveDueWaitsUseCase
import run.ostrom.server.automations.domain.ResolveDueWaitsUseCaseImpl
import run.ostrom.server.automations.domain.WaitEventRateLimit
import run.ostrom.server.automations.domain.WaitEventSecrets
import run.ostrom.server.automations.domain.TimedWaitsRepository
import run.ostrom.server.automations.domain.WaitAgentResolver
import run.ostrom.server.automations.domain.AgentReplyWaits
import run.ostrom.server.automations.domain.AgentReplyWaitsImpl
import run.ostrom.server.automations.domain.StartRequestWaits
import run.ostrom.server.automations.domain.StartRequestWaitsImpl
import run.ostrom.server.automations.domain.WaitAnswerReaction
import run.ostrom.server.automations.domain.WaitEvents
import run.ostrom.server.automations.domain.NoSecretSessions
import run.ostrom.server.automations.domain.WaitSecretSessions
import run.ostrom.server.automations.domain.WaitSecretSource
import run.ostrom.server.automations.domain.WaitSecretSourceImpl
import run.ostrom.server.automations.domain.WaitSessions
import run.ostrom.server.automations.domain.WaitSessionsImpl
import run.ostrom.server.automations.domain.WaitsRepository
import run.ostrom.server.automations.domain.WakeWaitsUseCase
import run.ostrom.server.automations.domain.WakeWaitsUseCaseImpl
import run.ostrom.server.automations.infrastructure.AutomationScheduler
import run.ostrom.server.automations.infrastructure.CloudWakingWaitEvents
import run.ostrom.server.automations.infrastructure.NoCloudSessionWakes
import run.ostrom.server.automations.infrastructure.PendingWaitAnswersImpl
import run.ostrom.server.automations.infrastructure.DefaultAutomationLimits
import run.ostrom.server.automations.infrastructure.AutomationsMigrations
import run.ostrom.server.automations.infrastructure.AutomationsRepositoryImpl
import run.ostrom.server.automations.infrastructure.DueWaitsWorker
import run.ostrom.server.automations.infrastructure.NoAgentSessions
import run.ostrom.server.automations.infrastructure.NoMemberLogins
import run.ostrom.server.automations.infrastructure.NoOtherMembers
import run.ostrom.server.automations.infrastructure.NoWaitAgents
import run.ostrom.server.automations.infrastructure.SilentWaitEvents
import run.ostrom.server.automations.infrastructure.TimedWaitsRepositoryImpl
import run.ostrom.server.automations.infrastructure.UnavailableLauncher
import run.ostrom.server.automations.infrastructure.WaitEventSecretsImpl
import run.ostrom.server.automations.infrastructure.WaitSummariesImpl
import run.ostrom.server.automations.infrastructure.WaitsRepositoryImpl
import run.ostrom.server.automations.infrastructure.WebhookSecretsImpl
import run.ostrom.server.automations.presentation.AutomationsRoutesDependencies
import run.ostrom.server.automations.presentation.automationsOperations
import run.ostrom.server.automations.presentation.automationsRoutes
import run.ostrom.server.automations.presentation.WaitsRoutesDependencies
import run.ostrom.server.automations.presentation.waitsRoutes
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.kernel.auth.MemberLogins
import run.ostrom.server.kernel.config.ConfigSource
import run.ostrom.server.kernel.database.SchemaMigration
import run.ostrom.server.kernel.events.WaitSummaries
import run.ostrom.server.kernel.http.docs.ApiCatalog
import run.ostrom.server.kernel.module.ServerModule
import run.ostrom.server.kernel.sessions.SessionInbox
import run.ostrom.server.kernel.sessions.AgentSessions
import run.ostrom.server.kernel.sessions.CloudProfileDirectory
import run.ostrom.server.kernel.sessions.CloudSessionWakes
import run.ostrom.server.kernel.sessions.PendingWaitAnswers
import run.ostrom.server.kernel.sessions.SessionEndListener
import run.ostrom.server.kernel.workflows.AutomationUsage
import run.ostrom.server.secrets.domain.SecretCipher
import io.ktor.server.routing.Route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * The automations module: waits ("Waiting for you": a question to a person, asked by an agent with `ask_human` or a
 * member, the first answer wins), and automations, which start a cloud agent session on a cron or a signed webhook.
 *
 * A [MemberDirectory], [MemberLogins], [AgentSessions], [WaitEvents], [AutomationLauncher] or [WaitAgentResolver]
 * bound by another module replaces the defaults: until then a wait is only asked of its asker and by id, a member asks
 * in no session, no one is told of it, an automation's runs fail `cloud_sessions_unavailable`, and no agent token asks
 * through the waits MCP server. An [AutomationWorkflows] bound by the module that runs workflows lets an action start
 * a workflow run; until then no workflow exists for one. It binds [AutomationUsage], so a workflow an automation
 * starts is not deleted under it. Its [SessionEndListener] cancels the open waits of a session that ends. It binds
 * [WaitSummaries], so the notification router reads the waits the event journal names. A wait resolved (answered,
 * its time reached, its event received or timed out) wakes its session through the runners module's
 * [CloudSessionWakes]: a paused cloud session resumes; unbound, none does. It binds [PendingWaitAnswers], so the
 * runners' idle guard starts an idle cloud session's execution again for an answer given while it ran.
 */
object AutomationsModule : ServerModule {
    override val name: String = "automations"

    override val apiOperations: ApiCatalog.() -> Unit = { automationsOperations() }

    override val koinModule: Module = module {
        single<WaitsRepository> { WaitsRepositoryImpl(get(), get(), getOrNull<SecretCipher>()) }
        // Another module's listener first, then the wake of a paused cloud session (runners).
        single<WaitEvents>(named(WAKING)) {
            CloudWakingWaitEvents(
                getOrNull<WaitEvents>() ?: SilentWaitEvents,
                getOrNull<CloudSessionWakes>() ?: NoCloudSessionWakes,
                get(),
            )
        }
        single<TimedWaitsRepository> { TimedWaitsRepositoryImpl(get(), get()) }
        // The runners' idle guard asks whether an answer waits for a cloud session's agent.
        single<PendingWaitAnswers> { PendingWaitAnswersImpl(get()) }
        // The notification router reads the waits the journal names through the kernel's port.
        single<WaitSummaries> { WaitSummariesImpl(get()) }
        single<WaitSessions> {
            WaitSessionsImpl(
                getOrNull<AgentSessions>() ?: NoAgentSessions,
                getOrNull<MemberLogins>() ?: NoMemberLogins,
            )
        }
        single<AskWaitUseCase> {
            AskWaitUseCaseImpl(
                get(),
                getOrNull<MemberDirectory>() ?: NoOtherMembers,
                get<WaitEvents>(named(WAKING)),
                get(),
                get(),
                get(),
                getOrNull<WaitSecretSessions>() ?: NoSecretSessions,
            )
        }
        // The secrets of answered waits, served to a cloud session's runner (the runners module asks it).
        single<WaitSecretSource> { WaitSecretSourceImpl(get(), get(), get()) }
        single<WaitEventSecrets> { WaitEventSecretsImpl() }
        single<ReceiveWaitEventUseCase> {
            ReceiveWaitEventUseCaseImpl(
                get(),
                get(),
                WaitEventRateLimit(get()),
                get<WaitEvents>(named(WAKING)),
                get(),
            )
        }
        single<ResolveDueWaitsUseCase> {
            ResolveDueWaitsUseCaseImpl(get(), get<WaitEvents>(named(WAKING)), get())
        }
        single { DueWaitsWorker(get(), get()) }
        single<ReadWaitsUseCase> { ReadWaitsUseCaseImpl(get(), get()) }
        // The messages queued on a local session by other sessions come with the answers (the runners module's).
        // The waits of messages between sessions (the runners module's), woken as an answer is.
        single<AgentReplyWaits> { AgentReplyWaitsImpl(get(), get<WaitEvents>(named(WAKING)), get()) }
        // The waits of sessions started by a session (the runners module's), whose answers it acts on.
        single<StartRequestWaits> { StartRequestWaitsImpl(get(), get<WaitEvents>(named(WAKING)), get()) }
        single<WakeWaitsUseCase> {
            WakeWaitsUseCaseImpl(get(), get(), get(), inbox = getOrNull<SessionInbox>())
        }
        single<SessionEndListener> {
            CancelSessionWaitsUseCaseImpl(get(), get<WaitEvents>(named(WAKING)), get())
        }
        single<AnswerWaitUseCase> {
            val reaction = getOrNull<WaitAnswerReaction>()
            AnswerWaitUseCaseImpl(get(), get<WaitEvents>(named(WAKING)), get(), get(), reaction)
        }
        single {
            WaitsRoutesDependencies(
                get(),
                get(),
                get(),
                get(),
                getOrNull<WaitAgentResolver>() ?: NoWaitAgents,
                get(),
                get(),
                publicUrlOf(get()),
            )
        }
        single<AutomationsRepository> { AutomationsRepositoryImpl(get()) }
        single<WebhookSecrets> { WebhookSecretsImpl(get()) }
        single<ManageAutomationsUseCase> {
            ManageAutomationsUseCaseImpl(
                get(),
                get(),
                get(),
                getOrNull<AutomationWorkflows>() ?: NoWorkflows,
                getOrNull<CloudProfileDirectory>(),
            )
        }
        single<ImportAutomationsUseCase> {
            ImportAutomationsUseCaseImpl(get(), get(), getOrNull<AutomationWorkflows>() ?: NoWorkflows)
        }
        single<AutomationUsage> { WorkflowsStartedByAutomations(get()) }
        single<RunAutomationsUseCase> {
            RunAutomationsUseCaseImpl(
                get(),
                getOrNull<AutomationLauncher>() ?: UnavailableLauncher,
                get(),
                getOrNull<MemberDirectory>(),
                get(),
                workflows = getOrNull<AutomationWorkflows>() ?: NoWorkflows,
                limits = getOrNull<AutomationLimits>() ?: DefaultAutomationLimits,
                audit = get(),
            )
        }
        single { AutomationScheduler(get(), get()) }
        single {
            AutomationsRoutesDependencies(get(), get(), get(), publicUrlOf(get()))
        }
    }

    override val migrations: List<SchemaMigration> = AutomationsMigrations

    override fun routes(route: Route, koin: Koin) {
        route.waitsRoutes(koin.get())
        route.automationsRoutes(koin.get())
    }

    /**
     * Automations, the waits (`/api/v1/waits`) it serves and the wake of an agent's session, and the waits that resolve
     * by themselves (`wait_for`, the event address), whose clock [start] runs.
     */
    override suspend fun features(koin: Koin): Set<String> = setOfNotNull(
        ServerFeatures.AUTOMATIONS,
        ServerFeatures.WAITS,
        ServerFeatures.WAITS_WAKE,
        ServerFeatures.WAITS_TIMED,
        // Secret fields need a key to seal with and a way to tell an agent's session from the rest.
        ServerFeatures.WAITS_SECRETS.takeIf {
            koin.getOrNull<SecretCipher>() != null && koin.getOrNull<WaitSecretSessions>() != null
        },
    )

    override fun start(scope: CoroutineScope, koin: Koin) {
        val scheduler = koin.get<AutomationScheduler>()
        val dueWaits = koin.get<DueWaitsWorker>()
        scope.launch { scheduler.run() }
        scope.launch { dueWaits.run() }
    }
}

/** The qualifier of the [WaitEvents] the waits use: another module's, and the wake of a paused cloud session. */
private const val WAKING = "automations.waits.waking"

/**
 * The server's public URL, without a trailing slash, for the webhook URLs; empty when unset (relative URLs).
 *
 * @param source The configuration.
 *
 * @return The URL.
 */
internal fun publicUrlOf(source: ConfigSource): String = (source["OSTROM_PUBLIC_URL"] ?: "").trimEnd('/')
