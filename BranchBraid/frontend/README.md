# BranchBraid frontend

## Compose preview over one SSH tunnel

On project-dev, configure the [backend environment](../backend/README.md) outside Git and run from the repository root:

```sh
docker compose -f compose.yaml -f compose.web.yaml up -d --build
```

From your Mac, forward the VM's preview port. Open `http://127.0.0.1:5173` in the browser and give your MCP client the setup link generated in that browser.

```sh
ssh -N -L 127.0.0.1:5173:127.0.0.1:8081 project-dev
```

This preview builds the frontend inside Docker. It serves the UI, `/v1` API and `/mcp` through the same loopback port. The override enables MCP and uses local HTTP cookies by default. Configure `BRANCHBRAID_PUBLIC_ORIGIN` and the GitHub App callback for the exact browser origin, such as `http://127.0.0.1:5173/v1/github/callback` for the callback. Change `BRANCHBRAID_WEB_PORT` to choose another VM port and adjust the remote end of the tunnel accordingly.

To include the optional local model, configure the [semantic prerequisites](../embeddings/README.md) and run:

```sh
docker compose -f compose.yaml -f compose.semantic.yaml -f compose.web.yaml up -d --build
```

## Local frontend development

Use Node 22.12+ and run `npm ci` in this directory. Start the local development server with `npm run dev` or build with `npm run build`. On the development VM, forward port 5173 through VS Code or SSH.

The public landing page includes an illustrative dependency trace. For account registration and login, start the platform backend using the instructions in the backend README. Vite proxies account requests to the backend on port 8080.

To point the development UI at an isolated backend or SSH tunnel, set
`BRANCHBRAID_API_ORIGIN=http://127.0.0.1:18080` before `npm run dev`.
Open the Vite loopback URL in the browser so the UI, pairing approval and MCP
endpoint share one origin.

The workspace Projects section creates a named or untitled project immediately. Return to the workspace after connecting a repository to select its saved branch and link it to the project. To check creation, a lost response and retry, refresh, and later binding with a simulated API at desktop and mobile widths, run `npm run test:projects` inside `frontend`. Supply `CHROME_BIN` with the path to an installed Chrome executable or install the Playwright Chromium browser with `npx playwright-core install chromium`.

## Set up an unbound project from a local workspace

Create a project in the workspace dashboard and copy its one-time setup link. The URL before the fragment returns the setup manifest. An agent starting outside the BranchBraid checkout can download the attachment at the manifest's `helper.path` on that same origin. Save it outside the target working tree, check its bytes with `shasum -a 256` against `helper.sha256`, and review the script.

From the BranchBraid checkout, or with the path to the downloaded helper, inspect the folder where you want the agent to work:

```sh
python3 scripts/branchbraid-project-setup.py inspect --workspace /path/to/your/folder
```

Inspection runs locally without network access. It reports the selected Git remote, branch, HEAD, working tree status, and whether a locally cached remote ref differs. Use `--remote <name>` to select an existing fetch remote. For an existing private repository, a dirty checkout, an unpublished commit, or a mismatch, review the workspace and use the appropriate manual repository connection.

For a clean, published public GitHub checkout, run:

```sh
python3 scripts/branchbraid-project-setup.py propose --workspace /path/to/your/folder
```

Paste the setup link at the hidden prompt. Automation can supply it through `--link-stdin`. The helper checks GitHub's public branch HEAD, then sends the repository URL, branch, and commit to the local BranchBraid preview. Review and approve the proposal in the dashboard. A setup link expires after ten minutes and supports one proposal.

For a new local folder, `init` asks for confirmation before initializing Git and leaves existing files unstaged. To create a new public GitHub repository from a completely empty folder, sign in with `gh`, choose the owner and repository name, and run:

```sh
python3 scripts/branchbraid-project-setup.py create-empty-public \
  --workspace /path/to/empty/folder --name owner/repository --visibility public
```

Confirm the exact repository name and visibility in the terminal. The helper creates the repository, publishes one file-free root commit, and checks it out in the empty folder. Then run `propose` with the project setup link. Existing Git history and configured remotes stay under manual control.
