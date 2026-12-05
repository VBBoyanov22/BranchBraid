import type { ReactNode } from "react";
import { WorkspacePage } from "./WorkspacePage";
import { RepositorySidebar } from "./RepositorySidebar";
import { LoadingStatus } from "./LoadingStatus";
import { useRepositoryConnections, type ConnectedRepository } from "./repository-connections";
import "./repository-insight.css";

export function RepositoryInsight({ page, title, description, children }: {
  page: "assistant" | "evaluation" | "hotspots" | "api-impact";
  title: string;
  description: string;
  children: (repository: ConnectedRepository, repositories: ConnectedRepository[]) => ReactNode;
}) {
  const params = new URLSearchParams(window.location.search);
  const { connections, retry } = useRepositoryConnections();
  const repositories = connections.kind === "ready" ? connections.repositories : [];
  const repository = repositories.find((item) => item.repositoryId === params.get("repository") && item.branch === params.get("branch"));

  return <WorkspacePage page={page} navigation={<RepositorySidebar active={page} repository={repository} repositories={repositories} />}>
    {() => <div className="repository-insight">
      <div className="page-heading">
        {repository && <p className="workspace-kicker">{repository.fullName} / {repository.branch} / <code title={repository.commit}>{repository.commit.slice(0, 7)}</code></p>}
        <h1>{title}</h1>
        <p>{description}</p>
      </div>
      {repository ? children(repository, repositories)
        : connections.kind === "loading" ? <LoadingStatus>Loading repositories…</LoadingStatus>
        : connections.kind === "error" ? <InsightError status={0} retry={retry} />
        : <p>Choose a branch from <a href="/workspace#repositories">your repositories</a>.</p>}
    </div>}
  </WorkspacePage>;
}

export function InsightError({ status, retry }: { status: number; retry: () => void }) {
  if (status === 401) return <p role="alert">Your session ended. <a href="/login">Log in again</a>.</p>;
  if (status === 403 || status === 412) return <p role="alert">GitHub access could not be verified. <a href="/connect-repository">Check repository access</a>.</p>;
  if (status === 409) return <p role="alert">The connected commit changed. <button type="button" className="repository-text-action"
    onClick={() => window.location.reload()}>Reload this page</button>.</p>;
  if (status === 429) return <p role="alert">GitHub’s rate limit was reached. Try again after it resets.</p>;
  return <p role="alert">Could not load the repository data. <button type="button" className="repository-text-action" onClick={retry}>Try again</button></p>;
}
