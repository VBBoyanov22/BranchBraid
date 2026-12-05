# Backend development

From the repository root, configure a development database password in an untracked `.env` file as `BRANCHBRAID_DB_PASSWORD=...`. Run `docker compose up -d --build`. The backend binds to loopback port 8080 on the host. Set `BRANCHBRAID_HTTP_PORT` to select a different port. PostgreSQL uses a named volume and the internal Compose network. Flyway applies the migrations on startup. The image includes Python, Git and the pinned parser libraries.

To test the backend, run `curl -fsS http://127.0.0.1:8080/v1/auth/csrf`. Set `BRANCHBRAID_SECURE_COOKIE=false` for local HTTP login. Supply backend-only mail and GitHub settings in `.runtime/backend.env` or set `BRANCHBRAID_SERVICE_ENV` to their file. Keep HTTPS secure cookies enabled on a public origin.

## Existing native development environment

On the shared `project-dev` server, run `./backend/dev-run` from the repository root or `./dev-run` from the backend directory. The launcher loads the shared JDK and PostgreSQL settings and starts the backend on `127.0.0.1:8080`. If it reports that BranchBraid is already running, use that instance. Otherwise, leave the terminal open while the backend runs.

Start the frontend with `npm run dev` in a second terminal from the frontend directory. Open the forwarded Vite URL at `/register` to create a test account, then use `/login`.

## Other development environments

Use Java 21 or newer, Maven, and a dedicated PostgreSQL database owned by the development role. Flyway applies the account migration on startup.

Set `BRANCHBRAID_DB_URL` (for example `jdbc:postgresql://127.0.0.1:5432/branchbraid`), `BRANCHBRAID_DB_USER`, and `BRANCHBRAID_DB_PASSWORD`. For local HTTP only, set `BRANCHBRAID_SECURE_COOKIE=false`. Run `mvn spring-boot:run` from the backend directory.

When serving over HTTPS, keep secure cookies enabled and route `/v1/auth` to the backend under the same origin as the frontend. The backend binds to loopback by default.

## Registration email and CAPTCHA

Set `BRANCHBRAID_PUBLIC_ORIGIN` to the frontend origin, such as `https://branchbraid.dev`. Configure `BRANCHBRAID_TURNSTILE_SITE_KEY` and `BRANCHBRAID_TURNSTILE_SECRET_KEY` for that hostname. The backend verifies the Turnstile token before accepting registration.

Set `BRANCHBRAID_MAIL_FROM` to an address verified by your mail provider, plus `BRANCHBRAID_SMTP_HOST`, `BRANCHBRAID_SMTP_PORT`, `BRANCHBRAID_SMTP_USER`, and `BRANCHBRAID_SMTP_PASSWORD`. SMTP authentication and STARTTLS are enabled by default. Keep the provider credentials outside Git. Set `BRANCHBRAID_SMTP_AUTH=false` and `BRANCHBRAID_SMTP_STARTTLS=false` only for an isolated local test inbox.

On project-dev, `./dev-run` also loads the optional shared `.runtime/backend/registration.env`. An isolated loopback preview can use `BRANCHBRAID_TURNSTILE_TEST_MODE=true` with a loopback frontend origin and Mailpit. The test widget does not provide production bot protection. Open the Mailpit UI through SSH port forwarding on port 8025 to see captured messages.

Verification links expire after 24 hours and work once. If a link is lost or expires, register again to request a fresh link. Requests for the same unverified address are limited to one email per minute.

## GitHub repository access

Register a GitHub App with a user authorization callback at `http://127.0.0.1:5173/v1/github/callback` for the forwarded development frontend. Open the frontend on that exact host so the callback can use the same BranchBraid session. Use the actual frontend HTTPS origin in a deployed environment. Request read-only **Contents** and **Metadata** repository permissions, and enable expiring user tokens. Choose **Any account** installation visibility when other users need to install the app on their own accounts.

Set `BRANCHBRAID_GITHUB_CLIENT_ID`, `BRANCHBRAID_GITHUB_CLIENT_SECRET`, `BRANCHBRAID_GITHUB_APP_SLUG`, and `BRANCHBRAID_GITHUB_CALLBACK_URL` outside Git. On project-dev, the development launcher loads the optional `.runtime/backend/github.env`. Proxy `/v1/github` to Spring Boot under the same frontend origin.

Sign in to BranchBraid, open **Connect a repository**, and select **Connect GitHub**. Install the app and choose repositories using **Manage access on GitHub**, then refresh the list. The picker shows public and private repositories granted to both the GitHub user and the app installation. User tokens stay in the server session, and access must be reauthorized after expiry, revocation, or logout.

## GitHub sign-in and account linking

Add **Account permissions → Email addresses → Read-only** to the same GitHub App. New GitHub sign-ups need a verified primary GitHub email. If you already have an email account, sign in with your password and choose **Link GitHub account**. BranchBraid never links accounts automatically based on email. Future GitHub sign-ins match the saved GitHub user ID, so a GitHub username or email change does not affect the link.

Keep **Request user authorization (OAuth) during installation** off. BranchBraid starts the OAuth flow and binds the callback to the browser session. Repository access still depends on the GitHub App installation and the repositories granted to it.

## Private repository plans

Public repository access is free. Every account receives private repository access for the first 30 days after its creation, including accounts created through GitHub. Existing accounts use their original creation timestamp. The trial does not collect a card or convert automatically. Stripe manages paid subscriptions. Only active subscriptions for the configured price grant private repository access, through their paid period. GitHub installation and user permissions still apply.

For a test integration, configure a recurring Stripe test price and enable the Stripe customer portal. Set these values in the server environment or in its private `billing.env` file:

- `BRANCHBRAID_STRIPE_KEY`
- `BRANCHBRAID_STRIPE_WEBHOOK_SECRET`
- `BRANCHBRAID_STRIPE_PRICE`
- `BRANCHBRAID_BILLING_ORIGIN` such as `http://127.0.0.1:5173` for the forwarded test preview

Send Stripe events to `POST /v1/billing/stripe/webhook`. Subscribe to `checkout.session.completed` and `customer.subscription.created`, `updated`, `deleted`, `paused`, and `resumed`. Use a Stripe CLI test listener or a deployed HTTPS endpoint. Deployments must route `/v1/billing` to Spring Boot under the same frontend origin. Checkout stays unavailable when the Stripe configuration is absent. Live-mode keys require an HTTPS origin.

## Repository connections

The GitHub picker saves an account-scoped connection for the selected repository and branch after verifying GitHub access and the branch head. The connection records the exact commit returned by GitHub. Connecting the same branch again updates its saved commit. Private connections require an eligible plan and stay in storage if the plan expires. Workspace only lists private connections while the account has private access.

A repository connection completes onboarding for the selected snapshot. Start indexing from the workspace to build the pinned snapshot.
## Local read-only MCP

Set `BRANCHBRAID_MCP_ENABLED=true` before starting the loopback backend. The MCP client connects directly to the forwarded backend at `http://127.0.0.1:8080/mcp` over Streamable HTTP. Use a client that supports the 2025-11-25, 2025-06-18, or 2025-03-26 protocol and a custom bearer header.

If a loopback-published Docker port presents the bridge gateway as the backend's TCP peer, find that gateway with `docker network inspect <compose-network> --format '{{range .IPAM.Config}}{{println .Gateway}}{{end}}'`. Set `BRANCHBRAID_MCP_TRUSTED_PEER` to that single IP address. Keep the published port bound to loopback. The endpoint still requires loopback Host and Origin values when present and an explicit bearer credential.

After signing in and indexing a public branch, use the same session and CSRF header as other write operations:

- Send `POST /v1/github/repositories/{id}/mcp-credential` with `branch` and the indexed `commit` as form parameters.
- Leave the returned `token` in the MCP client's local secret storage. Pass it as `Authorization: Bearer <token>`. The token expires after 24 hours and grants read-only search for that branch and commit. Issuing another token replaces it.
- Send `DELETE /v1/github/repositories/{id}/mcp-credential?branch={branch}` with the same session and CSRF header to revoke it.

For browser confirmation, send `POST /v1/github/repositories/{id}/mcp-setup` with the same branch, commit, session, and CSRF header. Open the returned path in the same signed-in browser within ten minutes. The review page shows the repository and commit. Choose **Authorize search** to receive the credential once.

To pair an agent without copying a bearer through the browser, choose **Create agent setup link** on the indexing page for a published public snapshot. The button uses `POST /v1/github/repositories/{id}/mcp-pairing` with the same parameters and logged-in CSRF session. Give the agent the opaque loopback link. From a Git checkout of that repository and commit, run:

```sh
python3 scripts/branchbraid-mcp-pair.py 'http://127.0.0.1:8080/mcp/setup/<id>' \
  --workspace /path/to/checkout --token-file ~/.config/branchbraid-token
```

The pairing manifest includes a `helper.path` for the version-matched script. Download it from the same origin into a directory outside the target checkout, verify its bytes with `shasum -a 256` against `helper.sha256`, then review it. Use the saved file's path in the Python command above.

Open the approval link shown by the helper in the browser signed in as the BranchBraid connection owner. Enter the pairing code and authorize search. The helper uses the original verifier to retrieve the credential once and saves it in a new file accessible only to the local user. Use `--stdout` instead when redirecting it explicitly into a trusted secret store. The invitation expires after ten minutes.

The manifest GET describes the local flow. An agent posts form fields `repository`, `commit`, and `challenge` to its start path, with a SHA-256 digest of a random verifier encoded as unpadded base64url. After owner approval, the agent posts `verifier` to the redeem path. A valid verifier receives HTTP 409 while approval is pending. Redemption consumes the invitation. Browser pages contain no bearer for this agent pairing flow.

`search_code` takes a `query` and returns ranked file, definition, and import matches with links to the pinned source lines. The endpoint accepts JSON responses over Streamable HTTP and returns 405 for an authenticated GET because it does not open an SSE stream.

Run the MCP HTTP integration test with `BRANCHBRAID_TEST_DB_URL` and `BRANCHBRAID_TEST_DB_USER` pointed at a disposable PostgreSQL database. Set `BRANCHBRAID_TEST_DB_PASSWORD` if needed, then run `mvn -Dtest=McpHttpTest test`.

## Public GitHub API capacity

The service checks repository visibility on GitHub before serving indexed data. For hosted public traffic, configure a dedicated GitHub **OAuth App** with `BRANCHBRAID_PUBLIC_GITHUB_OAUTH_CLIENT_ID` and `BRANCHBRAID_PUBLIC_GITHUB_OAUTH_CLIENT_SECRET` in the server environment. Public REST reads then use GitHub’s OAuth app rate allowance. Leaving both empty selects anonymous reads. The GitHub App used for sign-in and private-repository permissions retains its own credentials. [GitHub REST rate limits for OAuth apps](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api#primary-rate-limit-for-oauth-apps)

Optional public-source semantic indexing and exact pgvector search use a local model. [Setup and API](../embeddings/README.md)
## Index worker scheduling

Public index requests persist in PostgreSQL before the HTTP response. The backend polls for queued work once per second and can resume after a restart. Each backend JVM admits one Git/Python indexing task across direct and all-branches requests. A four-minute lease covers fetch and renews on entry to parsing. An expired or superseded attempt cannot publish. Private jobs require a live user credential, kept in memory, and need an authenticated retry if the process exits. The all-branches progress report belongs to the running process.

### Compose with local semantic retrieval

Provision the pinned ONNX model and tokenizer in a readable host directory and set `BRANCHBRAID_E5_MODEL_DIR` to its absolute path. With the existing database password configured outside Git, run `docker compose -f compose.yaml -f compose.semantic.yaml up -d --build`. The override builds the `semantic` backend target and mounts the model read-only at `/models/e5`. Its one-shot PostgreSQL service registers pgvector in `public` on either a new or an existing volume before Flyway creates the passage table. It retains the existing database and requires the configured database account to be permitted to install the extension. No model weights are fetched during the image build or at startup. The default `compose.yaml` image does not install the optional encoder. If you later disable semantic endpoints on an existing database, retain `SPRING_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/semantic` for migration validation. [Encoder configuration and REST API](../embeddings/README.md)

### Projects before Git

An authenticated Managed account can create a project with `POST /v1/projects`. The optional JSON field `name` defaults to “Untitled project”. A fresh UUID in the optional `Idempotency-Key` header makes creation retryable. The first request returns 201 and a replay returns 200 with the same project. Reusing the key with a different name returns 409. Free and trial accounts can create three projects. Active subscribers use `BRANCHBRAID_SUBSCRIBER_PROJECT_LIMIT` (default 3, minimum 3). The allowance applies to new project records. Existing repository onboarding remains available.

`GET /v1/projects` lists the signed-in account's project IDs, names, creation times and binding status. `PUT /v1/projects/{id}/connection` accepts a saved connection, for example `{"repositoryId":42,"branch":"main"}`. The backend checks current GitHub visibility and permits private bindings only with the account's active private-repository entitlement and GitHub session. Removing a saved connection leaves its projects available to reconnect. Web writes require the normal session CSRF token. A project record does not initiate a clone, upload local files or create a GitHub repository.

### Public checkout proposals

An owner can issue a ten-minute setup link on an unbound Managed project. The link opens a public versioned JSON manifest at `/project-setup`. Its fragment contains the one-time proposal token. The frontend and helper send it only as an Authorization header to the same origin. The database stores its SHA-256 digest. Refreshing the dashboard can recover a submitted proposal. Replacing or revoking the invitation invalidates the previous token.

| Route | Action |
|---|---|
| `POST /v1/projects/{id}/setup` | Owner with CSRF issues a link or replaces an existing proposal. |
| `GET /v1/projects/{id}/setup` | Owner sees state and candidate public repository, branch and full HEAD. |
| `DELETE /v1/projects/{id}/setup` | Owner with CSRF revokes pending setup. |
| `GET /v1/project-setup/manifest` | Public protocol and required proposal fields. |
| `POST /v1/project-setup/proposals` | Bearer submits one JSON proposal containing repositoryUrl, branch and head. |
| `POST /v1/projects/{id}/setup/approve` | Owner with CSRF echoes the reviewed proposal. The backend verifies the public GitHub branch HEAD and atomically saves the connection, binds the project and enqueues indexing. |

If HEAD has moved, generate a fresh setup link and review the new commit. No source files, Git credentials or repository creation requests pass through the proposal endpoint. A published snapshot can subsequently issue its own agent pairing.

## Cross-repository impact preview

Connect and index two branches of a public provider repository at different commits, then connect and index a public JavaScript or TypeScript client. In the proposed provider branch, open **Cross-repository impact** and compare it with the older branch. Enter the path to the same OpenAPI 3 JSON contract in both branches and the literal GET route. The contract must contain an inline object schema for the HTTP 200 JSON response.

For a demo, replace `expires_at` with `expiresAt` in the properties of that response on the proposed branch. In the client, use a literal fetch and a direct property read on the decoded response:

```ts
export async function sessionExpiry() {
  const response = await fetch("/api/session");
  const session = await response.json();
  return session.expires_at;
}
```

The report links to both contract versions and to the client request and field read. It searches retained public source excerpts for this static pattern. Dynamic routes, references in OpenAPI schemas, and other client call styles need further analysis.

For editor checks within one paired repository, call the read-only MCP tool `trace_change` with an exact indexed file path, for example `{"file":"src/session.ts"}`. It returns direct and indirect dependents, related tests and pinned GitHub lines. The cross-repository report is currently available in the signed-in web app.
