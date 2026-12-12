# OAuth for upstream MCP servers

This page is the design note for OAuth between the MCP relay (`modules/mcp-relay`) and the upstream HTTPS MCP servers
it relays, ported from TeamCode #294 (`docs/mcp-oauth.md` there, TeamCode 1.8.4). Before it, an MCP server could only
send a fixed credential (a bearer token or a named header, from a secret): a server that requires OAuth (a browser
sign-in, tokens that expire within hours, refresh tokens) was unusable, and an expired token stayed a `401` until an
administrator replaced it. The feature is listed as `mcp.oauth.v1` in `GET /api/v1/capabilities`.

The relay is an **OAuth client** of each upstream server, following the
[MCP authorization specification](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization)
(revision 2026-07-28; checked against 2025-11-25 and 2025-06-18), its
[security considerations](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations),
the [security best practices](https://modelcontextprotocol.io/docs/2026-07-28/tutorials/security/security_best_practices)
and, for service accounts, the
[OAuth client credentials extension](https://github.com/modelcontextprotocol/ext-auth/blob/main/specification/stable/oauth-client-credentials/2026-07-28/oauth-client-credentials.mdx).
Agents are unchanged: they still reach `POST /api/v1/mcp/<server>` with their Ostrom credential, and never see an
upstream token.

## TeamCode's notions in Ostrom

| TeamCode | Ostrom |
| --- | --- |
| An MCP variant | An MCP server (`McpServer`, addressed by its name, unique in the organization) |
| `PER_MEMBER` binding | `scope: per-member` (`McpSharing.PER_MEMBER`): each member connects their own account; the connection is the member's, made under their effective assignment (their own row, else the organization's `all` row) and kept only while that assignment is the same one (its `assigned_at`) |
| `SHARED` binding | `scope: shared` (`McpSharing.SHARED`): one connection for everyone the server is assigned to, made by an administrator (a team server) or by the owner (a personal server, always shared) |
| The variant's `secret` as client secret | `oauth.clientSecret`: the **name** of a secret (an organization secret for a team server, the owner's personal secret for a personal one), never its value, as every Ostrom credential |
| Dashboard pages and forms | The console (`/mcp/connections` in ostrom-web) over the JSON routes below |
| The browser nonce cookie | The console's own session (its cookie is `SameSite=Lax`, so it comes back on the authorization server's redirect): a flow is bound to the SHA-256 of that session, as the GitHub link's web flow is |
| `502` refusals | `503` (`unavailable` kinds) with the same `error.type` keys: Ostrom's error kinds have no `502` |

## What is supported

| Capability | State |
| --- | --- |
| Authorization code with PKCE (`S256`), `state`, `resource` and `iss` validation, from the console, with a redirect back to the console | Done |
| Discovery: the upstream's `401` `WWW-Authenticate` (`resource_metadata`, `scope`), then the well-known protected resource metadata (RFC 9728), then authorization server metadata (RFC 8414, then OpenID Connect discovery) | Done |
| Client identity: an administrator's client ID (and secret), else Ostrom's client ID metadata document, else dynamic client registration (RFC 7591) | Done |
| Shared server: an administrator connects it once; per-member server: each member connects their own account | Done |
| Personal MCP servers with OAuth: their owner connects them | Done |
| Tokens and refresh tokens sealed at rest, never returned, logged or journaled, scrubbed from upstream answers | Done |
| Refresh before expiry, serialized across replicas; on an upstream `401`, one refresh and one retry | Done |
| Step-up: a `403` `insufficient_scope` records the scopes to request at the next connection | Done |
| Disconnect (member or administrator), with best-effort revocation at the authorization server (RFC 7009) | Done |
| Tokens dropped when the assignment changes (a member's assignment replaced or removed, the organization's `all` row changed, a personal server promoted, the server deleted) | Done, locally: the authorization server is not told |
| Client credentials grant for service accounts (client secret, `client_secret_basic` or `client_secret_post`) | Done |
| Connection state in `GET /api/v1/mcp/servers` (`connection` for an administrator, `authorization` and `authorizeUrl` for a member), `GET /api/v1/mcp/servers/{name}/assignments` (`connection`) and `GET /api/v1/mcp/connections` | Done |
| A clear error with the URL to open when authorization is missing: a tool error on `tools/call`, a JSON-RPC error on `tools/list` | Done |
| `private_key_jwt` client authentication, JWT assertions, enterprise-managed authorization, token exchange | Not supported |
| A CLI command to connect a server | Not supported: connecting happens in the browser |

## Model

An HTTPS MCP server gains an optional `oauth` block (contract `McpOAuthSettings`), fixed at creation like its URL (a
different authorization setup is another server); only the secret of its client may change:

| Field | Meaning |
| --- | --- |
| `grant` | `authorization_code` (a person signs in) or `client_credentials` (a service account, no browser) |
| `clientId` | Optional for `authorization_code` (a client the administrator registered with the authorization server); required for `client_credentials` |
| `clientSecret` | The name of the secret holding that client's secret; optional for `authorization_code`, required for `client_credentials` |
| `scope` | Optional space-separated scopes to request instead of the ones the server advertises |
| `tokenEndpoint` | `client_credentials` only, optional: the token URL, for a server that publishes no metadata. Discovered otherwise |
| `clientAuth` | Optional: `client_secret_basic`, `client_secret_post` or `none`. Chosen from the authorization server's metadata otherwise |

The client secret's id is not stored in `credential_secret_id` but in its own column, `oauth_client_secret_id`: a
replica of an older version reads an OAuth server as an HTTPS server without a credential, so during a rolling upgrade
or after a rollback it can never send the client secret to the MCP server as a bearer token. A credential
(`secretNames`) and `credentialHeader` are refused on an OAuth server (tokens always go in `Authorization: Bearer`, as
the specification requires), and so is a member's credential at assignment: a per-member OAuth server is assigned
without one, and the member connects afterwards. `client_credentials` is shared only. A personal server that uses a
client secret is promoted only once its owner removed it, as any personal secret. `connections` and `oauth` are
reserved server names (`/api/v1/mcp/connections` and `/api/v1/mcp/oauth/…`).

### Tables (`McpRelayMigrations` version 12)

- `mcp_relay_servers`: two nullable columns, `oauth` (the JSON block above, without the secret) and
  `oauth_client_secret_id`. An `oauth` value this version cannot read withholds only that server.
- `mcp_relay_oauth_clients`, one row per server: the client Ostrom uses with the server's authorization server, keyed
  by that server's `issuer` (the specification's
  [authorization server binding](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#authorization-server-binding)):
  how it was obtained (`preset` for the administrator's client ID, `dynamic` for a registration), the client ID, a
  registered client's secret (sealed, context `mcp-oauth-client:<org>:<server>`) and the authentication method. When
  discovery later names another issuer, a registered client is registered again; an administrator's client ID is
  refused with `409 mcp_oauth_server_changed` (add another server).
- `mcp_relay_oauth_tokens`, one row per server and subject (the member for a per-member server, none for a shared
  one): the access and refresh tokens in one envelope (context `mcp-oauth-token:<org>:<server>:<subject|shared>`), the
  issuer, client, token and revocation endpoints and `resource` they were issued for, granted and still-required
  scopes, expiry, state (`connected`, `expired`, `failed`), the last failure code, and the refresh fence
  (`token_version`, `refresh_pending`, `refresh_started_at`) of the GitHub links. A per-member row also keeps the
  assignment time it was made under: a token is used only while the member's assignment is that same one.
- `mcp_relay_oauth_flows`, pending authorizations: the SHA-256 of `state` as key, the member who started it, the
  server and subject, the assignment time, the recorded issuer and whether it advertises `iss`, token endpoint,
  `resource`, client, redirect URI and scopes, the PKCE verifier (sealed, context `mcp-oauth-flow:<org>:<id>:<member>`),
  the SHA-256 of the browser session, and an expiry ten minutes later. One pending flow per member and server; a start
  purges the organization's expired ones.

The three tables are tenant tables under row-level security, and cascade on the server's deletion. Every read is by
primary key or by the keys asked for.

## Endpoints

| Path | Who | Purpose |
| --- | --- | --- |
| `GET /api/v1/mcp/connections` | A person (`mcp:read`) | The caller's OAuth servers and, for administrators, every shared team server that uses OAuth: state, granted scopes, expiry, whether the caller connects it; and `redirectUri` |
| `POST /api/v1/mcp/servers/{name}/connection` | A person (`mcp:use`): a member for their per-member assignment or their personal server, an administrator for a shared team server | Starts the flow from a browser session: answers `redirect` with the authorization URL and its host, which the console shows before leaving. For `client_credentials`, fetches a token at once and answers `connected` |
| `DELETE /api/v1/mcp/servers/{name}/connection` | The same | Deletes the tokens and revokes the refresh token (or access token) at the authorization server, best effort |
| `GET /api/v1/mcp/oauth/callback` | Public, like the GitHub link's callback | The redirect URI. Accepted only with the single-use `state` and the browser session that started the flow; sends the browser to `<console>/mcp/connections?connected=<server>` or `?error=<error.type>` |
| `GET /api/v1/mcp/oauth/client.json` | Public | Ostrom's [client ID metadata document](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration#client-id-metadata-documents): `client_id` (its own URL), `client_name`, `client_uri`, `redirect_uris` (the callback only), `grant_types`, `response_types`, `token_endpoint_auth_method: none`. Served only from an HTTPS public URL |

The addresses derive from `OSTROM_PUBLIC_URL` (the callback and the metadata document) and `OSTROM_CONSOLE_URL` (the
connections page): no new setting.

## Flows

**Authorization code** (a member or an administrator clicks **Connect** in the console):

1. Ostrom checks who may connect: a per-member server by the assigned member for themselves, a shared team server by
   an administrator, a personal server by its owner.
2. **Discovery** (no transaction held): an unauthenticated `initialize` to the endpoint; a `401` with
   `WWW-Authenticate: Bearer` gives `resource_metadata` and `scope`. Without it,
   `/.well-known/oauth-protected-resource/<path>` then `/.well-known/oauth-protected-resource`. The metadata's
   `resource` must be the endpoint or a path prefix of it on the same origin; its first `authorization_servers` entry is
   used. The authorization server metadata is read from `/.well-known/oauth-authorization-server<path>`,
   `/.well-known/openid-configuration<path>`, then `<issuer>/.well-known/openid-configuration`, in this order, and
   refused unless its `issuer` is identical to the one used to build the URL.
3. **PKCE check**: `code_challenge_methods_supported` must contain `S256`, otherwise the connection is refused
   (`409 mcp_oauth_no_pkce`).
4. **Client**, in the specification's priority order: the administrator's client ID; else Ostrom's client ID metadata
   document when the server says `client_id_metadata_document_supported` and Ostrom's public URL is HTTPS; else dynamic
   registration at `registration_endpoint` (`application_type: web`, the callback as only redirect URI,
   `token_endpoint_auth_method: none`), stored per issuer; else `409 mcp_oauth_client_required` (the administrator
   registers a client with `redirectUri` and adds the server with its ID).
5. **Scopes**: the server's `scope`; else the challenge's `scope`; else the resource metadata's `scopes_supported`;
   else none. Scopes a `403 insufficient_scope` asked for since are added (step-up), and `offline_access` when the
   authorization server lists it, to obtain a refresh token.
6. Ostrom stores the flow and answers the authorization URL: `response_type=code`, `client_id`, `redirect_uri`,
   `scope`, `state` (`<org>.<32 random bytes>`), `code_challenge`, `code_challenge_method=S256`, `resource`.
7. **Callback**: the flow is found by the SHA-256 of `state` in the organization it names, the browser session must be
   the one that started it, then the row is deleted (a second use finds nothing). `iss` is checked against the recorded
   issuer as [RFC 9207 requires](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization#authorization-response-validation)
   (refused when the server advertises `iss` and it is missing, or when it differs); only then are `error` and `code`
   read. The code is exchanged with `code_verifier`, `redirect_uri`, `resource` and the client's authentication.
8. With the server's row locked, Ostrom checks the assignment is still the one the flow started from (same server,
   sharing and assignment time for a member, still an administrator for a shared team server, still the owner of a
   personal one), replaces the subject's tokens and journals `mcp.oauth.connected`. A token issued for an assignment
   that changed meanwhile is revoked instead.

**Use** (every relayed operation on an OAuth server): the access token is read with a claim, as GitHub links do: a
token valid for at least another minute is used; otherwise the replica that commits `refresh_pending` refreshes
(`grant_type=refresh_token`, `resource`), the others wait for it (up to 10 s, then the operation fails with a retryable
error), and an owner silent for 30 s is taken over. A refresh refused with `invalid_grant` ends the connection
(`expired`, journaled `mcp.oauth.reconnect_required`); an unreachable authorization server keeps the tokens for the
next try. A rotated refresh token is saved before use. On an upstream `401`, the relay refreshes once (unless another
replica already did) and retries the operation once: a `401` means the upstream did not run it, so even a tool call is
safe to replay. A second `401` ends the connection. A `403` with `error="insufficient_scope"` records the challenged
scopes, and the member (or an administrator) is asked to reconnect.

**Client credentials**: the token endpoint is discovered as above (or the server's `tokenEndpoint`), and
`grant_type=client_credentials` is sent with `scope` and `resource`, authenticated with the client secret. The token is
cached in `mcp_relay_oauth_tokens` for every replica until a minute before it expires, fetched again then, and once
more after a `401`. A refusal stores `failed` with the error code. **Connect** in the console fetches a token at once
to check the credentials; a new client secret drops the cached token.

**Missing authorization**: a `tools/call` returns a tool error (`isError: true`) saying *This MCP server needs
authorization: open `<console>/mcp/connections` to connect it with your account, then try again* (for a shared server:
*an administrator must connect it at …*); a `tools/list` returns JSON-RPC error `-32010` with the same message, so the
agent's MCP status shows it. `GET /api/v1/mcp/servers?mine=true` gives `authorization` (`connected`,
`needs_authorization`, `expired`, `failed`) and `authorizeUrl`.

## Security choices

- **Redirect URI binding.** One redirect URI, `<OSTROM_PUBLIC_URL>/api/v1/mcp/oauth/callback`, registered with the
  authorization server (in the metadata document, the registration, or by the administrator) and sent in both the
  authorization and the token request. The specification requires HTTPS redirect URIs, so OAuth needs an HTTPS public
  URL in production.
- **`state`.** 32 random bytes after the organization's id; only its SHA-256 is stored; created only from a browser
  session's **Connect** (a `POST` the console sends); valid ten minutes; deleted at first use; and bound to the browser
  session that started it. A `state` from another member's browser, a replayed one or an expired one is refused
  (`mcp_oauth_browser_mismatch`, `mcp_oauth_flow_not_found`) without consuming anything of the victim's.
- **PKCE.** `S256` only, verifier of 32 random bytes sealed at rest, and no connection to a server whose metadata does
  not list `S256`.
- **Mix-up.** The issuer is recorded with the flow and `iss` is validated before the code goes anywhere; the token
  request goes only to the token endpoint of that recorded issuer.
- **Token audience.** `resource` is sent in every authorization, token and refresh request, and a token is only ever
  sent to the endpoint of the server it was issued for. Ostrom cannot check the audience of an opaque upstream token;
  that is the upstream's duty as resource server.
- **No token passthrough.** The relay never forwards the agent's Ostrom credential upstream, and never accepts an
  upstream token from an agent: upstream tokens are obtained by Ostrom from the upstream's own authorization server.
- **SSRF.** Every URL learned from a server (`resource_metadata`, `authorization_servers`, every metadata endpoint, the
  registration, token and revocation endpoints) must be HTTPS and pass the relay's public-address check
  (`UpstreamAddressGuard`), and goes through the relay's upstream client, whose pinned resolution checks the address it
  dials (no DNS rebinding); redirects are refused, answers are bounded to 64 KiB and each request to 10 s.
- **Secrets.** Access tokens, refresh tokens, a registered client's secret and verifiers are sealed (`SecretCipher`)
  and bound to their row; no route returns one; they are not logged; the audit log records `mcp.oauth.connected`,
  `mcp.oauth.disconnected` and `mcp.oauth.reconnect_required` with identifiers only; the relay scrubs the access token
  from upstream answers like any credential. An authorization server's `error_description` is never shown (it could
  echo request content): only its `error` code, when it is a plain token.
- **Isolation.** The three tables are tenant tables: every statement runs in the flow's or the server's organization,
  and a callback's `state` names its organization, so a flow, a client or a token of another organization is never
  read.

## Where the specification and the request differ

- TeamCode's request asked for dynamic client registration first, then an administrator's client. The 2026-07-28
  revision deprecates dynamic registration and sets the order *pre-registered client, client ID metadata document,
  dynamic registration*. Ostrom follows the specification and serves its own metadata document.
- The client credentials extension discovers the token URL through the resource and authorization server metadata;
  Ostrom does that and keeps `tokenEndpoint` as an optional override for servers that publish no metadata.
- Revocation when an assignment changes is local: the tokens are deleted in the same transaction as the assignment, so
  they are never used again, but the authorization server is told only on an explicit disconnect.

## Out of scope

`private_key_jwt` and other JWT client authentication; client secrets that expire (`client_secret_expires_at` is
ignored, a rejected registered client is registered again); several authorization servers per resource (the first is
used); the experimental and enterprise extensions; a CLI command or app screen to connect; per-member client
credentials; resources, prompts and the 2026-07-28 stateless transport on the upstream side.
