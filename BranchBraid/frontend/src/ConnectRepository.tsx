import { indexingHref } from "./repository-connections";
import { navigate } from "./navigation";
import { useEffect, useState, type FormEvent } from "react";
import { postWithCsrf } from "./auth-request";
import { ThemePicker, ThemeWordmark } from "./theme";
import { LoadingStatus } from "./LoadingStatus";
import "./connect-repository.css";

type Repository = {
  id: string;
  fullName: string;
  privateRepository: boolean;
  defaultBranch: string;
};
type GitHubConnection = {
  configured: boolean;
  login: string | null;
  installationUrl: string | null;
  privateAccess: boolean;
};
type Workspace =
  | { kind: "loading" | "signed-out" | "failed" }
  | {
      kind: "ready";
      connection: GitHubConnection;
      repositories: Repository[];
      listError?: string;
    };
type Branches = { repositoryId: string; options: string[]; error?: string };

const github = "/v1/github";

function providerError(status: number) {
  return status === 429
    ? "GitHub’s rate limit was reached. Try again in a few minutes."
    : "Could not load data from GitHub. Check the app’s repository access and try again.";
}

function IndexScope() {
  return (
    <aside className="index-scope" aria-labelledby="index-scope-title">
      <p className="connect-kicker">Index scope</p>
      <h2 id="index-scope-title">What gets indexed</h2>
      <ul>
        <li>Source files and symbols</li>
        <li>Imports and dependencies</li>
        <li>Commit and co-change history</li>
        <li>Available test evidence</li>
      </ul>
      <svg
        className="index-scope-graph"
        width="266"
        height="120"
        viewBox="0 0 266 120"
        aria-hidden="true"
      >
        <g fill="none" stroke="#709474" strokeWidth="2">
          <path d="M8 85H68C100 85 95 30 132 30h115M68 85h70c28 0 24-35 61-35h52" />
          <path stroke="#C9F47D" d="M8 85h243" />
        </g>
        <g fill="#C9F47D">
          <circle cx="8" cy="85" r="5" />
          <circle cx="68" cy="85" r="5" />
          <circle cx="139" cy="85" r="5" />
          <circle cx="251" cy="85" r="5" />
          <circle cx="247" cy="30" r="4" />
          <circle cx="251" cy="50" r="4" />
        </g>
      </svg>
    </aside>
  );
}

export function ConnectRepository() {
  const [query, setQuery] = useState("");
  const [repositoryInput, setRepositoryInput] = useState("");
  const [namedRepository, setNamedRepository] = useState<Repository>();
  const [lookingUp, setLookingUp] = useState(false);
  const [lookupError, setLookupError] = useState("");
  const [workspace, setWorkspace] = useState<Workspace>({ kind: "loading" });
  const [selectedId, setSelectedId] = useState("");
  const [branch, setBranch] = useState("");
  const [branches, setBranches] = useState<Branches | null>(null);
  const [connecting, setConnecting] = useState(false);
  const [connectionError, setConnectionError] = useState("");
  const [reload, setReload] = useState(0);
  const [refreshing, setRefreshing] = useState(false);
  const [authorizing, setAuthorizing] = useState(false);
  const [authError, setAuthError] = useState(() => {
    const outcome = new URLSearchParams(window.location.search).get("github");
    if (outcome === "cancelled") return "GitHub authorization was cancelled.";
    if (outcome === "error")
      return "GitHub authorization failed. Try connecting again.";
    return "";
  });
  const grantedRepositories = workspace.kind === "ready" ? workspace.repositories : [];
  const repositories = namedRepository
    ? [namedRepository, ...grantedRepositories.filter(({ id }) => id !== namedRepository.id)]
    : grantedRepositories;
  const repository =
    repositories.find(({ id }) => id === selectedId) ?? repositories[0];
  const direct = repository !== undefined && repository === namedRepository;
  const repositoryPath = direct ? "/repository-by-name" : `/repositories/${repository?.id}`;
  const term = query.trim().toLowerCase();
  const matches = repositories.filter(({ fullName }) =>
    fullName.toLowerCase().includes(term),
  );
  const branchState =
    branches?.repositoryId === repository?.id ? branches : null;

  useEffect(() => {
    const request = new AbortController();
    const options = { signal: request.signal, cache: "no-store" as const };
    async function load() {
      try {
        const status = await fetch(github + "/connection", options);
        if (request.signal.aborted) return;
        if (status.status === 401) {
          setWorkspace({ kind: "signed-out" });
          return;
        }
        if (!status.ok) throw new Error("Connection unavailable");
        const connection: GitHubConnection = await status.json();
        if (!connection.login) {
          setWorkspace({ kind: "ready", connection, repositories: [] });
          return;
        }
        const list = await fetch(github + "/repositories", options);
        if (request.signal.aborted) return;
        if (list.status === 401) {
          setWorkspace({
            kind: "ready",
            connection: { ...connection, login: null },
            repositories: [],
          });
          setAuthError("Your GitHub access expired. Connect GitHub again.");
          return;
        }
        if (!list.ok) {
          setWorkspace({
            kind: "ready",
            connection,
            repositories: [],
            listError: providerError(list.status),
          });
          return;
        }
        const repositories: Repository[] = await list.json();
        if (!request.signal.aborted) {
          setWorkspace({ kind: "ready", connection, repositories });
        }
      } catch {
        if (!request.signal.aborted) setWorkspace({ kind: "failed" });
      } finally {
        if (!request.signal.aborted) setRefreshing(false);
      }
    }
    void load();
    return () => request.abort();
  }, [reload]);

  useEffect(() => {
    if (!repository) return;
    const request = new AbortController();
    const { id, defaultBranch, fullName } = repository;
    async function loadBranches() {
      try {
        const suffix = direct ? "?" + new URLSearchParams({ name: fullName }) : "";
        const response = await fetch(`${github}${repositoryPath}/branches${suffix}`, {
          signal: request.signal,
          cache: "no-store",
        });
        if (request.signal.aborted) return;
        if (response.status === 401) {
          setAuthError("Your GitHub access expired. Connect GitHub again.");
          setReload((count) => count + 1);
          return;
        }
        if (!response.ok) {
          setBranches({
            repositoryId: id,
            options: [],
            error: providerError(response.status),
          });
          return;
        }
        const options: string[] = await response.json();
        if (!request.signal.aborted) {
          setBranches({ repositoryId: id, options });
          setBranch((current) => options.includes(current)
            ? current
            : options.includes(defaultBranch) ? defaultBranch : (options[0] ?? ""));
        }
      } catch {
        if (!request.signal.aborted)
          setBranches({
            repositoryId: id,
            options: [],
            error: providerError(0),
          });
      }
    }
    void loadBranches();
    return () => request.abort();
  }, [repository, direct, repositoryPath]);

  function refresh() {
    if (refreshing || connecting) return;
    if (workspace.kind === "ready") {
      setRefreshing(true);
    } else {
      setWorkspace({ kind: "loading" });
    }
    setConnectionError("");
    setReload((count) => count + 1);
  }

  async function connectGitHub() {
    setAuthorizing(true);
    setAuthError("");
    try {
      const response = await postWithCsrf(github + "/authorize");
      if (response.status === 401) {
        setWorkspace({ kind: "signed-out" });
        return;
      }
      if (!response.ok) throw new Error("Could not authorize");
      const { url } = await response.json();
      window.location.assign(url);
    } catch {
      setAuthError("Could not open GitHub authorization. Try again.");
    } finally {
      setAuthorizing(false);
    }
  }

  async function findRepository(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (lookingUp || connecting || refreshing) return;
    const name = repositoryInput.trim().replace(/^https:\/\/github\.com\//i, "").replace(/\/$/, "");
    if (!/^[a-z0-9-]{1,39}\/[a-z0-9_.-]{1,100}$/i.test(name)
      || name.endsWith("/.") || name.endsWith("/..")) {
      setLookupError("Enter a GitHub repository URL or owner/repository.");
      return;
    }

    setLookingUp(true);
    setLookupError("");
    try {
      const result = await fetch(github + "/repository-by-name?" + new URLSearchParams({ name }),
        { cache: "no-store" });
      if (result.status === 401) {
        setWorkspace({ kind: "signed-out" });
        return;
      }
      if (!result.ok) {
        setLookupError(result.status === 403 || result.status === 404
          ? "GitHub could not open this repository. For a private repository, connect GitHub, check your plan, and ask the owner to grant the BranchBraid GitHub App access."
          : providerError(result.status));
        return;
      }
      const found: Repository = await result.json();
      setNamedRepository(found);
      setSelectedId(found.id);
      setBranches(null);
      setBranch("");
      setQuery("");
      setConnectionError("");
    } catch {
      setLookupError("Could not look up this repository. Try again.");
    } finally {
      setLookingUp(false);
    }
  }

  async function connectRepository(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (connecting || lookingUp || refreshing || !repository || !branchState?.options.includes(branch)) return;
    setConnecting(true);
    setConnectionError("");
    try {
      const details = new URLSearchParams({ branch });
      if (direct) {
        details.set("name", repository.fullName);
        details.set("repositoryId", repository.id);
      }
      const result = await postWithCsrf(`${github}${repositoryPath}/connect`, details);
      if (result.ok) {
        navigate(indexingHref(repository.id, branch));
        return;
      }
      if (result.status === 401) {
        setReload((count) => count + 1);
        setAuthError("Your session or GitHub access expired. Reconnect and try again.");
      } else if (result.status === 403 || result.status === 404 || result.status === 409) {
        setConnectionError("This branch is unavailable. Check your GitHub permissions and plan, then refresh.");
      } else {
        setConnectionError(providerError(result.status));
      }
    } catch {
      setConnectionError("Could not save your repository connection. Try again.");
    }
    setConnecting(false);
  }

  return (
    <div className="connect-page">
      <a className="skip" href="#setup-main">Skip to content</a>
      <header className="connect-header">
        <a href="/" aria-label="BranchBraid home" className="connect-brand">
          <ThemeWordmark />
        </a>
        <a className="connect-workspace" href="/workspace">Workspace</a>
        {repository && (
          <span className="connect-context">{repository.fullName}</span>
        )}
        <ThemePicker />
      </header>

      <main id="setup-main" tabIndex={-1} className="connect-content">
        <div className="connect-heading page-heading">
          <h1>Connect a repository</h1>
          <p>Choose the codebase and branch you want to explore.</p>
        </div>

        <div className="connect-grid">
          <section
            className="repository-card"
            aria-labelledby="repository-list-title"
          >
            <h2 id="repository-list-title">GitHub repositories</h2>
            {authError && (
              <p className="repository-feedback" role="alert">
                {authError}
              </p>
            )}
            {workspace.kind === "ready" && !workspace.connection.privateAccess && (
              <div className="repository-plan-note">
                <p>Private repositories require an active trial or subscription. Public repositories are free.</p>
                <a className="repository-text-action" href="/account#billing">View your plan</a>
              </div>
            )}
            {workspace.kind === "loading" && (
              <LoadingStatus className="connect-description">Loading GitHub connection…</LoadingStatus>
            )}
            {workspace.kind === "signed-out" && (
              <div className="repository-connect">
                <p>Log in to BranchBraid to connect your GitHub account.</p>
                <a className="button" href="/login">
                  Log in
                </a>
              </div>
            )}
            {workspace.kind === "failed" && (
              <div className="repository-connect">
                <p>Could not check the GitHub connection.</p>
                <button type="button" className="button" onClick={refresh}>
                  Try again
                </button>
              </div>
            )}
            {workspace.kind === "ready" && !workspace.connection.configured && (
              <p className="repository-feedback" role="status">
                GitHub connection is unavailable until a GitHub App is
                configured.
              </p>
            )}
            {workspace.kind === "ready" &&
              workspace.connection.configured &&
              !workspace.connection.login && (
                <div className="repository-connect">
                  <p>
                    Connect GitHub to choose public and private repositories
                    you’ve granted to BranchBraid.
                  </p>
                  <button
                    type="button"
                    className="button"
                    disabled={authorizing}
                    onClick={connectGitHub}
                  >
                    {authorizing ? "Opening GitHub…" : "Connect GitHub"}
                  </button>
                </div>
              )}
            {workspace.kind === "ready" && workspace.connection.login && (
              <>
                <div className="repository-account">
                  <p className="connect-description">
                    Connected as @{workspace.connection.login}
                  </p>
                  <button
                    type="button"
                    className="repository-text-action repository-refresh"
                    onClick={refresh}
                    aria-disabled={refreshing || connecting}
                  >
                    {refreshing ? "Refreshing…" : "Refresh"}
                  </button>
                  {workspace.connection.installationUrl && (
                    <a
                      className="repository-text-action"
                      href={workspace.connection.installationUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      Manage access on GitHub
                    </a>
                  )}
                </div>
                {workspace.listError && (
                  <p className="repository-feedback" role="alert">
                    {workspace.listError}
                  </p>
                )}
                {!workspace.listError && repositories.length === 0 && (
                  <div className="repository-connect">
                    <p>
                      {workspace.connection.privateAccess
                        ? "Install the BranchBraid GitHub App and grant access to at least one repository. Then refresh this list."
                        : "Grant the BranchBraid GitHub App access to a public repository, then refresh this list."}
                    </p>
                  </div>
                )}
              </>
            )}
            {workspace.kind === "ready" && (
              <form className="repository-direct" onSubmit={findRepository} aria-busy={lookingUp}>
                <label htmlFor="repository-url">Find a repository by URL</label>
                <p className="connect-description">
                  Open a public repository or a shared private repository you can access through the BranchBraid GitHub App.
                </p>
                <div className="repository-direct-controls">
                  <input id="repository-url" className="repository-search" type="text"
                    placeholder="https://github.com/owner/repository" value={repositoryInput}
                    disabled={lookingUp || connecting}
                    onChange={(event) => {
                      setRepositoryInput(event.currentTarget.value);
                      setLookupError("");
                    }} />
                  <button className="button" type="submit"
                    disabled={!repositoryInput.trim() || lookingUp || connecting || refreshing}>
                    {lookingUp ? "Looking up…" : "Find repository"}
                  </button>
                </div>
                {lookupError && <p className="repository-feedback" role="alert">{lookupError}</p>}
              </form>
            )}
            {workspace.kind === "ready" && repository && (
              <form onSubmit={connectRepository} aria-busy={connecting}>
                <input
                  className="repository-search"
                  type="search"
                  aria-label="Search repositories"
                  placeholder="Search repositories…"
                  value={query}
                  disabled={connecting}
                  onChange={(event) => {
                    setQuery(event.currentTarget.value);
                    setConnectionError("");
                  }}
                />
                <fieldset
                  className="repository-list"
                  aria-label="Choose a repository"
                  aria-busy={refreshing}
                  disabled={connecting}
                >
                  {matches.map((choice) => {
                    const selected = choice.id === repository.id;
                    return (
                      <label
                        className="repository-option"
                        key={choice.id}
                        data-selected={selected}
                      >
                        <input
                          type="radio"
                          name="repository"
                          value={choice.id}
                          checked={selected}
                          onChange={() => {
                            setSelectedId(choice.id);
                            setBranches(null);
                            setBranch("");
                            setConnectionError("");
                          }}
                        />
                        <span className="repository-name">
                          {choice.fullName}
                        </span>
                        <span className="repository-state">
                          {choice.privateRepository ? "Private" : "Public"}
                        </span>
                      </label>
                    );
                  })}
                  {matches.length === 0 && (
                    <div className="repository-empty" role="status">
                      <p>No repositories match your search.</p>
                      <button type="button" onClick={() => setQuery("")}>
                        Clear search
                      </button>
                    </div>
                  )}
                </fieldset>

                <div className="repository-actions">
                  <label
                    className="repository-branch"
                    htmlFor="repository-branch"
                  >
                    <span className="connect-kicker">Branch</span>
                    <select
                      id="repository-branch"
                      value={branchState ? branch : ""}
                      disabled={connecting || !branchState?.options.length}
                      onChange={(event) => {
                        setBranch(event.currentTarget.value);
                        setConnectionError("");
                      }}
                    >
                      {!branchState?.options.length && (
                        <option value="">
                          {!branchState
                            ? "Loading branches…"
                            : branchState.error
                              ? "Branches unavailable"
                              : "No branches"}
                        </option>
                      )}
                      {branchState?.options.map((name) => (
                        <option key={name}>{name}</option>
                      ))}
                    </select>
                  </label>
                  <button
                    type="submit"
                    className="button"
                    disabled={
                      connecting || lookingUp || refreshing || !matches.includes(repository) ||
                      !branchState?.options.includes(branch)
                    }
                  >
                    {connecting ? "Connecting…" : "Connect repository"}
                  </button>
                </div>
                {branchState?.error && (
                  <p className="repository-feedback" role="alert">
                    {branchState.error}
                  </p>
                )}
                {connectionError && <p className="repository-feedback" role="alert">{connectionError}</p>}
              </form>
            )}
          </section>

          <IndexScope />
        </div>
      </main>
    </div>
  );
}
