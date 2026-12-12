// SPDX-License-Identifier: Apache-2.0
package run.ostrom.server.identity

import run.ostrom.core.api.models.ServerFeatures
import run.ostrom.server.identity.presentation.identityOperations
import run.ostrom.server.kernel.auth.MemberDirectory
import run.ostrom.server.identity.domain.AnswerDeviceAuthorizationUseCase
import run.ostrom.server.identity.domain.AnswerDeviceAuthorizationUseCaseImpl
import run.ostrom.server.identity.domain.ApiTokensRepository
import run.ostrom.server.identity.domain.AuditLog
import run.ostrom.server.identity.domain.AuditLogGovernanceAudit
import run.ostrom.server.identity.domain.AuditLogImpl
import run.ostrom.server.identity.domain.AuditRepository
import run.ostrom.server.identity.domain.AuditVerifier
import run.ostrom.server.identity.domain.AuditVerifierImpl
import run.ostrom.server.identity.domain.AuthSessionsOfUserUseCase
import run.ostrom.server.identity.domain.AuthSessionsOfUserUseCaseImpl
import run.ostrom.server.identity.domain.CompleteMobileSignInUseCase
import run.ostrom.server.identity.domain.CompleteMobileSignInUseCaseImpl
import run.ostrom.server.identity.domain.CompleteOAuthSignInUseCase
import run.ostrom.server.identity.domain.CompleteOAuthSignInUseCaseImpl
import run.ostrom.server.identity.domain.CreatePersonalTokenUseCase
import run.ostrom.server.identity.domain.CreatePersonalTokenUseCaseImpl
import run.ostrom.server.identity.domain.CreateServiceKeyUseCase
import run.ostrom.server.identity.domain.CreateServiceKeyUseCaseImpl
import run.ostrom.server.identity.domain.CreateSignInLinkUseCase
import run.ostrom.server.identity.domain.CreateSignInLinkUseCaseImpl
import run.ostrom.server.identity.domain.CredentialAuthenticatorImpl
import run.ostrom.server.identity.domain.DeleteServiceKeyUseCase
import run.ostrom.server.identity.domain.DeleteServiceKeyUseCaseImpl
import run.ostrom.server.identity.domain.DeviceAuthorizationsRepository
import run.ostrom.server.identity.domain.DevicesRepository
import run.ostrom.server.identity.domain.ElevatedTokensRepository
import run.ostrom.server.identity.domain.EndWebSessionUseCase
import run.ostrom.server.identity.domain.EndWebSessionUseCaseImpl
import run.ostrom.server.identity.domain.ExchangeMobileCodeUseCase
import run.ostrom.server.identity.domain.ExchangeMobileCodeUseCaseImpl
import run.ostrom.server.identity.domain.ExchangeSignInLinkUseCase
import run.ostrom.server.identity.domain.ExchangeSignInLinkUseCaseImpl
import run.ostrom.server.identity.domain.GetDeviceAuthorizationUseCase
import run.ostrom.server.identity.domain.GetDeviceAuthorizationUseCaseImpl
import run.ostrom.server.identity.domain.GetNotificationPreferencesUseCase
import run.ostrom.server.identity.domain.GetNotificationPreferencesUseCaseImpl
import run.ostrom.server.identity.domain.GetProfileUseCase
import run.ostrom.server.identity.domain.GetProfileUseCaseImpl
import run.ostrom.server.identity.domain.GitHubAppSignIn
import run.ostrom.server.identity.domain.GitHubTokenVerifier
import run.ostrom.server.identity.domain.IssueAgentTokenUseCase
import run.ostrom.server.identity.domain.IssueAgentTokenUseCaseImpl
import run.ostrom.server.identity.domain.IssueCliTokenUseCase
import run.ostrom.server.identity.domain.IssueCliTokenUseCaseImpl
import run.ostrom.server.identity.domain.LauncherLoginUseCase
import run.ostrom.server.identity.domain.LauncherLoginUseCaseImpl
import run.ostrom.server.identity.domain.LinkIdentityUseCase
import run.ostrom.server.identity.domain.LinkIdentityUseCaseImpl
import run.ostrom.server.identity.domain.ListAuditEventsUseCase
import run.ostrom.server.identity.domain.ListAuditEventsUseCaseImpl
import run.ostrom.server.identity.domain.AddDeviceDetailsUseCase
import run.ostrom.server.identity.domain.AddDeviceDetailsUseCaseImpl
import run.ostrom.server.identity.domain.ListDevicesUseCase
import run.ostrom.server.identity.domain.ListSessionOwnerDevicesUseCaseImpl
import run.ostrom.server.identity.domain.ListDevicesUseCaseImpl
import run.ostrom.server.identity.domain.ListMemberDevicesUseCase
import run.ostrom.server.identity.domain.ListMemberDevicesUseCaseImpl
import run.ostrom.server.identity.domain.ListOrgAuditUseCase
import run.ostrom.server.identity.domain.ListOrgAuditUseCaseImpl
import run.ostrom.server.identity.domain.ListServiceKeysUseCase
import run.ostrom.server.identity.domain.ListServiceKeysUseCaseImpl
import run.ostrom.server.identity.domain.ListTokensUseCase
import run.ostrom.server.identity.domain.ListTokensUseCaseImpl
import run.ostrom.server.identity.domain.MagicLinksRepository
import run.ostrom.server.identity.domain.MailAvailability
import run.ostrom.server.identity.domain.MailSender
import run.ostrom.server.identity.domain.MobileCodesRepository
import run.ostrom.server.identity.domain.MobileTokensRepository
import run.ostrom.server.identity.domain.NoGitHubAppSignIn
import run.ostrom.server.identity.domain.NotificationPreferencesRepository
import run.ostrom.server.identity.domain.OAuthAttemptsRepository
import run.ostrom.server.identity.domain.PollDeviceAuthorizationUseCase
import run.ostrom.server.identity.domain.PollDeviceAuthorizationUseCaseImpl
import run.ostrom.server.identity.domain.RateLimitWindows
import run.ostrom.server.identity.domain.SignInLeftovers
import run.ostrom.server.identity.domain.RateLimiter
import run.ostrom.server.identity.domain.RenameDeviceUseCase
import run.ostrom.server.identity.domain.RenameDeviceUseCaseImpl
import run.ostrom.server.identity.domain.RequestMagicLinkUseCase
import run.ostrom.server.identity.domain.RequestMagicLinkUseCaseImpl
import run.ostrom.server.identity.domain.ResolveUserUseCase
import run.ostrom.server.identity.domain.ResolveUserUseCaseImpl
import run.ostrom.server.identity.domain.RevokeAgentTokensUseCase
import run.ostrom.server.identity.domain.RevokeAgentTokensUseCaseImpl
import run.ostrom.server.identity.domain.AgentSessionLiveUseCase
import run.ostrom.server.identity.domain.AgentSessionLiveUseCaseImpl
import run.ostrom.server.identity.domain.RenewAgentTokenUseCase
import run.ostrom.server.identity.domain.RenewAgentTokenUseCaseImpl
import run.ostrom.server.identity.domain.RevokeAgentTokenUseCase
import run.ostrom.server.identity.domain.RevokeAgentTokenUseCaseImpl
import run.ostrom.server.identity.domain.RevokeTokenUseCase
import run.ostrom.server.identity.domain.RevokeTokenUseCaseImpl
import run.ostrom.server.identity.domain.RotateTokenUseCase
import run.ostrom.server.identity.domain.RotateTokenUseCaseImpl
import run.ostrom.server.identity.domain.SecretGenerator
import run.ostrom.server.identity.domain.BootstrapInstanceUseCase
import run.ostrom.server.identity.domain.BootstrapInstanceUseCaseImpl
import run.ostrom.server.identity.domain.SetupLinksRepository
import run.ostrom.server.identity.domain.SignUpInvitations
import run.ostrom.server.identity.domain.GrantSignUpUseCase
import run.ostrom.server.identity.domain.GrantSignUpUseCaseImpl
import run.ostrom.server.identity.domain.SignUpMode
import run.ostrom.server.identity.domain.SignUpPolicy
import run.ostrom.server.identity.domain.SignUpPolicyImpl
import run.ostrom.server.identity.domain.SecretHasher
import run.ostrom.server.identity.domain.ServiceKeyAuditImpl
import run.ostrom.server.identity.domain.ServiceKeysRepository
import run.ostrom.server.identity.domain.SetNotificationPreferencesUseCase
import run.ostrom.server.identity.domain.SetNotificationPreferencesUseCaseImpl
import run.ostrom.server.identity.domain.SignInLinksRepository
import run.ostrom.server.identity.domain.SignInMethodsSource
import run.ostrom.server.identity.domain.SignInServices
import run.ostrom.server.identity.domain.SignOutDeviceUseCase
import run.ostrom.server.identity.domain.SignOutDeviceUseCaseImpl
import run.ostrom.server.identity.domain.StartDeviceAuthorizationUseCase
import run.ostrom.server.identity.domain.StartDeviceAuthorizationUseCaseImpl
import run.ostrom.server.identity.domain.StartOAuthSignInUseCase
import run.ostrom.server.identity.domain.StartOAuthSignInUseCaseImpl
import run.ostrom.server.identity.domain.StartWebSessionUseCase
import run.ostrom.server.identity.domain.StartWebSessionUseCaseImpl
import run.ostrom.server.identity.domain.UnlockMobileAppUseCase
import run.ostrom.server.identity.domain.UnlockMobileAppUseCaseImpl
import run.ostrom.server.identity.domain.LinkedIdentities
import run.ostrom.server.identity.domain.NoMemberDirectory
import run.ostrom.server.identity.domain.UsersRepository
import run.ostrom.server.identity.domain.VerifyMagicLinkUseCase
import run.ostrom.server.identity.domain.VerifyMagicLinkUseCaseImpl
import run.ostrom.server.identity.domain.WebSessionsRepository
import run.ostrom.server.identity.infrastructure.ApiTokensRepositoryImpl
import run.ostrom.server.identity.infrastructure.AuditRepositoryImpl
import run.ostrom.server.identity.infrastructure.DeviceAuthorizationsRepositoryImpl
import run.ostrom.server.identity.infrastructure.DevicesRepositoryImpl
import run.ostrom.server.identity.infrastructure.DirectoryMailSender
import run.ostrom.server.identity.infrastructure.ElevatedTokensRepositoryImpl
import run.ostrom.server.identity.infrastructure.GITHUB_SIGN_IN_SETTINGS
import run.ostrom.server.identity.infrastructure.GOOGLE_SIGN_IN_SETTINGS
import run.ostrom.server.identity.infrastructure.InstanceMailSender
import run.ostrom.server.identity.infrastructure.InstanceSignInMethods
import run.ostrom.server.identity.infrastructure.MAIL_SETTINGS
import run.ostrom.server.identity.infrastructure.SIGN_UP_SETTINGS
import run.ostrom.server.identity.infrastructure.SignInSettings
import run.ostrom.server.identity.infrastructure.GitHubTokenVerifierImpl
import run.ostrom.server.identity.infrastructure.IdentityInstanceAccounts
import run.ostrom.server.identity.infrastructure.IdentityInstanceAuditTrail
import run.ostrom.server.identity.infrastructure.IdentityMigrations
import run.ostrom.server.identity.infrastructure.IdentityOrgAuditTrail
import run.ostrom.server.identity.infrastructure.IdentityTransactionalOrgAuditTrail
import run.ostrom.server.identity.infrastructure.MagicLinksRepositoryImpl
import run.ostrom.server.identity.infrastructure.MobileCodesRepositoryImpl
import run.ostrom.server.identity.infrastructure.MobileTokensRepositoryImpl
import run.ostrom.server.identity.infrastructure.NotificationPreferencesRepositoryImpl
import run.ostrom.server.identity.infrastructure.OAuthAttemptsRepositoryImpl
import run.ostrom.server.identity.infrastructure.PhoneUnlockProofsImpl
import run.ostrom.server.identity.infrastructure.RateLimiterImpl
import run.ostrom.server.identity.infrastructure.SignInLeftoversImpl
import run.ostrom.server.identity.infrastructure.SecureSecretGenerator
import run.ostrom.server.identity.infrastructure.IdentityInstanceBootstrapper
import run.ostrom.server.identity.infrastructure.SetupLinksRepositoryImpl
import run.ostrom.server.identity.infrastructure.ServiceKeysRepositoryImpl
import run.ostrom.server.identity.infrastructure.Sha256SecretHasher
import run.ostrom.server.identity.infrastructure.SignInLinksRepositoryImpl
import run.ostrom.server.identity.infrastructure.TransactionalAuditLog
import run.ostrom.server.identity.infrastructure.LinkedIdentitiesImpl
import run.ostrom.server.identity.infrastructure.UsersRepositoryImpl
import run.ostrom.server.identity.infrastructure.WebSessionsRepositoryImpl
import run.ostrom.server.identity.infrastructure.closeHttpClient
import run.ostrom.server.identity.infrastructure.magicLinkMail
import run.ostrom.server.identity.presentation.IdentityConfig
import run.ostrom.server.identity.presentation.IdentityRoutesDependencies
import run.ostrom.server.identity.presentation.KeysAndDevicesRoutesDependencies
import run.ostrom.server.identity.presentation.MobileRoutesDependencies
import run.ostrom.server.identity.presentation.OrgAuditRoutesDependencies
import run.ostrom.server.identity.presentation.SessionRoutesDependencies
import run.ostrom.server.identity.presentation.SignInConfig
import run.ostrom.server.identity.presentation.SignInRoutesDependencies
import run.ostrom.server.identity.presentation.identityRoutes
import run.ostrom.server.identity.presentation.keysAndDevicesRoutes
import run.ostrom.server.identity.presentation.mobileRoutes
import run.ostrom.server.identity.presentation.noStoreOnIdentityRoutes
import run.ostrom.server.identity.presentation.orgAuditRoutes
import run.ostrom.server.identity.presentation.sessionRoutes
import run.ostrom.server.identity.presentation.signInRoutes
import run.ostrom.server.kernel.audit.OrgAuditTrail
import run.ostrom.server.kernel.audit.TransactionalOrgAuditTrail
import run.ostrom.server.kernel.auth.GovernanceAudit
import run.ostrom.server.kernel.auth.PhoneUnlockProofs
import run.ostrom.server.kernel.auth.ServiceKeyAudit
import run.ostrom.server.kernel.auth.SignOutListener
import run.ostrom.server.kernel.auth.DeviceRemovalListener
import run.ostrom.server.kernel.auth.SignedInDevices
import run.ostrom.server.kernel.auth.DeviceDaemons
import run.ostrom.server.identity.infrastructure.DeviceDaemonsImpl
import run.ostrom.server.identity.domain.SignedInDevicesImpl
import run.ostrom.server.kernel.auth.TokenAuthenticator
import run.ostrom.server.kernel.database.JdbcDatabase
import run.ostrom.server.kernel.sessions.SessionDevices
import run.ostrom.server.kernel.database.ScheduledJob
import run.ostrom.server.kernel.database.SchemaMigration
import run.ostrom.server.kernel.database.repeatDue
import run.ostrom.server.kernel.database.scheduledWork
import run.ostrom.server.kernel.http.docs.ApiCatalog
import run.ostrom.server.kernel.logging.Logger
import run.ostrom.server.kernel.module.InstanceBootstrapper
import run.ostrom.server.kernel.module.ServerModule
import run.ostrom.server.kernel.settings.InstanceAccounts
import run.ostrom.server.kernel.settings.InstanceAuditTrail
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.routing.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.binds
import org.koin.dsl.module
import org.koin.dsl.onClose

/**
 * The identity module: users and their sign-in identities, browser sessions, API, CLI and agent tokens, the
 * `ostrom login` device flow, the signed audit log, and the server's [TokenAuthenticator].
 *
 * Other modules use it through the interfaces it binds: [AuditLog] to record a sensitive action,
 * [ResolveUserUseCase] and [StartWebSessionUseCase] to sign someone in (SSO), [IssueAgentTokenUseCase] and
 * [RevokeAgentTokensUseCase] and [AgentSessionLiveUseCase] for agent sessions, [RenewAgentTokenUseCase] and
 * [RevokeAgentTokenUseCase] for a cloud execution's inference credential.
 */
object IdentityModule : ServerModule {
    // Declared before koinModule: the object initializes in order, and the module lambda runs at once.
    private val HTTP = named("identity-http")
    private const val HTTP_TIMEOUT_MS = 10_000L

    override val name: String = "identity"

    override val apiOperations: ApiCatalog.() -> Unit = { identityOperations() }

    override val koinModule: Module = module {
        single { IdentityConfig.from(get()) }
        single<SecretGenerator> { SecureSecretGenerator() }
        single<SecretHasher> { Sha256SecretHasher() }
        single { RateLimiterImpl(get<JdbcDatabase>(), get()) }
        single<RateLimiter> { get<RateLimiterImpl>() }
        single<RateLimitWindows> { get<RateLimiterImpl>() }
        single<SignInLeftovers> { SignInLeftoversImpl(get<JdbcDatabase>()) }

        single<UsersRepository> { UsersRepositoryImpl(get<JdbcDatabase>()) }
        single<LinkedIdentities> { LinkedIdentitiesImpl(get<JdbcDatabase>()) }
        single<WebSessionsRepository> { WebSessionsRepositoryImpl(get<JdbcDatabase>()) }
        single<ApiTokensRepository> { ApiTokensRepositoryImpl(get<JdbcDatabase>(), get()) }
        single<ServiceKeysRepository> { ServiceKeysRepositoryImpl(get<JdbcDatabase>()) }
        single<ElevatedTokensRepository> { ElevatedTokensRepositoryImpl(get<JdbcDatabase>()) }
        single<DeviceAuthorizationsRepository> { DeviceAuthorizationsRepositoryImpl(get<JdbcDatabase>()) }
        single<DevicesRepository> { DevicesRepositoryImpl(get<JdbcDatabase>()) }
        single<AuditRepository> { AuditRepositoryImpl(get<JdbcDatabase>()) }

        single<AuditLog> { AuditLogImpl(get(), get(), get(), get()) }
        single { TransactionalAuditLog(get()) }
        single<ServiceKeyAudit> { ServiceKeyAuditImpl(get()) }
        single<GovernanceAudit> { AuditLogGovernanceAudit(get()) }
        single<OrgAuditTrail> { IdentityOrgAuditTrail(get()) }
        single<TransactionalOrgAuditTrail> { IdentityTransactionalOrgAuditTrail(get()) }
        single<InstanceAuditTrail> { IdentityInstanceAuditTrail(get()) }
        single<InstanceAccounts> { IdentityInstanceAccounts(get(), get()) }
        single<AuditVerifier> { AuditVerifierImpl(get(), get()) }
        single<ListOrgAuditUseCase> { ListOrgAuditUseCaseImpl(get(), get(), get()) }
        single { OrgAuditRoutesDependencies(get(), get()) }
        single<TokenAuthenticator> {
            val config = get<IdentityConfig>()
            CredentialAuthenticatorImpl(get(), get(), get(), get(), config.allowedOrigins, config.sessionCookiePrefix)
        }
        single<SetupLinksRepository> { SetupLinksRepositoryImpl(get<JdbcDatabase>()) }
        single(named(GITHUB_SIGN_IN_SETTINGS.name)) { GITHUB_SIGN_IN_SETTINGS }
        single(named(GOOGLE_SIGN_IN_SETTINGS.name)) { GOOGLE_SIGN_IN_SETTINGS }
        single(named(SIGN_UP_SETTINGS.name)) { SIGN_UP_SETTINGS }
        // The integrations-github module's App, when it is in the server: its OAuth client signs people in while the
        // github-sign-in settings are empty.
        single { SignInSettings(get(), getOrNull<GitHubAppSignIn>() ?: NoGitHubAppSignIn) }
        single<SignUpPolicy> {
            val settings = get<SignInSettings>()
            // The orgs module binds the invitations: absent (a server without it), only the setup link admits.
            SignUpPolicyImpl(settings::signUp, get(), getOrNull<SignUpInvitations>(), get(), get(), get())
        }
        single<BootstrapInstanceUseCase> { BootstrapInstanceUseCaseImpl(get(), get(), get(), get()) }
        single<InstanceBootstrapper> {
            IdentityInstanceBootstrapper(get(), get<IdentityConfig>()::setupUrl)
        }
        single<ResolveUserUseCase> { ResolveUserUseCaseImpl(get(), get(), get(), get()) }
        single<LinkIdentityUseCase> { LinkIdentityUseCaseImpl(get(), get(), get()) }
        single<GetProfileUseCase> { GetProfileUseCaseImpl(get()) }
        single<StartWebSessionUseCase> { StartWebSessionUseCaseImpl(get(), get(), get(), get()) }
        single<EndWebSessionUseCase> { EndWebSessionUseCaseImpl(get(), get(), get()) }
        single<AuthSessionsOfUserUseCase> { AuthSessionsOfUserUseCaseImpl(get(), get(), get(), get(), get()) }
        single<ListAuditEventsUseCase> { ListAuditEventsUseCaseImpl(get()) }
        single<CreatePersonalTokenUseCase> { CreatePersonalTokenUseCaseImpl(get(), get(), get(), get(), get()) }
        single<ListTokensUseCase> { ListTokensUseCaseImpl(get(), get()) }
        single<RevokeTokenUseCase> { RevokeTokenUseCaseImpl(get(), get(), get()) }
        single<RotateTokenUseCase> { RotateTokenUseCaseImpl(get(), get(), get(), get(), get()) }
        single<IssueAgentTokenUseCase> { IssueAgentTokenUseCaseImpl(get(), get(), get(), get()) }
        single<RevokeAgentTokensUseCase> { RevokeAgentTokensUseCaseImpl(get(), get()) }
        single<RenewAgentTokenUseCase> { RenewAgentTokenUseCaseImpl(get(), get(), get(), get()) }
        single<AgentSessionLiveUseCase> { AgentSessionLiveUseCaseImpl(get(), get()) }
        single<RevokeAgentTokenUseCase> { RevokeAgentTokenUseCaseImpl(get(), get()) }
        single<CreateServiceKeyUseCase> { CreateServiceKeyUseCaseImpl(get(), get(), get(), get(), get(), get()) }
        single<ListServiceKeysUseCase> { ListServiceKeysUseCaseImpl(get(), get()) }
        single<DeleteServiceKeyUseCase> { DeleteServiceKeyUseCaseImpl(get(), get(), get()) }
        // The orgs module binds the directory of members: absent (a server without it), no one reads or changes the
        // device of another person.
        single<ListDevicesUseCase> { ListDevicesUseCaseImpl(get(), get(), get(), get()) }
        single<SignOutDeviceUseCase> {
            val members = getOrNull<MemberDirectory>() ?: NoMemberDirectory
            SignOutDeviceUseCaseImpl(get(), get(), get(), members, get(), get(), getAll<DeviceRemovalListener>())
        }
        // The device of a person's CLI sign-in, for the remote sessions of the runners module.
        single<SignedInDevices> { SignedInDevicesImpl(get(), get()) }
        // The daemon of a person's device (runners.cloud.remote.daemon.v1): its presence, folders and listings.
        single<DeviceDaemons> { DeviceDaemonsImpl(get()) }
        single<RenameDeviceUseCase> {
            RenameDeviceUseCaseImpl(get(), getOrNull<MemberDirectory>() ?: NoMemberDirectory, get(), get())
        }
        single<ListMemberDevicesUseCase> {
            ListMemberDevicesUseCaseImpl(getOrNull<MemberDirectory>() ?: NoMemberDirectory, get())
        }
        // devices.details.v1: the folders here, the hosted sessions and a session's agent token through the runners
        // module's SessionDevices (without it, a device hosts none and no agent token lists any).
        single<AddDeviceDetailsUseCase> { AddDeviceDetailsUseCaseImpl(get(), getOrNull<SessionDevices>()) }
        single {
            val owners = getOrNull<SessionDevices>()?.let { sessions ->
                ListSessionOwnerDevicesUseCaseImpl(sessions, getOrNull<MemberDirectory>(), get())
            }
            KeysAndDevicesRoutesDependencies(get(), get(), get(), get(), get(), get(), get(), get(), get(), owners)
        }
        single<StartDeviceAuthorizationUseCase> {
            StartDeviceAuthorizationUseCaseImpl(get(), get(), get(), get(), get())
        }
        single<GetDeviceAuthorizationUseCase> { GetDeviceAuthorizationUseCaseImpl(get(), get(), get()) }
        single<AnswerDeviceAuthorizationUseCase> {
            AnswerDeviceAuthorizationUseCaseImpl(get(), get(), get(), get(), get())
        }
        single<PollDeviceAuthorizationUseCase> {
            PollDeviceAuthorizationUseCaseImpl(get(), get(), get(), get(), get(), get())
        }
        single { SignInConfig.from(get()) }
        single(HTTP) {
            HttpClient {
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = HTTP_TIMEOUT_MS
                    requestTimeoutMillis = HTTP_TIMEOUT_MS
                }
            }
        } onClose ::closeHttpClient
        single(named(MAIL_SETTINGS.name)) { MAIL_SETTINGS }
        single {
            val directory = get<SignInConfig>().mailDirectory?.let { DirectoryMailSender(it, get()) }
            InstanceMailSender(get(), get(HTTP), directory)
        } binds arrayOf(MailSender::class, MailAvailability::class)
        single<SignInMethodsSource> {
            InstanceSignInMethods(get(), get(HTTP), get(), get(), get<MailAvailability>()::available)
        }
        single<OAuthAttemptsRepository> { OAuthAttemptsRepositoryImpl(get<JdbcDatabase>()) }
        single<MagicLinksRepository> { MagicLinksRepositoryImpl(get<JdbcDatabase>()) }
        single<StartOAuthSignInUseCase> { StartOAuthSignInUseCaseImpl(get(), get(), get()) }
        single { SignInServices(get(), get(), get(), get(), get<IdentityConfig>()::callbackUrl) }
        single<CompleteOAuthSignInUseCase> { CompleteOAuthSignInUseCaseImpl(get(), get(), get(), get(), get(), get()) }
        single<RequestMagicLinkUseCase> {
            val config = get<IdentityConfig>()
            RequestMagicLinkUseCaseImpl(get(), get(), get(), get(), ::magicLinkMail, config::magicLinkUrl)
        }
        single<VerifyMagicLinkUseCase> { VerifyMagicLinkUseCaseImpl(get(), get(), get(), get(), get()) }
        single<GitHubTokenVerifier> { GitHubTokenVerifierImpl(get<SignInSettings>()::github, get(HTTP)) }
        single<IssueCliTokenUseCase> { IssueCliTokenUseCaseImpl(get(), get(), get(), get(), get()) }
        single<LauncherLoginUseCase> { LauncherLoginUseCaseImpl(get(), get(), get(), get()) }
        single<GrantSignUpUseCase> { GrantSignUpUseCaseImpl(get(), get()) }
        single { SignInRoutesDependencies(get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single<MobileCodesRepository> { MobileCodesRepositoryImpl(get<JdbcDatabase>()) }
        single<MobileTokensRepository> { MobileTokensRepositoryImpl(get<JdbcDatabase>()) }
        single<PhoneUnlockProofs> { PhoneUnlockProofsImpl(get<JdbcDatabase>()) }
        single<NotificationPreferencesRepository> { NotificationPreferencesRepositoryImpl(get<JdbcDatabase>()) }
        single<CompleteMobileSignInUseCase> { CompleteMobileSignInUseCaseImpl(get(), get(), get(), get(), get()) }
        single<ExchangeMobileCodeUseCase> {
            ExchangeMobileCodeUseCaseImpl(get(), get(), get(), get(), get(), get(), get())
        }
        single<UnlockMobileAppUseCase> { UnlockMobileAppUseCaseImpl(get(), get(), get(), get(), get()) }
        single<GetNotificationPreferencesUseCase> { GetNotificationPreferencesUseCaseImpl(get()) }
        single<SetNotificationPreferencesUseCase> { SetNotificationPreferencesUseCaseImpl(get(), get()) }
        single { MobileRoutesDependencies(get(), get(), get(), get()) }
        single<SignInLinksRepository> { SignInLinksRepositoryImpl(get<JdbcDatabase>()) }
        single<CreateSignInLinkUseCase> { CreateSignInLinkUseCaseImpl(get(), get(), get(), get(), get(), get()) }
        single<ExchangeSignInLinkUseCase> { ExchangeSignInLinkUseCaseImpl(get(), get(), get(), get(), get(), get()) }
        single { SessionRoutesDependencies(get(), get(), get()) }
        single {
            IdentityRoutesDependencies(
                get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
                getAll<SignOutListener>(),
                get(),
                get(),
            )
        }
    }

    override val migrations: List<SchemaMigration> = IdentityMigrations

    /** How long an agent token is kept once expired: it no longer acts, and nothing reads it after its launch. */
    val AGENT_TOKEN_RETENTION: Duration = 7.days

    /**
     * How long what an expired sign-in leaves ([SignInLeftovers]) is kept: it no longer signs anybody in, and a late
     * click on a link still reads "expired" for a week.
     */
    val SIGN_IN_RETENTION: Duration = 7.days

    /** The rows of each sign-in table one hourly pass deletes at most. */
    const val SIGN_IN_PURGE_BATCH: Int = 10_000

    /** The longest the hourly purge may take. */
    private val PURGE_TIMEOUT: Duration = 5.minutes

    // Every hour, the agent tokens expired more than AGENT_TOKEN_RETENTION ago are deleted: one per launch, they were
    // kept for ever; and so are the rate limits' windows already over, and what sign-ins left SIGN_IN_RETENTION after
    // it expired. One replica at a time runs it (ScheduledWork). A failed purge is logged and tried again the next
    // hour; it never stops the server.
    override fun start(scope: CoroutineScope, koin: Koin) {
        warnWhenNobodyCanSignUp(scope, koin)
        val tokens = koin.get<ApiTokensRepository>()
        val windows = koin.get<RateLimitWindows>()
        val leftovers = koin.get<SignInLeftovers>()
        val clock = koin.get<Clock>()
        val logger = koin.get<Logger>()
        val work = koin.scheduledWork()
        scope.launch {
            work.repeatDue(ScheduledJob("identity/purge", 1.hours, PURGE_TIMEOUT), logger, "identity purge failed") {
                val before = clock.now() - AGENT_TOKEN_RETENTION
                logger.purging("agent token purge failed") { tokens.purgeAgentTokens(before) }
                logger.purging("rate limit purge failed") { windows.purgeExpired() }
                logger.purging("sign-in purge failed") {
                    leftovers.purgeExpired(clock.now() - SIGN_IN_RETENTION, SIGN_IN_PURGE_BATCH)
                }
            }
        }
    }

    /**
     * Says once at start, in the log, that an invite-only instance without any account needs `ostrom-server
     * bootstrap`: nobody could sign up otherwise. The link itself is never logged (it is a credential).
     */
    private fun warnWhenNobodyCanSignUp(scope: CoroutineScope, koin: Koin) {
        val signUp = koin.get<SignUpPolicy>()
        val logger = koin.get<Logger>()
        scope.launch {
            try {
                // The mode an administrator set (or imported from the former variable at this start).
                if (signUp.mode() != SignUpMode.INVITE) return@launch
                if (!koin.get<SetupLinksRepository>().anyAccount()) logger.warn(BOOTSTRAP_HINT)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("account check failed", mapOf("error" to error::class.simpleName))
            }
        }
    }

    /** What the start says when an invite-only instance has no account yet. */
    const val BOOTSTRAP_HINT: String =
        "sign-up is invite-only (Admin → Settings, sign-up) and this instance has no account yet: run " +
            "`ostrom-server bootstrap` for the first owner's one-time setup link"

    private suspend fun Logger.purging(failure: String, purge: suspend () -> Long) {
        try {
            purge()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            warn(failure, mapOf("error" to error::class.simpleName))
        }
    }

    override fun routes(route: Route, koin: Koin) {
        route.noStoreOnIdentityRoutes()
        route.identityRoutes(koin.get())
        route.signInRoutes(koin.get())
        route.sessionRoutes(koin.get())
        route.mobileRoutes(koin.get())
        route.orgAuditRoutes(koin.get(), koin.get())
        route.keysAndDevicesRoutes(koin.get())
    }

    /**
     * The audit log (`/api/v1/audit`, `/api/v1/auth/me/audit`), the devices of the CLI (`devices.v1`: registration at
     * the sign-in, the list, the rename, the removal, a member's for an owner or an admin) and the wide catalogue of
     * service-key scopes.
     */
    override suspend fun features(koin: Koin): Set<String> =
        setOfNotNull(
            ServerFeatures.AUDIT,
            ServerFeatures.DEVICES,
            ServerFeatures.SERVICE_KEY_SCOPES,
            // The devices' folders and hosted sessions, and a session's agent token listing its owner's devices,
            // once the runners module reads the sessions.
            ServerFeatures.DEVICES_DETAILS.takeIf { koin.getOrNull<SessionDevices>() != null },
        )
}
