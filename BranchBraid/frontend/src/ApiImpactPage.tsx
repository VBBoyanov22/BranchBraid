import { useState, type FormEvent } from "react";
import { RepositoryInsight, InsightError } from "./RepositoryInsight";
import { useMapData } from "./RepositoryMap";
import { LoadingStatus } from "./LoadingStatus";
import { indexingHref, type ConnectedRepository } from "./repository-connections";
import { githubSourceUrls, sourceEvidenceHref } from "./source-location";

type Report = {
  removedFields: string[];
  addedFields: string[];
  evidence: { path: string; requestLine: number; fieldLine: number; field: string }[];
  scannedFiles: number;
  incompleteSource: boolean;
  truncated: boolean;
};
type Comparison = { url: string; client: ConnectedRepository; before: ConnectedRepository; contract: string };

function branchKey(repo: ConnectedRepository) {
  return JSON.stringify([repo.repositoryId, repo.branch]);
}

function SnapshotOption({ repository }: { repository: ConnectedRepository }) {
  return <option value={branchKey(repository)}>
    {repository.fullName} / {repository.branch} ({repository.activeCommit?.slice(0, 7)})
  </option>;
}

function ContractLink({ repository, path, label }: { repository: ConnectedRepository; path: string; label: string }) {
  const blob = githubSourceUrls(repository.fullName, {
    commit: repository.activeCommit ?? repository.commit, file: path, start: 1, end: 1,
  }).blob.split("#")[0];
  return <a href={blob} target="_blank" rel="noreferrer">{label}</a>;
}

function ImpactResults({ report, comparison, provider }: { report: Report; comparison: Comparison; provider: ConnectedRepository }) {
  const { client, before, contract } = comparison;
  const commit = client.activeCommit ?? client.commit;
  const findings = report.evidence.length;
  return <section className="insight-result api-impact-result" aria-label="Comparison results" aria-live="polite">
    <h2>Contract changes</h2>
    <div className="api-contract-diff">
      <section>
        <div className="api-diff-heading">
          <h3>Removed fields</h3>
          <ContractLink repository={before} path={contract} label="Open baseline contract" />
        </div>
        <p>{report.removedFields.length ? report.removedFields.map((field) =>
          <code key={field} data-change="removed">− {field}</code>) : "None"}</p>
      </section>
      <section>
        <div className="api-diff-heading">
          <h3>Added fields</h3>
          <ContractLink repository={provider} path={contract} label="Open proposed contract" />
        </div>
        <p>{report.addedFields.length ? report.addedFields.map((field) =>
          <code key={field} data-change="added">+ {field}</code>) : "None"}</p>
      </section>
    </div>
    <div className="api-findings-heading">
      <h2>Client lines to review</h2>
      <span>{report.truncated ? "40+" : findings} {findings === 1 ? "match" : "matches"}</span>
    </div>
    <p>Scanned {report.scannedFiles} JavaScript or TypeScript {report.scannedFiles === 1 ? "file" : "files"} in {client.fullName}.
      {report.incompleteSource && " Source coverage was partial."}</p>
    {findings === 0 ? <p className="api-impact-empty">No supported reads of removed fields were found in the indexed excerpts.</p> :
      <ul className="insight-evidence api-impact-evidence">{report.evidence.map((item) => {
        const evidence = (line: number) => sourceEvidenceHref(client.repositoryId, client.branch, commit,
          item.path, { start_line: line, end_line: line }, "source");
        return <li key={JSON.stringify([item.path, item.fieldLine, item.field])}>
          <div>
            <a href={evidence(item.fieldLine)}><code>{item.path}:{item.fieldLine}</code></a>
            <span>Reads removed field <code>{item.field}</code></span>
          </div>
          <a href={evidence(item.requestLine)}>Show request</a>
        </li>;
      })}</ul>}
    {report.truncated && <p>Showing the first 40 field reads.</p>}
  </section>;
}

function Compare({ provider, repositories }: { provider: ConnectedRepository; repositories: ConnectedRepository[] }) {
  const [beforeKey, setBeforeKey] = useState("");
  const [clientKey, setClientKey] = useState("");
  const [contract, setContract] = useState("openapi.json");
  const [route, setRoute] = useState("");
  const [comparison, setComparison] = useState<Comparison>();
  const result = useMapData<Report>(comparison?.url ?? null);

  const baseline = repositories.filter((repo) => repo.repositoryId === provider.repositoryId &&
    repo.activeCommit && repo.activeCommit !== provider.activeCommit && !repo.privateRepository);
  const clients = repositories.filter((repo) => repo.repositoryId !== provider.repositoryId &&
    repo.activeCommit && !repo.privateRepository);
  const before = baseline.find((item) => branchKey(item) === beforeKey);
  const client = clients.find((item) => branchKey(item) === clientKey);

  function compare(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!before?.activeCommit || !client?.activeCommit || !provider.activeCommit) return;
    const params = new URLSearchParams({
      provider: provider.repositoryId, beforeBranch: before.branch, beforeCommit: before.activeCommit,
      afterBranch: provider.branch, afterCommit: provider.activeCommit,
      client: client.repositoryId, clientBranch: client.branch, clientCommit: client.activeCommit,
      contract: contract.trim(), route: route.trim(),
    });
    const url = `/v1/github/api-impact?${params}`;
    if (comparison?.url === url) result.retry();
    else setComparison({ url, client, before, contract: contract.trim() });
  }

  if (provider.privateRepository || !provider.activeCommit) {
    return <p>Open this page from a public provider branch with a published index.{" "}
      <a href={indexingHref(provider.repositoryId, provider.branch)}>View indexing</a></p>;
  }
  return <section className="insight-card">
    <h2>Compare an API response</h2>
    <p>Proposed version <strong>{provider.branch}</strong> at <code>{provider.activeCommit.slice(0, 7)}</code>.
      Choose an older provider branch and an indexed client repository.</p>
    {!baseline.length && <p>Connect and index a second branch of this provider at the baseline commit.</p>}
    {!clients.length && <p>Connect and index the public client repository.</p>}
    <form className="insight-form api-impact-form" onSubmit={compare} onChange={() => setComparison(undefined)}>
      <label>Baseline provider branch
        <select required value={beforeKey} onChange={(event) => setBeforeKey(event.currentTarget.value)}>
          <option value="">Choose a branch</option>
          {baseline.map((item) => <SnapshotOption key={branchKey(item)} repository={item} />)}
        </select>
      </label>
      <label>Client repository and branch
        <select required value={clientKey} onChange={(event) => setClientKey(event.currentTarget.value)}>
          <option value="">Choose a client</option>
          {clients.map((item) => <SnapshotOption key={branchKey(item)} repository={item} />)}
        </select>
      </label>
      <label>OpenAPI JSON file
        <input required value={contract} maxLength={4096} onChange={(event) => setContract(event.currentTarget.value)} />
      </label>
      <label>GET endpoint path
        <input required value={route} maxLength={200} placeholder="/api/session" onChange={(event) => setRoute(event.currentTarget.value)} />
      </label>
      <button className="button" disabled={!before || !client || !contract.trim() || !route.trim()}>Compare snapshots</button>
    </form>
    <p>Supports inline JSON response fields for HTTP 200 and JavaScript or TypeScript clients that call the endpoint with a literal fetch path.</p>
    {comparison && !result.current && <LoadingStatus>Comparing published snapshots…</LoadingStatus>}
    {result.current?.error === 422 ? <p role="alert">Both provider indexes need the complete OpenAPI 3 JSON file with an inline object schema for this GET response.</p>
      : result.current?.error === 400 ? <p role="alert">Choose different provider commits and enter a literal GET endpoint and a JSON contract path.</p>
      : result.current?.error !== undefined && <InsightError status={result.current.error} retry={result.retry} />}
    {comparison && result.current?.data && <ImpactResults report={result.current.data} comparison={comparison} provider={provider} />}
  </section>;
}

export function ApiImpactPage() {
  return <RepositoryInsight page="api-impact" title="Cross-repository impact"
    description="Find client code that still reads a field removed from a provider response.">
    {(provider, repositories) => <Compare key={JSON.stringify([provider.repositoryId, provider.branch, provider.activeCommit])}
      provider={provider} repositories={repositories} />}
  </RepositoryInsight>;
}
