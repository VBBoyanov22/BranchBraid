import { useEffect, useState } from "react";
import { LoadingStatus } from "./LoadingStatus";
import { RepositorySidebar } from "./RepositorySidebar";
import { WorkspacePage } from "./WorkspacePage";
import { changeReviewHref, repositoryMapHref, useRepositoryConnections, type ConnectedRepository } from "./repository-connections";
import { githubSourceUrls, sourceLocation } from "./source-location";
import "./source-evidence.css";

type Location = NonNullable<ReturnType<typeof sourceLocation>>;
type Snapshot = { status: "loading" | "error" | "missing" | "unsupported" }
  | { status: "ready"; lines: string[] };

const maximumBytes = 1024 * 1024;
const maximumLines = 120;

async function readSnapshot(url: string, signal: AbortSignal): Promise<Snapshot> {
  const response = await fetch(url, { signal, credentials: "omit", referrerPolicy: "no-referrer" });
  if (response.status === 404) return { status: "missing" };
  if (!response.ok || !response.body) return { status: "error" };
  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let bytes = 0;
  let source = "";
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      bytes += value.byteLength;
      if (bytes > maximumBytes) return { status: "unsupported" };
      try {
        source += decoder.decode(value, { stream: true });
      } catch {
        return { status: "unsupported" };
      }
    }
    try {
      source += decoder.decode();
    } catch {
      return { status: "unsupported" };
    }
  } finally {
    await reader.cancel();
  }
  if (source.includes("\0")) return { status: "unsupported" };
  const lines = source.split(/\r\n|\n|\r/);
  if (lines.at(-1) === "") lines.pop();
  return { status: "ready", lines };
}

function SourceExcerpt({ raw, start, end }: { raw: string; start: number; end: number }) {
  const [attempt, setAttempt] = useState(0);
  const [snapshot, setSnapshot] = useState<Snapshot>({ status: "loading" });

  useEffect(() => {
    const controller = new AbortController();
    readSnapshot(raw, controller.signal).then((value) => {
      if (!controller.signal.aborted) setSnapshot(value);
    }).catch(() => {
      if (!controller.signal.aborted) setSnapshot({ status: "error" });
    });
    return () => controller.abort();
  }, [raw, attempt]);

  if (snapshot.status === "loading") return <LoadingStatus>Loading the pinned file from GitHub…</LoadingStatus>;
  if (snapshot.status === "missing") return <p role="status">GitHub could not find this file at the selected commit.</p>;
  if (snapshot.status === "unsupported") return <p role="status">This preview supports UTF-8 text files up to 1 MiB. Open GitHub to inspect the file.</p>;
  if (snapshot.status !== "ready") return <p role="alert">Could not load the source from GitHub. <button className="repository-text-action"
    onClick={() => { setSnapshot({ status: "loading" }); setAttempt(attempt + 1); }} type="button">Try again</button></p>;

  const { lines } = snapshot;
  if (lines.length < start) return <p role="status">The selected lines are outside the file at this commit.</p>;
  const first = Math.max(1, start - 3);
  const last = Math.min(lines.length, end + 3, first + maximumLines - 1);

  return <>
    <pre className="source-code" tabIndex={0} aria-label={`Source lines ${first} through ${last}. Evidence starts at line ${start}.`}>
      <code>{lines.slice(first - 1, last).map((text, index) => {
        const number = first + index;
        return <span className="source-line" data-evidence={number >= start && number <= end} key={number}>
          <span className="source-line-number" aria-hidden="true">{number}</span><span>{text}{"\n"}</span>
        </span>;
      })}</code>
    </pre>
    {last < end && <p className="source-note">Open GitHub to see the rest of the selected range.</p>}
  </>;
}

function EvidenceCard({ repository, location, kind }: { repository: ConnectedRepository; location: Location; kind: string | null }) {
  const urls = githubSourceUrls(repository.fullName, location);
  const { commit, file, start, end } = location;
  const graph = repositoryMapHref(repository.repositoryId, repository.branch, commit, file, "graph");
  return <>
    <section className="source-card" aria-labelledby="source-file-title">
      <p className="workspace-kicker">{repository.fullName} / {repository.branch} / <code title={commit}>{commit.slice(0, 7)}</code></p>
      <h2 id="source-file-title"><code>{file}</code></h2>
      <div className="source-toolbar">
        <span className="source-tag">{kind === "import" ? "Direct import" : kind === "definition" ? "Definition" : "Source range"}</span>
        <span>{start === end ? `Line ${start}` : `Lines ${start}–${end}`}</span>
        <a href={urls.blob} target="_blank" rel="noreferrer">Open pinned lines on GitHub ↗</a>
      </div>
      {repository.privateRepository ? <p className="source-note">Open the pinned lines on GitHub to view this private file with your GitHub account.</p>
        : <SourceExcerpt key={urls.blob} raw={urls.raw} start={start} end={end} />}
    </section>
    <div className="source-actions">
      <a className="button repository-secondary" href={graph}>Back to graph</a>
      <a className="button" href={changeReviewHref(repository.repositoryId, repository.branch)}>Review affected files</a>
    </div>
  </>;
}

export function SourceEvidence() {
  const params = new URLSearchParams(window.location.search);
  const location = sourceLocation(params);
  const { connections, retry } = useRepositoryConnections();
  const repositories = connections.kind === "ready" ? connections.repositories : [];
  const repository = repositories.find((item) => item.repositoryId === params.get("repository") && item.branch === params.get("branch"));
  return <WorkspacePage page="source" navigation={<RepositorySidebar active="search" repository={repository} repositories={repositories} />}>
    {() => <div className="source-evidence">
      <div className="source-heading page-heading">
        {repository && <p className="workspace-kicker">{repository.fullName} / {repository.branch}</p>}
        <h1>Source evidence</h1>
        <p className="workspace-intro">Inspect the exact lines supporting the selected relationship.</p>
      </div>
      {connections.kind === "loading" ? <LoadingStatus>Loading repository connection…</LoadingStatus>
        : connections.kind === "error" ? <p role="alert">Could not load repositories. <button type="button" className="repository-text-action" onClick={retry}>Try again</button></p>
        : repository && location ? <EvidenceCard repository={repository} location={location} kind={params.get("kind")} />
        : <p>Open a source line from Code Search, Graph Explorer, Change Review, or Cross-repository Impact in <a className="repository-text-action" href="/workspace#repositories">a connected repository</a>.</p>}
    </div>}
  </WorkspacePage>;
}
