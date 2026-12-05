import { WorkspaceIcon } from "./WorkspacePage";
import { useId, useState } from "react";
import { changeReviewHref, codeSearchHref, indexingHref, overviewHref, repositoryMapHref, type ConnectedRepository } from "./repository-connections";
import "./repository-sidebar.css";

const groups = [
  { title: "Snapshot", links: [
    { id: "overview", icon: "home", label: "Overview" },
    { id: "indexing", icon: "index", label: "Indexing" },
  ] },
  { title: "Explore code", links: [
    { id: "search", icon: "search", label: "Code search" },
    { id: "map", icon: "folder", label: "Repository map" },
    { id: "graph", icon: "branch", label: "Graph explorer" },
    { id: "assistant", icon: "assistant", label: "Assistant" },
  ] },
  { title: "Review changes", links: [
    { id: "review", icon: "review", label: "Change review" },
    { id: "api-impact", icon: "contract", label: "Cross-repository impact" },
  ] },
  { title: "Measure", links: [
    { id: "evaluation", icon: "evaluation", label: "Model evaluation" },
    { id: "hotspots", icon: "hotspots", label: "Hotspot trends" },
  ] },
] as const;

type RepositoryPage = typeof groups[number]["links"][number]["id"];

function pageHref(page: RepositoryPage, repository: ConnectedRepository, file?: string) {
  const { repositoryId, branch } = repository;
  const commit = repository.activeCommit ?? repository.commit;
  if (page === "api-impact" || page === "assistant" || page === "evaluation" || page === "hotspots") {
    return `/${page}?${new URLSearchParams({ repository: repositoryId, branch })}`;
  }
  if (page === "overview") return overviewHref(repositoryId, branch);
  if (page === "search") return codeSearchHref(repositoryId, branch);
  if (page === "review") return changeReviewHref(repositoryId, branch);
  if (page === "indexing") return indexingHref(repositoryId, branch);
  return repositoryMapHref(repositoryId, branch, commit, file, page === "graph" ? "graph" : undefined);
}

export function RepositorySidebar({ active, repository, repositories, file }: {
  active: RepositoryPage;
  file?: string;
  repository?: ConnectedRepository;
  repositories: ConnectedRepository[];
}) {
  const menuId = useId();
  const [menuOpen, setMenuOpen] = useState(false);
  const pickerId = useId();
  const [showBranches, setShowBranches] = useState(false);
  const otherBranches = repository ? repositories.filter((item) =>
    item.repositoryId === repository.repositoryId && item.branch !== repository.branch) : [];

  return (
    <nav className="workspace-nav repository-sidebar" aria-label="Repository navigation">
      <div className="repository-sidebar-context">
        {repository && <span className="repository-owner">{repository.fullName.split("/")[0]}</span>}
        <strong>{repository?.fullName.split("/").at(-1) ?? "Workspace"}</strong>
        {repository && <code title={repository.activeCommit ?? repository.commit}>
          <WorkspaceIcon name="branch" />
          <span>{repository.branch}</span>
          <span>{(repository.activeCommit ?? repository.commit).slice(0, 7)}</span>
        </code>}
      </div>
      <button className="repository-menu-toggle" type="button" aria-expanded={menuOpen} aria-controls={menuId}
        onClick={() => setMenuOpen((open) => !open)}>
        Menu <span aria-hidden="true" />
      </button>
      <div id={menuId} className="repository-menu-body" data-open={menuOpen}>
        {repository && groups.map(({ title, links }) => (
          <div className="workspace-nav-group repository-sidebar-links" key={title}>
            <p>{title}</p>
            {links.map(({ id, icon, label }) => (
              <a key={id} aria-current={active === id ? "page" : undefined} href={pageHref(id, repository, file)}>
                <WorkspaceIcon name={icon} />{label}
              </a>
            ))}
          </div>
        ))}
        <div className="repository-sidebar-actions">
          {otherBranches.length > 0 && (
            <>
              <button className="repository-text-action" type="button" aria-expanded={showBranches}
                aria-controls={pickerId} onClick={() => setShowBranches((open) => !open)}>Switch branch</button>
              <ul id={pickerId} className="repository-branch-picker" hidden={!showBranches}>
                {otherBranches.map((item) => (
                  <li key={item.branch}><a href={pageHref(active, item)}>{item.branch}</a></li>
                ))}
              </ul>
            </>
          )}
          <a className="button repository-secondary repository-sidebar-switch" href="/workspace#repositories">Switch repository</a>
        </div>
      </div>
    </nav>
  );
}
