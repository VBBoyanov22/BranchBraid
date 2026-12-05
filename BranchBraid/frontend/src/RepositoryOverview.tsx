import { RepositorySidebar } from "./RepositorySidebar";
import { LoadingStatus } from "./LoadingStatus";
import { WorkspacePage } from "./WorkspacePage";
import { useIndexingJob } from "./indexing-job";
import { useMapData, type FileSummary } from "./RepositoryMap";
import {
  changeReviewHref, indexingHref, repositoryMapHref, useRepositoryConnections, type ConnectedRepository,
} from "./repository-connections";
import "./repository-overview.css";

const formatCount = new Intl.NumberFormat();

function IndexedEvidence({ repository, commit }: { repository: ConnectedRepository; commit: string }) {
  const { repositoryId, branch } = repository;
  const parameters = new URLSearchParams({ branch, commit });
  const { current, retry } = useMapData<{ files: FileSummary[] }>(
    `/v1/github/repositories/${encodeURIComponent(repositoryId)}/map?${parameters}`);
  const files = current?.data?.files;
  const preview = files?.filter((file) => file.symbolCount > 0).slice(0, 4) ?? [];
  const examples = preview.length ? preview : files?.slice(0, 4);

  return (
    <section className="overview-evidence" aria-labelledby="overview-evidence-title">
      <h2 id="overview-evidence-title">Indexed evidence</h2>
      {!current && <LoadingStatus>Loading indexed files…</LoadingStatus>}
      {current?.error !== undefined && (
        <p role="alert">Could not load indexed files. <button className="repository-text-action" onClick={retry}>Try again</button></p>
      )}
      {examples?.length === 0 && <p>No eligible files were indexed in this snapshot.</p>}
      {!!examples?.length && (
        <ul className="overview-evidence-list">
          {examples.map((file) => (
            <li key={file.path}>
              <div>
                <code>{file.path}</code>
                <p>{file.language} · {formatCount.format(file.symbolCount)} {file.symbolCount === 1 ? "symbol" : "symbols"}</p>
              </div>
              <a href={repositoryMapHref(repositoryId, branch, commit, file.path)}>View in map <span className="overview-sr">for {file.path}</span></a>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

function OverviewSnapshot({ repository }: { repository: ConnectedRepository }) {
  const { repositoryId, branch, fullName } = repository;
  const { job, error, refresh } = useIndexingJob(repositoryId, branch);
  const commit = job?.commit ?? repository.commit;
  const counts = job?.state === "ready" ? job.counts : null;
  const index = indexingHref(repositoryId, branch);
  const impact = `/api-impact?${new URLSearchParams({ repository: repositoryId, branch })}`;
  const unavailable = job?.state === "reauthorize";
  const map = repositoryMapHref(repositoryId, branch, commit, undefined, "graph");
  const status = error ? "Status unavailable" : ({
    idle: "Index not started", queued: "Queued for indexing", fetching: "Fetching snapshot", parsing: "Building code map",
    ready: "Index ready", failed: "Needs attention", reauthorize: "GitHub access needed",
  })[job?.state ?? "idle"];
  const metrics = [
    ["Indexed files", counts?.indexedFiles, `Text files at ${commit.slice(0, 7)}`],
    ["Dependency edges", counts?.imports, "Resolved import relationships"],
    ["Indexed symbols", counts?.symbols, "Definitions found in source"],
  ] as const;

  return (
    <div className="repository-overview">
      <div className="page-heading">
        <p className="workspace-kicker">{fullName} / {branch}</p>
        <div className="overview-heading">
          <h1>Repository overview</h1>
          {(job || error) && <span className="overview-status" data-ready={!!counts} role="status">{status}</span>}
        </div>
      </div>
      {error ? (
        <p className="overview-feedback" role="alert">{error} <button className="repository-text-action" onClick={refresh}>Try again</button></p>
      ) : !job ? (
        <div className="overview-feedback"><LoadingStatus>Loading snapshot status…</LoadingStatus></div>
      ) : !counts && (
        <p className="overview-feedback">{unavailable ? "Reconnect GitHub to view this repository’s snapshot." : "Open indexing to check this branch’s progress."}{" "}
          <a href={unavailable ? "/connect-repository" : index}>{unavailable ? "Reconnect GitHub" : "View indexing"}</a>
        </p>
      )}
      <dl className="overview-metrics">
        {metrics.map(([name, value, description]) => (
          <div className="overview-card" key={name}>
            <dt>{name}</dt>
            <dd>{value === undefined ? "—" : formatCount.format(value)}</dd>
            <p>{description}</p>
          </div>
        ))}
      </dl>

      <div className="overview-actions">
        <section className="overview-card overview-review">
          <h2>Review a pull request</h2>
          <p>See changed files, direct import evidence, and tests to inspect first.</p>
          <div className="overview-card-action">
            <a className="button lime" href={changeReviewHref(repository.repositoryId, repository.branch)}>Open Change Review</a>
          </div>
        </section>
        <section className="overview-card overview-map-action">
          <h2>Trace an import</h2>
          <p>Follow a dependency to the exact source line.</p>
          <div className="overview-card-action">
            <a className="button repository-secondary" href={counts ? map : index}>
              {counts ? "Open Graph Explorer" : "View indexing"}
            </a>
          </div>
        </section>
        {counts && !repository.privateRepository && <section className="overview-card overview-api-action">
          <h2>Check an API change</h2>
          <p>Find client code in another repository that still reads a removed response field.</p>
          <div className="overview-card-action">
            <a className="button repository-secondary" href={impact}>Open cross-repository impact</a>
          </div>
        </section>}
      </div>

      {counts && !error && <IndexedEvidence repository={repository} commit={commit} />}
    </div>
  );
}

export function RepositoryOverview() {
  const params = new URLSearchParams(window.location.search);
  const id = params.get("repository");
  const branch = params.get("branch");
  const { connections, retry } = useRepositoryConnections();
  const repos = connections.kind === "ready" ? connections.repositories : [];
  const repository = repos.find((item) => item.repositoryId === id && item.branch === branch);
  return (
    <WorkspacePage page="overview" navigation={
      <RepositorySidebar active="overview" repository={repository} repositories={repos} />
    }>
      {() => repository ? <OverviewSnapshot repository={repository} /> : (
        <div className="repository-overview">
          <h1>Repository overview</h1>
          {connections.kind === "loading" ? <LoadingStatus>Loading repositories…</LoadingStatus> :
            connections.kind === "error" ? (
              <p role="alert">Could not load repositories. <button className="repository-text-action" onClick={retry}>Try again</button></p>
            ) : (
              <p>Choose a connected branch from <a className="repository-text-action" href="/workspace#repositories">your repositories</a>.</p>
            )}
        </div>
      )}
    </WorkspacePage>
  );
}
