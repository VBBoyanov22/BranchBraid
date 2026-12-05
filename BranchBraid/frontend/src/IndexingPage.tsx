import { useCallback, type ReactNode } from "react";
import { isIndexing, useIndexingJob, type IndexingJob } from "./indexing-job";
import { BranchIndexing } from "./BranchIndexing";
import { AgentPairing } from "./AgentPairing";
import { LoadingStatus } from "./LoadingStatus";
import { repositoryMapHref, useRepositoryConnections, type ConnectedRepository } from "./repository-connections";
import { RepositorySidebar } from "./RepositorySidebar";
import { WorkspacePage } from "./WorkspacePage";
import { ThemePicker, ThemeWordmark } from "./theme";
import "./indexing.css";

type Snapshot = {
  fullName: string;
  branch: string;
  commit: string;
  privateRepository: boolean;
};

const sample: Snapshot = {
  fullName: "atlas-labs/core-api",
  branch: "main",
  commit: "7ac91e2",
  privateRepository: false,
};

const stages = [
  { title: "Fetch snapshot", description: "Fetch the source at the pinned commit", preview: "Pinned main at 7ac91e2", status: "Complete" },
  { title: "Parse source symbols", description: "Find definitions in supported source files", preview: "248 files parsed", status: "Complete" },
  { title: "Resolve imports", description: "Link files through their dependencies", preview: "183 of 248 files processed", status: "In progress" },
  { title: "Publish repository map", description: "Starts after graph validation", preview: "Starts after graph validation", status: "Queued" },
];

function IndexingLayout({ navigation, repository, description, children }: {
  navigation?: ReactNode;
  repository?: string;
  description?: ReactNode;
  children: ReactNode;
}) {
  const content = (
    <>
      <div className="connect-heading page-heading">
        <h1>Repository indexing</h1>
        {description && <p>{description}</p>}
      </div>
      {children}
    </>
  );
  if (navigation) {
    return (
      <WorkspacePage page="indexing" navigation={navigation}>
        {() => <div className="repository-indexing">{content}</div>}
      </WorkspacePage>
    );
  }

  return (
    <div className="connect-page indexing-page">
      <a className="skip" href="#setup-main">Skip to content</a>
      <header className="connect-header indexing-header">
        <a href="/" aria-label="BranchBraid home" className="connect-brand"><ThemeWordmark /></a>
        <a className="connect-workspace" href="/workspace">Workspace</a>
        {repository && <span className="connect-context" title={repository}>{repository}</span>}
        <ThemePicker />
      </header>

      <main id="setup-main" tabIndex={-1} className="connect-content">{content}</main>
    </div>
  );
}

const statusLabels = {
  idle: "Not started",
  queued: "Queued for indexing",
  fetching: "Fetching snapshot",
  parsing: "Building code map",
  ready: "Ready",
  failed: "Needs attention",
  reauthorize: "GitHub access needed",
} satisfies Record<IndexingJob["state"], string>;

function stageStatus(state: IndexingJob["state"] | undefined, index: number) {
  if (state === "ready") return "Complete";
  if (state === "fetching" && index === 0) return "In progress";
  if (state === "parsing" && index === 0) return "Complete";
  if (state === "parsing" && index === 1) return "In progress";
  return "Pending";
}

function IndexingRun({ snapshot, preview = false, live, repositories = [], onBatchComplete }: {
  snapshot: Snapshot & { repositoryId?: string };
  preview?: boolean;
  live?: ReturnType<typeof useIndexingJob>;
  repositories?: ConnectedRepository[];
  onBatchComplete?: () => void;
}) {
  const { repositoryId } = snapshot;
  const job = live?.job ?? null;
  const commit = job?.commit ?? snapshot.commit;
  const shortCommit = commit.slice(0, 7);
  const status = preview ? "Running" : job ? statusLabels[job.state] : "Loading status";
  const running = isIndexing(job);
  const canStart = job?.state === "idle" || job?.state === "failed";
  const published = job?.activeCommit ?? (job?.state === "ready" ? commit : null);
  const ready = job?.state === "ready";
  const description = preview
    ? "Sample run for atlas-labs/core-api. Progress and counts are illustrative."
    : <>Index the pinned commit for <strong>{snapshot.fullName}</strong> to map its source files.</>;

  return (
    <IndexingLayout repository={snapshot.fullName} description={description} navigation={repositoryId && (
      <RepositorySidebar active="indexing" repository={{ ...snapshot, repositoryId, commit }} repositories={repositories} />
    )}>
      {repositoryId && (
        <div className="indexing-card">
          {published && !snapshot.privateRepository ? (
            <AgentPairing key={`${repositoryId}:${snapshot.branch}:${published}`}
              repositoryId={repositoryId} branch={snapshot.branch} commit={published} />
          ) : (
            <section aria-labelledby="agent-pairing-title">
              <h3 id="agent-pairing-title">Connect a coding agent</h3>
              {snapshot.privateRepository ? (
                <>
                  <p>MCP setup is available for indexed public repositories. This repository is private.</p>
                  <a className="button indexing-action" href="/connect-repository">Choose a public repository</a>
                </>
              ) : (
                <p>Index this branch to create an agent setup link for its published commit.</p>
              )}
            </section>
          )}
        </div>
      )}
      {repositoryId && onBatchComplete && (
        <BranchIndexing repositoryId={repositoryId} branch={snapshot.branch} onComplete={onBatchComplete} />
      )}
      <div className="indexing-grid">
        <section className="indexing-card" aria-labelledby="initial-index-title">
          <div className="indexing-card-heading">
            <h2 id="initial-index-title">Initial index</h2>
            {published && repositoryId && (
              <a className="button indexing-action" style={{ marginTop: 0 }}
                href={repositoryMapHref(repositoryId, snapshot.branch, published)}>
                Open repository map
              </a>
            )}
            <span className="indexing-pill" data-running={preview || running || ready} role="status">{status}</span>
          </div>
          <p className="indexing-metadata">
            {preview && <span>Job 184</span>}
            <span>{snapshot.branch}</span>
            <span title={commit}>{shortCommit}</span>
          </p>
          <div className="indexing-progress" role="progressbar" aria-label="Initial index progress"
            aria-valuenow={preview ? 68 : running ? undefined : ready ? 100 : 0} aria-valuetext={preview ? "68% in sample run" : status}>
            <span data-progress={preview ? "sample" : running ? "running" : ready ? "done" : undefined} />
          </div>
          <ol className="indexing-stages" role="list">
            {stages.map((stage, index) => {
              const step = preview ? stage.status : stageStatus(job?.state, index);
              return (
              <li key={stage.title} aria-current={step === "In progress" ? "step" : undefined}>
                <span className="indexing-stage-number" aria-hidden="true">0{index + 1}</span>
                <div>
                  <h3>{preview && index === 1 ? "Parse Python symbols" : stage.title}</h3>
                  <p>{preview ? stage.preview : stage.description}</p>
                </div>
                <span className="indexing-stage-status">{step}</span>
              </li>
              );
            })}
          </ol>
        </section>

        <aside className="indexing-card indexing-snapshot" aria-labelledby="snapshot-title">
          <p className="indexing-label" id="snapshot-title">Snapshot</p>
          <h2>{snapshot.fullName.split("/").at(-1)}</h2>
          <p>{preview ? "Python repository" : snapshot.privateRepository ? "Private repository" : "Public repository"}</p>
          <dl>
            <div>
              <dt className="indexing-label">Index policy</dt>
              <dd>{preview ? "Refresh on new commits" : "Pinned commit"}</dd>
            </div>
            <div>
              <dt className="indexing-label">Last ready snapshot</dt>
              <dd>{preview ? "Sample workspace available" : published ? published.slice(0, 7) : "No published snapshot yet"}</dd>
            </div>
          </dl>
          {job?.counts && (
            <div className="indexing-results">
              <p>{job.counts.indexedFiles} of {job.counts.trackedFiles} tracked entries indexed as text</p>
              <p>{job.counts.parsedFiles} files structurally analyzed · {job.counts.symbols} symbols</p>
              <p>{job.counts.imports} resolved imports</p>
              {job.counts.languages.length > 0 && <p>Detected languages and formats: {job.counts.languages.join(", ")}</p>}
              {job.counts.indexedFiles > 0 && job.counts.parsedFiles === 0 && <p>This snapshot has text-level coverage.</p>}
            </div>
          )}
          {job?.failure && <p role="alert">{job.failure}</p>}
          {live?.error && (
            <>
              <p role="alert">{live.error}</p>
              <button className="button indexing-action" type="button" onClick={live.refresh}>Refresh status</button>
            </>
          )}
          {canStart && !live?.error && (
            <button className="button indexing-action" type="button" disabled={live?.starting}
              onClick={() => void live?.start()}>
              {live?.starting ? "Starting…" : job?.state === "failed" ? "Retry this branch" : "Index this branch"}
            </button>
          )}
          {job?.state === "reauthorize" && (
            <a className="button indexing-action" href="/connect-repository">Reconnect GitHub</a>
          )}
          {preview && <a className="button indexing-action" href="/#dependency-heading">Explore sample dependencies</a>}
        </aside>
      </div>
    </IndexingLayout>
  );
}

function LiveIndexing({ snapshot, repositories, refreshConnections }: {
  snapshot: ConnectedRepository;
  repositories: ConnectedRepository[];
  refreshConnections: () => void;
}) {
  const live = useIndexingJob(snapshot.repositoryId, snapshot.branch);
  const { refresh } = live;
  const onBatchComplete = useCallback(() => {
    refresh();
    refreshConnections();
  }, [refresh, refreshConnections]);
  return <IndexingRun snapshot={snapshot} live={live} repositories={repositories} onBatchComplete={onBatchComplete} />;
}

function ConnectedIndexing({ repositoryId, branch }: { repositoryId: string; branch: string }) {
  const { connections, retry, refresh } = useRepositoryConnections();

  if (connections.kind === "ready") {
    const snapshot = connections.repositories.find((repository) =>
      repository.repositoryId === repositoryId && repository.branch === branch);
    if (snapshot) return <LiveIndexing snapshot={snapshot} repositories={connections.repositories} refreshConnections={refresh} />;
  }

  return (
    <IndexingLayout navigation={<RepositorySidebar active="indexing" repositories={[]} />}>
      <section className="indexing-card indexing-feedback" aria-label="Repository status">
        {connections.kind === "loading" ? <LoadingStatus>Loading snapshot…</LoadingStatus> :
          connections.kind === "error" ? (
            <>
              <p role="alert">Could not load the saved snapshot.</p>
              <button className="button indexing-action" type="button" onClick={retry}>Try again</button>
            </>
          ) : (
            <>
              <p>This repository and branch aren’t connected to your workspace.</p>
              <a className="button indexing-action" href="/workspace#repositories">Back to repositories</a>
            </>
          )}
      </section>
    </IndexingLayout>
  );
}

export function IndexingPage() {
  const params = new URLSearchParams(window.location.search);
  const repositoryId = params.get("repository");
  const branch = params.get("branch");

  if (params.get("preview") === "1") return <IndexingRun snapshot={sample} preview />;
  if (repositoryId && branch) return <ConnectedIndexing repositoryId={repositoryId} branch={branch} />;
  return (
    <IndexingLayout description="Choose a connected repository to see its indexing details.">
      <section className="indexing-card indexing-feedback" aria-label="Choose a repository">
        <a className="button indexing-action" href="/workspace#repositories">View repositories</a>
        <a className="indexing-back" href="/indexing?preview=1">Preview indexing</a>
      </section>
    </IndexingLayout>
  );
}
