import { RepositoryImpact, type ImpactReport } from "./RepositoryImpact";
import { sourceEvidenceHref } from "./source-location";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { ImportGraph, type ImportEdge } from "./ImportGraph";
import { RepositorySidebar } from "./RepositorySidebar";
import { WorkspacePage } from "./WorkspacePage";
import { LoadingStatus } from "./LoadingStatus";
import { indexingHref, repositoryMapHref, useRepositoryConnections } from "./repository-connections";
import "./repository-map.css";

const filesPerPage = 40;
type Span = { start_line: number; end_line: number };
export type FileSummary = { path: string; language: string; symbolCount: number };
type Edge = ImportEdge;
export type FileDetail = {
  file: {
    path: string;
    language: string;
    parseStatus: string;
    symbols: { qualified_name: string; kind: string; span: Span }[];
  } | null;
  incoming: Edge[];
  outgoing: Edge[];
};

export function useMapData<T>(url: string | null) {
  const [attempt, setAttempt] = useState(0);
  const [response, setResponse] = useState<{ url: string; attempt: number; data?: T; error?: number }>();
  useEffect(() => {
    if (!url) return;
    const controller = new AbortController();
    async function read() {
      try {
        const result = await fetch(url!, { signal: controller.signal, cache: "no-store" });
        if (controller.signal.aborted) return;
        if (!result.ok) {
          setResponse({ url: url!, attempt, error: result.status });
          return;
        }
        const data = await result.json() as T;
        if (!controller.signal.aborted) setResponse({ url: url!, attempt, data });
      } catch {
        if (!controller.signal.aborted) setResponse({ url: url!, attempt, error: 0 });
      }
    }
    void read();
    return () => controller.abort();
  }, [url, attempt]);
  return { current: response?.url === url && response.attempt === attempt ? response : undefined,
    retry: () => setAttempt((value) => value + 1) };
}

function MapError({ status, href, retry }: { status: number; href: string; retry: () => void }) {
  if (status === 412) return <p role="alert">GitHub authorization has expired. <a href="/connect-repository">Reconnect GitHub</a>.</p>;
  if (status === 404 || status === 409) {
    return <p role="alert">
      {status === 404 ? "There’s no ready map for this snapshot." : "The branch has moved to another commit."}{" "}
      <a href={href}>Open the branch’s indexing page</a>.
    </p>;
  }
  if (status === 403) return <p role="alert">Access to this repository could not be verified.</p>;
  if (status === 401) return <p role="alert">Your session has expired. <a href="/login">Log in again</a>.</p>;
  return <p role="alert">Could not load the repository map. <button type="button" onClick={retry}>Try again</button></p>;
}

function Dependencies({ title, edges, other, select, evidence }: {
  title: string;
  edges: Edge[];
  other: (edge: Edge) => string;
  select: (file: string) => void;
  evidence: (path: string, span?: Span) => string;
}) {
  return (
    <section className="map-direction">
      <h3>{title}</h3>
      {edges.length === 0 && <p>No resolved imports in this direction.</p>}
      <ul className="map-results">
        {edges.slice(0, 40).map((edge, index) => (
          <li key={index}>
            <button type="button" onClick={() => select(other(edge))}>{other(edge)}</button>
            <code>{edge.import}</code>
            <a href={evidence(edge.source, edge.span)} target="_blank" rel="noreferrer">
              {edge.source}:{edge.span.start_line} ↗
            </a>
          </li>
        ))}
      </ul>
      {edges.length > 40 && <p>Showing the first 40 links.</p>}
    </section>
  );
}

function Explorer({ repositoryId, fullName, branch, commit, graph, selected, setSelected }: {
  repositoryId: string; fullName: string; branch: string; commit: string; graph: boolean;
  selected?: string;
  setSelected: (file: string | undefined) => void;
}) {
  const picker = useRef<HTMLDetailsElement>(null);
  const searchInput = useRef<HTMLInputElement>(null);
  const selectedFile = useRef<HTMLElement>(null);
  const impactRegion = useRef<HTMLDivElement>(null);

  function inspectImpact(file: string | undefined) {
    setSelected(file);
    impactRegion.current?.focus();
  }

  function browseFiles() {
    if (picker.current) picker.current.open = true;
    searchInput.current?.focus();
  }

  function exploreFile(file: string) {
    setSelected(file);
    selectedFile.current?.focus();
  }
  const [input, setInput] = useState("");
  const [query, setQuery] = useState("");
  const [offset, setOffset] = useState(0);
  const path = `/v1/github/repositories/${encodeURIComponent(repositoryId)}/map`;
  const parameters = new URLSearchParams({ branch, commit });
  const href = indexingHref(repositoryId, branch);
  const files = useMapData<{ files: FileSummary[] }>(
    `${path}?${parameters}&${new URLSearchParams({ query, offset: String(offset) })}`);
  const choices = files.current?.data?.files;
  const firstSource = !query && offset === 0 ? choices?.find((file) => file.symbolCount > 0) : undefined;
  const requestedImpactFile = selected ?? ((query || offset > 0) ? choices?.[0]?.path : undefined);
  const impact = useMapData<ImpactReport>(graph ? null :
    `${path}/impact?${parameters}${requestedImpactFile ? "&" + new URLSearchParams({ file: requestedImpactFile }) : ""}`);
  const active = graph
    ? selected ?? firstSource?.path ?? choices?.[0]?.path
    : requestedImpactFile ?? impact.current?.data?.file ?? (impact.current ? choices?.[0]?.path : undefined);
  const detail = useMapData<FileDetail>(active ? `${path}?${parameters}&${new URLSearchParams({ file: active })}` : null);

  function search(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setOffset(0);
    setQuery(input.trim());
    setSelected(undefined);
  }
  function evidence(file: string, span?: Span) {
    const encodePath = (value: string) => value.split("/").map(encodeURIComponent).join("/");
    const lines = span ? `#L${span.start_line}${span.end_line > span.start_line ? `-L${span.end_line}` : ""}` : "";
    return `https://github.com/${encodePath(fullName)}/blob/${commit}/${encodePath(file)}${lines}`;
  }
  const picked = detail.current?.data;
  const filePicker = (
    <>
        <form className="map-search" onSubmit={search}>
          <label htmlFor="map-query">Find a file or symbol</label>
          <div>
            <input ref={searchInput} id="map-query" type="search" value={input} maxLength={200} onChange={(event) => setInput(event.target.value)} />
            <button type="submit" className="button">Search</button>
          </div>
        </form>
        {!files.current && <LoadingStatus>Loading files…</LoadingStatus>}
        {files.current?.error !== undefined && <MapError status={files.current.error} href={href} retry={files.retry} />}
        {choices?.length === 0 && <p>{query ? "No files or symbols match your search." : "This snapshot has no indexed files."}</p>}
        {!!choices?.length && (
          <ul className="map-results map-files">
            {choices.slice(0, filesPerPage).map((file) => (
              <li key={file.path}>
                <button type="button" aria-pressed={file.path === active} onClick={() => graph ? exploreFile(file.path) : inspectImpact(file.path)}>
                  <code>{file.path}</code>
                  <span>{file.language} · {file.symbolCount} {file.symbolCount === 1 ? "symbol" : "symbols"}</span>
                </button>
              </li>
            ))}
          </ul>
        )}
        {(offset > 0 || (choices?.length ?? 0) > filesPerPage) && (
          <div className="map-pagination">
            <button type="button" disabled={offset === 0} onClick={() => {
              setSelected(undefined);
              setOffset(offset - filesPerPage);
            }}>Previous files</button>
            <button type="button" disabled={(choices?.length ?? 0) <= filesPerPage} onClick={() => {
              setSelected(undefined);
              setOffset(offset + filesPerPage);
            }}>Next files</button>
          </div>
        )}
    </>
  );
  return (
    <>
    {!graph && <div ref={impactRegion} tabIndex={-1} aria-label="Change impact">
      {impact.current?.data ? (
        <RepositoryImpact key={impact.current.data.file} report={impact.current.data}
          select={inspectImpact} evidence={(step) => sourceEvidenceHref(repositoryId, branch, commit,
            step.source, { start_line: step.line, end_line: step.line }, "import")} />
      ) : impact.current?.error !== undefined ? (
        <MapError status={impact.current.error} href={href} retry={impact.retry} />
      ) : <LoadingStatus>Tracing import paths…</LoadingStatus>}
    </div>}
    <div className="map-layout">
      {graph ? (
        <details ref={picker} className="indexing-card graph-file-picker">
          <summary>Find a file or symbol</summary>
          {filePicker}
        </details>
      ) : (
        <aside className="indexing-card">
          <h2>Files and symbols</h2>
          {filePicker}
        </aside>
      )}


      {active && <section ref={selectedFile} tabIndex={graph ? -1 : undefined} className="indexing-card map-detail" aria-label={`Selected file: ${active}`}>
        {!detail.current && <LoadingStatus>Loading dependencies…</LoadingStatus>}
        {detail.current?.error !== undefined && <MapError status={detail.current.error} href={href} retry={detail.retry} />}
        {picked && !picked.file && <p>The selected file is outside this snapshot.</p>}
        {picked?.file && (
          <>
            <h2>{picked.file.path}</h2>
            <p>{picked.file.language} · <a href={evidence(picked.file.path)} target="_blank" rel="noreferrer">View file on GitHub ↗</a></p>
            {graph ? (
              <ImportGraph key={picked.file.path} file={picked.file.path} incoming={picked.incoming}
                outgoing={picked.outgoing} symbolCount={picked.file.symbols.length} parseStatus={picked.file.parseStatus}
                evidence={(file, span) => span ? sourceEvidenceHref(repositoryId, branch, commit, file, span, "import") : evidence(file)} openFile={exploreFile} browseFiles={browseFiles} />
            ) : (
            <>
            <a className="repository-text-action" href={repositoryMapHref(repositoryId, branch, commit, active, "graph")}>Open Graph Explorer</a>
            <div className="map-directions">
              <Dependencies title="Imported by" edges={picked.incoming} other={(edge) => edge.source} select={setSelected} evidence={evidence} />
              <Dependencies title="Imports" edges={picked.outgoing} other={(edge) => edge.target} select={setSelected} evidence={evidence} />
            </div>
            </>
            )}
            <section className="map-symbols" id={graph ? "graph-symbols" : undefined}>
              <h3>Symbols</h3>
              {picked.file.symbols.length === 0 && <p>No symbols were recorded for this file.</p>}
              <ul className="map-results">
                {picked.file.symbols.slice(0, 80).map((symbol, index) => (
                  <li key={index}>
                    <a href={sourceEvidenceHref(repositoryId, branch, commit, active, symbol.span, "definition")}>{symbol.qualified_name}</a>
                    <span>{symbol.kind} · line {symbol.span.start_line}</span>
                  </li>
                ))}
              </ul>
              {picked.file.symbols.length > 80 && <p>Showing the first 80 symbols.</p>}
            </section>
          </>
        )}
      </section>}
    </div>
    </>
  );
}

function ConnectedMap({ repositoryId, branch, commit, graph }: {
  repositoryId: string; branch: string; commit: string; graph: boolean;
}) {
  const { connections, retry } = useRepositoryConnections();
  const [selected, setSelected] = useState(() => new URLSearchParams(window.location.search).get("file") ?? undefined);
  const repositories = connections.kind === "ready" ? connections.repositories : [];
  const repository = repositories.find((repo) => repo.repositoryId === repositoryId && repo.branch === branch);
  const snapshot = /^[a-f0-9]{40}$/.test(commit) ? repository : undefined;
  const href = indexingHref(repositoryId, branch);
  const page = graph ? "graph" : "map";

  return (
    <WorkspacePage page={page} navigation={
      <RepositorySidebar active={page} repository={repository} repositories={repositories}
        file={snapshot ? selected : undefined} />
    }>
      {() => <div className={graph ? "graph-explorer map-content" : "map-content"}>
        <div className="page-heading">
          {snapshot && <p className="workspace-kicker">{snapshot.fullName} / {branch} / <code title={commit}>{commit.slice(0, 7)}</code></p>}
          <h1>{graph ? "Graph Explorer" : "Repository map"}</h1>
          <p className="workspace-intro">{graph
            ? "Trace direct imports between files and open the source line behind each connection."
            : "See which files rely on the code you’re about to change and follow the imports that connect them."}</p>
        </div>
        {connections.kind === "loading" && <LoadingStatus>Loading snapshot…</LoadingStatus>}
        {connections.kind === "error" && <MapError status={0} href={href} retry={retry} />}
        {connections.kind === "ready" && !snapshot && <MapError status={repository ? 409 : 404} href={href} retry={retry} />}
        {snapshot && <>
          <Explorer repositoryId={repositoryId} fullName={snapshot.fullName} branch={branch} commit={commit}
            graph={graph} selected={selected} setSelected={setSelected} />
        </>}
      </div>}
    </WorkspacePage>
  );
}

export function RepositoryMap() {
  const params = new URLSearchParams(window.location.search);
  const repositoryId = params.get("repository");
  const branch = params.get("branch");
  const commit = params.get("commit");
  if (repositoryId && branch && commit) return <ConnectedMap repositoryId={repositoryId} branch={branch} commit={commit} graph={params.get("view") === "graph"} />;
  return (
    <WorkspacePage page="map">
      {() => <div className="map-content">
        <h1>Repository map</h1>
        <p>Open a ready snapshot from your <a href="/workspace#repositories">repositories</a>.</p>
      </div>}
    </WorkspacePage>
  );
}
