import { useEffect, useRef, useState } from "react";
import { overviewHref, indexingHref, useRepositoryConnections } from "./repository-connections";
import { requestWithCsrf } from "./auth-request";
import { LoadingStatus } from "./LoadingStatus";
import { WorkspaceIcon, WorkspacePage } from "./WorkspacePage";
import { WorkspaceProjects } from "./WorkspaceProjects";

function WorkspaceRepositories({ connections, retry, refresh }: ReturnType<typeof useRepositoryConnections>) {
  const [visibility, setVisibility] = useState<"All" | "Private" | "Public">("All");
  const [removing, setRemoving] = useState<string>();
  const [removeError, setRemoveError] = useState("");

  async function removeRepository(repositoryId: string, fullName: string) {
    if (!window.confirm(`Remove ${fullName} from BranchBraid? This removes its saved indexes and disconnects it from any projects.`)) return;
    setRemoving(repositoryId);
    setRemoveError("");
    try {
      const result = await requestWithCsrf(`/v1/github/connections/${encodeURIComponent(repositoryId)}`, "DELETE");
      if (!result.ok) throw new Error("Removal failed");
      refresh();
    } catch {
      setRemoveError(`Could not remove ${fullName}. Try again.`);
    } finally {
      setRemoving(undefined);
    }
  }

  const section = useRef<HTMLElement>(null);

  // The connections API returns branches in most recently connected order.
  const seenRepositories = new Set<string>();
  const repositories = connections.kind === "ready" ? connections.repositories.filter(({ repositoryId }) => {
    if (seenRepositories.has(repositoryId)) return false;
    seenRepositories.add(repositoryId);
    return true;
  }) : [];

  const privateCount = repositories.filter((repo) => repo.privateRepository).length;
  const counts = { All: repositories.length, Private: privateCount, Public: repositories.length - privateCount };
  const visible = repositories.filter((repo) => visibility === "All" || repo.privateRepository === (visibility === "Private"));

  useEffect(() => {
    if (window.location.hash === "#repositories") section.current?.scrollIntoView();
  }, []);

  return (
    <section className="workspace-repositories" id="repositories" ref={section} aria-labelledby="workspace-repositories-title">
      <div className="workspace-list-heading">
        <h2 id="workspace-repositories-title">Repositories</h2>
        {repositories.length > 0 && <div className="workspace-visibility" role="group" aria-label="Filter by visibility">
          {(["All", "Private", "Public"] as const).map((filter) => (
            <button type="button" key={filter} aria-pressed={visibility === filter} onClick={() => setVisibility(filter)}>
              {filter} <span>{counts[filter]}</span>
            </button>
          ))}
        </div>}
      </div>
      {connections.kind === "error" ? (
        <div className="workspace-empty">
          <div>
            <p role="alert">Could not load your connected repositories.</p>
            <button type="button" className="repository-text-action" onClick={retry}>Try again</button>
          </div>
        </div>
      ) : connections.kind === "loading" ? (
        <div className="workspace-empty"><LoadingStatus>Loading repositories…</LoadingStatus></div>
      ) : repositories.length === 0 ? (
        <div className="workspace-empty">
          <span className="workspace-empty-icon"><WorkspaceIcon name="branch" /></span>
          <div>
            <h3>No repositories connected</h3>
            <p>Connect a GitHub repository to index its branches and explore the code.</p>
          </div>
        </div>
      ) : visible.length === 0 ? (
        <div className="workspace-empty">
          <div><h3>No {visibility.toLowerCase()} repositories</h3>
            <button type="button" className="repository-text-action" onClick={() => setVisibility("All")}>Show all repositories</button>
          </div>
        </div>
      ) : (
        <>
        {removeError && <p role="alert">{removeError}</p>}
        <ul className="workspace-repository-list">
          {visible.map((repository) => (
            <li className="workspace-repository" key={repository.repositoryId}>
              <span className="workspace-empty-icon"><WorkspaceIcon name="folder" /></span>
              <div>
                <h3><a href={overviewHref(repository.repositoryId, repository.branch)}>
                  <span className="workspace-owner">{repository.fullName.split("/")[0]} / </span>{repository.fullName.split("/").at(-1)}
                </a></h3>
                <p className="workspace-branch-meta"><WorkspaceIcon name="branch" /><code>{repository.branch}</code> <span aria-hidden="true">·</span> <code title={repository.commit}>{repository.commit.slice(0, 7)}</code></p>
              </div>
              <span className="workspace-repository-status">
                <small>{repository.privateRepository ? "Private" : "Public"}</small>
                <a className="repository-text-action" href={indexingHref(repository.repositoryId, repository.branch)}>View indexing</a>
                <button type="button" className="repository-text-action" disabled={removing !== undefined}
                  aria-label={`Remove ${repository.fullName}`}
                  onClick={() => void removeRepository(repository.repositoryId, repository.fullName)}>
                  {removing === repository.repositoryId ? "Removing…" : "Remove"}
                </button>
              </span>
            </li>
          ))}
        </ul>
        </>
      )}
    </section>
  );
}

function HomeContent() {
  const saved = useRepositoryConnections();
  return <><WorkspaceProjects connections={saved.connections} refreshConnections={saved.refresh} /><WorkspaceRepositories {...saved} /></>;
}

export function WorkspaceHome() {
  return (
    <WorkspacePage page="home">
      {() => (
        <>
          <div className="workspace-home-heading">
            <div>
              <h1>Your workspace</h1>
              <p>Create a project or explore a connected repository.</p>
            </div>
            <a className="button workspace-connect" href="/connect-repository">
              <WorkspaceIcon name="plus" />Connect repository
            </a>
          </div>
          <HomeContent />
        </>
      )}
    </WorkspacePage>
  );
}
