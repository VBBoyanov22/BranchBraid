import { githubSourceUrls, sourceEvidenceHref } from "./source-location";
import { useState, type FormEvent } from "react";
import { LoadingStatus } from "./LoadingStatus";
import { RepositorySidebar } from "./RepositorySidebar";
import { WorkspacePage } from "./WorkspacePage";
import { useMapData } from "./RepositoryMap";
import { indexingHref, repositoryMapHref, useRepositoryConnections, type ConnectedRepository } from "./repository-connections";
import "./code-search.css";

const pageSize = 20;
const scopes = {
  ALL: "All matches",
  FILES: "File paths",
  DEFINITIONS: "Definitions",
  IMPORTS: "Imports",
  SOURCE: "Public source excerpts",
} as const;
type Scope = keyof typeof scopes;
type SearchMatch = {
  kind: "file" | "definition" | "import" | "unresolved" | "source";
  label: string;
  line: number;
  endLine: number;
  detail: string | null;
};
type SearchFile = { path: string; language: string; matches: SearchMatch[]; matchCount: number };
type Results = { files: SearchFile[]; total: number; languages: string[]; sourceCoverageComplete: boolean };

function SearchError({ status, repository, retry }: { status: number; repository: ConnectedRepository; retry: () => void }) {
  if (status === 401) return <p role="alert">Your session expired. <a href="/login">Log in again</a>.</p>;
  if (status === 403 || status === 412) return <p role="alert">Repository access could not be verified. <a href="/connect-repository">Check GitHub access</a>.</p>;
  if (status === 404 || status === 409) return <p role="alert">
    {status === 404 ? "This snapshot has no ready index." : "The branch’s pinned commit changed."}{" "}
    <a href={indexingHref(repository.repositoryId, repository.branch)}>View indexing</a>.
  </p>;
  return <p role="alert">Could not load indexed results. <button type="button" className="repository-text-action" onClick={retry}>Try again</button></p>;
}

function FileResult({ repository, file }: { repository: ConnectedRepository; file: SearchFile }) {
  const { repositoryId, branch, fullName } = repository;
  const commit = repository.activeCommit ?? repository.commit;
  const impact = repositoryMapHref(repositoryId, branch, commit, file.path);
  const github = githubSourceUrls(fullName, { commit, file: file.path, start: 1, end: 1 }).blob;
  return (
    <li className="code-search-file">
      <div className="code-search-file-header">
        <h3><a href={github} target="_blank" rel="noreferrer"><code>{file.path}</code></a></h3>
        <span>{file.language}</span>
        <a href={impact} aria-label={`Check change impact for ${file.path}`}>Check change impact</a>
      </div>
      <ul className="code-search-matches">
        {file.matches.map((match, index) => (
          <li key={index}>
            {match.kind === "file" ? <span>File path matches</span> : <>
              <span>{match.kind === "definition" ? (match.detail || "Definition")
                : match.kind === "source" ? "Source text" : match.kind === "unresolved" ? "Unresolved import" : "Import"}</span>
              <a href={sourceEvidenceHref(repositoryId, branch, commit, file.path,
                { start_line: match.line, end_line: match.endLine },
                match.kind === "definition" || match.kind === "source" ? match.kind : "import")}>
                <code>{match.label}</code><span> Line {match.line}</span>
              </a>
              {match.kind === "import" && match.detail && <code className="code-search-target">{match.detail}</code>}
            </>}
          </li>
        ))}
      </ul>
      {file.matchCount > file.matches.length && <p className="code-search-more">
        Showing {file.matches.length} of {file.matchCount} matches in this file. Narrow your query to find a specific match.
      </p>}
    </li>
  );
}

function SearchSnapshot({ repository }: { repository: ConnectedRepository }) {
  const [query, setQuery] = useState(() => new URLSearchParams(window.location.search).get("q")?.trim().slice(0, 200) ?? "");
  const [input, setInput] = useState(query);
  const [scope, setScope] = useState<Scope>("ALL");
  const [language, setLanguage] = useState("");
  const [offset, setOffset] = useState(0);
  const { repositoryId, branch } = repository;
  const commit = repository.activeCommit ?? repository.commit;
  const path = `/v1/github/repositories/${encodeURIComponent(repositoryId)}/code-search`;
  const params = new URLSearchParams({ branch, commit });
  const facets = useMapData<Results>(`${path}?${params}`);
  const results = useMapData<Results>(query
    ? `${path}?${params}&${new URLSearchParams({ query, scope, language, offset: String(offset) })}` : null);
  const data = results.current?.data;
  const languages = facets.current?.data?.languages ?? data?.languages ?? [];
  const next = !!data && offset + data.files.length < data.total;
  const filterActive = scope !== "ALL" || !!language;

  function runSearch(search: string) {
    setOffset(0);
    setQuery(search);
    const url = new URL(window.location.href);
    if (search) url.searchParams.set("q", search);
    else url.searchParams.delete("q");
    window.history.replaceState(window.history.state, "", url);
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    runSearch(input.trim());
  }

  function clearFilters() {
    setLanguage("");
    setScope("ALL");
    setOffset(0);
  }

  return (
    <>
      <div className="page-heading">
        <p className="workspace-kicker">{repository.fullName} / {branch} / <code title={commit}>{commit.slice(0, 7)}</code></p>
        <h1>Code search</h1>
        <p className="workspace-intro">Find a definition, file, or import and jump to where it appears in this commit.</p>
      </div>
      <form className="code-search-form" onSubmit={submit} role="search" aria-label="Repository code">
        <label htmlFor="code-search-query">Search this branch</label>
        <div>
          <input id="code-search-query" type="search" maxLength={200} value={input}
            placeholder="e.g. validate session, session.ts, or react"
            aria-describedby="code-search-help" onChange={(event) => setInput(event.currentTarget.value)} />
          <button className="button" type="submit" disabled={!input.trim()}>Search</button>
          {(input || query) && <button className="button repository-secondary" type="button" onClick={() => {
            setInput("");
            runSearch("");
            document.getElementById("code-search-query")?.focus();
          }}>Clear</button>}
        </div>
        <div className="code-search-filters">
          <label>Match type
            <select value={scope} onChange={(event) => { setScope(event.currentTarget.value as Scope); setOffset(0); }}>
              {Object.entries(scopes).map(([value, name]) => <option key={value} value={value}>{name}</option>)}
            </select>
          </label>
          {languages.length > 1 && <label>Language
            <select value={language} onChange={(event) => { setLanguage(event.currentTarget.value); setOffset(0); }}>
              <option value="">All languages</option>
              {languages.map((value) => <option key={value} value={value}>{value}</option>)}
            </select>
          </label>}
        </div>
        <p id="code-search-help">Try <code>validate session</code> for <code>validateSession</code>, or choose Imports and search for a module to find where it’s imported.</p>
      </form>

      {query && <section className="code-search-card" aria-labelledby="code-search-results">
        <h2 id="code-search-results">Search results</h2>
        {!results.current && <LoadingStatus>Searching the index…</LoadingStatus>}
        {results.current?.error !== undefined && <SearchError status={results.current.error} repository={repository} retry={results.retry} />}
        {data && (scope === "ALL" || scope === "SOURCE") && !data.sourceCoverageComplete &&
          <p>Source text coverage is limited to the public excerpts stored for this commit.</p>}
        {data?.total === 0 && <p role="status">No indexed matches for “{query}”.{" "}
          {filterActive ? <button className="repository-text-action" type="button" onClick={clearFilters}>Clear filters</button>
            : "Try a shorter name or search for the module it imports."}
        </p>}
        {!!data?.files.length && <>
          <p role="status">{data.total === 1 ? "1 file" : `${data.total} files`} for “{query}”. Best matches first.</p>
          <ul className="code-search-results">
            {data.files.map((file) => <FileResult key={file.path} repository={repository} file={file} />)}
          </ul>
        </>}
        {(offset > 0 || next) && <div className="code-search-pagination">
          <button className="button repository-secondary" type="button" disabled={offset === 0}
            onClick={() => setOffset(offset - pageSize)}>Previous</button>
          {data && <span>Page {offset / pageSize + 1} of {Math.max(1, Math.ceil(data.total / pageSize))}</span>}
          <button className="button repository-secondary" type="button" disabled={!next}
            onClick={() => setOffset(offset + pageSize)}>Next</button>
        </div>}
      </section>}
    </>
  );
}

export function CodeSearch() {
  const params = new URLSearchParams(window.location.search);
  const id = params.get("repository");
  const branch = params.get("branch");
  const { connections, retry } = useRepositoryConnections();
  const repositories = connections.kind === "ready" ? connections.repositories : [];
  const repository = repositories.find((item) => item.repositoryId === id && item.branch === branch);
  return (
    <WorkspacePage page="search" navigation={
      <RepositorySidebar active="search" repository={repository} repositories={repositories} />
    }>
      {() => <div className="code-search">
        {repository ? <SearchSnapshot key={`${repository.repositoryId}:${repository.branch}:${repository.commit}`} repository={repository} /> : <>
          <h1>Code search</h1>
          {connections.kind === "loading" ? <LoadingStatus>Loading repositories…</LoadingStatus> :
            connections.kind === "error" ? <p role="alert">Could not load repositories.{" "}
              <button type="button" className="repository-text-action" onClick={retry}>Try again</button>
            </p> : <p>Choose a branch from <a href="/workspace#repositories">your repositories</a> to search it.</p>}
        </>}
      </div>}
    </WorkspacePage>
  );
}
