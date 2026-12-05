import { sourceEvidenceHref } from "./source-location";
import { useState } from "react";
import { LoadingStatus } from "./LoadingStatus";
import { RepositorySidebar } from "./RepositorySidebar";
import { WorkspacePage } from "./WorkspacePage";
import { useMapData } from "./RepositoryMap";
import { indexingHref, useRepositoryConnections, type ConnectedRepository } from "./repository-connections";
import "./change-review.css";

const findings = [
  {
    file: "src/session.ts",
    repository: "web-client",
    reason: "Reads the removed expires_at field",
    priority: "High",
    line: 42,
    source: "const expiresAt = response.expires_at;",
    detail: "After the server renames the field, the client reads an undefined expiry. Update the consumer alongside the server change.",
  },
  {
    file: "tests/session.spec.ts",
    repository: "web-client",
    reason: "Exercises session expiry",
    priority: "High",
    line: 28,
    source: "expect(session.expires_at).toBe(expectedExpiry);",
    detail: "Update the test fixture and assertion to cover the new response field.",
  },
  {
    file: "auth/session.py",
    repository: "core-api",
    reason: "Defines the session response",
    priority: "Medium",
    line: 18,
    source: 'return {"expiresAt": session.expires_at}',
    detail: "This is the producer of the renamed field. Check that the API contract agrees with the response.",
  },
] as const;

const tests = [
  { name: "Web session contract test", expectation: "The client reads expiresAt from the server response." },
  { name: "Expired session handling", expectation: "An expired session still redirects the user to sign in." },
];

function SampleReview() {
  const [checked, setChecked] = useState<string[]>([]);

  return (
    <div className="change-review">
      <div className="page-heading">
        <p className="workspace-kicker">Sample review / core-api #184</p>
        <h1>Change review</h1>
        <p className="workspace-intro">Follow a proposed change from affected code to source evidence and the tests to run first.</p>
      </div>

      <section className="review-card review-summary" aria-labelledby="change-title">
        <div>
          <h2 id="change-title">Rename the session expiration field</h2>
          <p className="review-revisions"><code>feature/session → main</code> <span>·</span> <code>7ac91e2 → 65c321b</code> <span>·</span> 4 changed files</p>
        </div>
        <span className="review-pill">CI passed in sample</span>
        <p className="review-sample-note">Illustrative data from the Atlas example. The selected repository stays in the sidebar.</p>
      </section>

      <section className="review-card" aria-labelledby="affected-title">
        <h2 id="affected-title">Affected code</h2>
        <p>Select a file to inspect the source behind the finding.</p>
        <ul className="review-findings">
          {findings.map((finding) => (
            <li key={finding.file}>
              <details>
                <summary>
                  <span className="review-file"><code>{finding.file}</code><small>{finding.repository}</small></span>
                  <span>{finding.reason}</span>
                  <span className="review-pill" data-priority={finding.priority}>{finding.priority}</span>
                </summary>
                <div className="review-evidence">
                  <p>{finding.detail}</p>
                  <pre><code><span>{finding.line}</span>{finding.source}</code></pre>
                </div>
              </details>
            </li>
          ))}
        </ul>
      </section>

      <section className="review-card" aria-labelledby="review-tests-title">
        <div className="review-tests-heading">
          <h2 id="review-tests-title">Tests to run first</h2>
          <span className="review-pill" role="status">{checked.length} of {tests.length} checked</span>
        </div>
        <ul className="review-tests">
          {tests.map(({ name, expectation }) => (
            <li key={name}>
              <label>
                <input type="checkbox" checked={checked.includes(name)} onChange={(event) => {
                  const isChecked = event.currentTarget.checked;
                  setChecked((previous) => isChecked ? [...previous, name] : previous.filter((test) => test !== name));
                }} />
                <span><strong>{name}</strong><small>{expectation}</small></span>
              </label>
            </li>
          ))}
        </ul>
      </section>
    </div>
  );
}

type Pull = { number: number; title: string; state: string; draft: boolean; url: string };
type PullPage = { pulls: Pull[]; hasMore: boolean };
type ImportStep = { file: string; target: string; line: number; reference: string };

type ReviewReport = {
  pull: Pull;
  headBranch: string;
  baseBranch: string;
  headSha: string;
  baseSha: string;
  changedFileCount: number;
  changesTruncated: boolean;
  changes: { path: string; previousPath: string | null; status: string; additions: number; deletions: number; patch: string | null }[];
  findings: (ImportStep & { via?: ImportStep | null })[];
  baseIndexed: boolean;
  importsTruncated: boolean;
  tests: { path: string; reason: string }[];
  checks: "passed" | "failed" | "pending" | "unavailable";
};

function ChangedFile({ file }: { file: ReviewReport["changes"][number] }) {
  const [expanded, setExpanded] = useState(false);
  return (
    <li>
      <details onToggle={(event) => setExpanded(event.currentTarget.open)}>
        <summary>
          <span className="review-file"><code>{file.path}</code></span>
          <span>{file.status}{file.previousPath && <> from <code>{file.previousPath}</code></>}</span>
          <span className="review-pill">+{file.additions} / −{file.deletions}</span>
        </summary>
        {expanded && <div className="review-evidence">
          {file.patch ? <pre className="review-patch"><code>{file.patch.split("\n").map((line, index, lines) => (
              <span key={index} data-kind={line.startsWith("@@") ? "location" : line.startsWith("+") ? "add" : line.startsWith("-") ? "remove" : undefined}>{line}{index < lines.length - 1 ? "\n" : ""}</span>
            ))}</code></pre> : <p>GitHub did not provide a text diff for this file.</p>}
        </div>}
      </details>
    </li>
  );
}

function ReviewError({ status, retry }: { status: number; retry: () => void }) {
  if (status === 401) return <p role="alert">Your session expired. <a href="/login">Log in again</a>.</p>;
  if (status === 412 || status === 403) return <p role="alert">
    GitHub access could not be verified. For private repositories, check that the GitHub App can read pull requests.{" "}
    <a href="/connect-repository">Check GitHub access</a>.
  </p>;
  if (status === 404) return <p role="alert">This repository, branch, or pull request is no longer available.</p>;
  const message = status === 409 ? "The pull request changed while loading." :
    status === 429 ? "GitHub’s rate limit was reached. Wait a few minutes." : "Could not load data from GitHub.";
  return <p role="alert">{message} <button type="button" className="repository-text-action" onClick={retry}>Try again</button></p>;
}

function ReviewImpact({ report, repository }: { report: ReviewReport; repository: ConnectedRepository }) {
  const direct = report.findings.filter((finding) => !finding.via).length;
  const indirect = report.findings.length - direct;
  function evidence(step: ImportStep) {
    const url = sourceEvidenceHref(repository.repositoryId, repository.branch, report.baseSha, step.file,
      { start_line: step.line, end_line: step.line }, "import");
    return <a href={url}><code>{step.file}:{step.line}</code></a>;
  }

  return (
    <section className="review-card review-impact" aria-labelledby="affected-title">
      <h2 id="affected-title">What to review beyond the diff</h2>
      {!report.baseIndexed ? <p>
        Index the PR base commit <code>{report.baseSha.slice(0, 7)}</code> to trace which unchanged files depend on the diff.{" "}
        <a href={indexingHref(repository.repositoryId, repository.branch)}>View indexing</a>.
      </p> : <>
        <p>These unchanged files reach a changed file within two import steps at the PR’s base commit. Use the source links to check whether the change affects each caller.</p>
        <dl className="review-impact-counts">
          <div><dt>Direct importers shown</dt><dd>{direct}</dd></div>
          <div><dt>Indirect importers shown</dt><dd>{indirect}</dd></div>
        </dl>
        {report.findings.length === 0 && <p>No import paths were found in this snapshot.</p>}
        {!!report.findings.length && <ul className="review-findings">
          {report.findings.map((finding) => (
            <li key={finding.file}>
              <details>
                <summary>
                  <span className="review-file"><code>{finding.file}</code></span>
                  <span>{finding.via ? "Reaches" : "Imports"} <code>{finding.target}</code></span>
                  <span className="review-pill">{finding.via ? "2 imports" : "1 import"}</span>
                </summary>
                <ol className="review-impact-path">
                  <li>{evidence(finding)} imports <code>{finding.via?.file ?? finding.target}</code></li>
                  {finding.via && <li>{evidence(finding.via)} imports <code>{finding.target}</code></li>}
                </ol>
              </details>
            </li>
          ))}
        </ul>}
        {report.importsTruncated && <p>Showing up to 100 files, with direct importers first.</p>}
      </>}
      {report.changesTruncated && <p>Impact coverage is limited to the changed files returned for this report.</p>}
    </section>
  );
}

function LiveReport({ report, repository }: { report: ReviewReport; repository: ConnectedRepository }) {
  const [checked, setChecked] = useState<string[]>([]);
  const checks = { passed: "GitHub checks passed", failed: "GitHub checks failed", pending: "GitHub checks pending", unavailable: "GitHub checks unavailable" };
  return (
    <>
      <section className="review-card review-summary" aria-labelledby="change-title">
        <div>
          <h2 id="change-title">{report.pull.title}</h2>
          <p className="review-revisions">
            <code>{report.headBranch} → {report.baseBranch}</code><span>·</span>
            <code>{report.baseSha.slice(0, 7)} → {report.headSha.slice(0, 7)}</code><span>·</span>
            <span>{report.changedFileCount} changed {report.changedFileCount === 1 ? "file" : "files"}</span>
          </p>
        </div>
        <span className="review-pill" data-priority={report.checks === "failed" ? "High" : report.checks === "pending" ? "Medium" : undefined}>
          {checks[report.checks]}
        </span>
        <p className="review-sample-note"><a href={report.pull.url} target="_blank" rel="noreferrer">Open pull request on GitHub ↗</a></p>
      </section>

      <ReviewImpact report={report} repository={repository} />



      <section className="review-card" aria-labelledby="review-tests-title">
        <div className="review-tests-heading">
          <h2 id="review-tests-title">Tests to run first</h2>
          <span className="review-pill" role="status">{checked.length} of {report.tests.length} checked</span>
        </div>
        <p>Suggestions use changed test files and import paths from the indexed base commit.</p>
        {report.tests.length ? <ul className="review-tests">
          {report.tests.map(({ path, reason }) => (
            <li key={path}>
              <label>
                <input type="checkbox" checked={checked.includes(path)} onChange={(event) => {
                  const isChecked = event.currentTarget.checked;
                  setChecked((previous) => isChecked ? [...previous, path] : previous.filter((test) => test !== path));
                }} />
                <span><strong>{path}</strong><small>{reason}</small></span>
              </label>
            </li>
          ))}
        </ul> : <p>No test files matched the available evidence.</p>}
      </section>

      <section className="review-card" aria-labelledby="review-changes-title">
        <h2 id="review-changes-title">Changed files</h2>
        {report.changes.length === 0 && <p>GitHub returned no changed files.</p>}
        {report.changesTruncated && <p>Showing {report.changes.length} of {report.changedFileCount} changed files. Import evidence covers the files shown here.</p>}
        <ul className="review-findings">
          {report.changes.map((file) => (
            <ChangedFile key={file.path} file={file} />
          ))}
        </ul>
      </section>
    </>
  );
}

function RepositoryReview({ repository }: { repository: ConnectedRepository }) {
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState<number>();
  const path = `/v1/github/repositories/${encodeURIComponent(repository.repositoryId)}/pull-requests`;
  const params = new URLSearchParams({ branch: repository.branch });
  const list = useMapData<PullPage>(`${path}?${params}&page=${page}`);
  const pulls = list.current?.data?.pulls;
  const number = selected ?? pulls?.[0]?.number;
  const report = useMapData<ReviewReport>(number ? `${path}/${number}?${params}` : null);

  return (
    <div className="change-review">
      <div className="page-heading">
        <p className="workspace-kicker">{repository.fullName} / {repository.branch}</p>
        <h1>Change review</h1>
        <p className="workspace-intro">Follow a pull request from changed files to source evidence and tests to run.</p>
      </div>
      <section className="review-card" aria-labelledby="review-pull-title">
        <h2 id="review-pull-title">Pull requests targeting {repository.branch}</h2>
        {!list.current && <LoadingStatus>Loading pull requests…</LoadingStatus>}
        {list.current?.error !== undefined && <ReviewError status={list.current.error} retry={list.retry} />}
        {pulls?.length === 0 && <p>{page === 1 ? "No pull requests target this branch." : "No more pull requests."}</p>}
        {!!pulls?.length && (
          <label className="review-picker">
            <span>Choose a pull request</span>
            <select value={number} onChange={(event) => setSelected(Number(event.currentTarget.value))}>
              {pulls.map((pull) => <option key={pull.number} value={pull.number}>
                #{pull.number} · {pull.title} ({pull.draft ? "draft" : pull.state})
              </option>)}
            </select>
          </label>
        )}
        {(page > 1 || list.current?.data?.hasMore) && (
          <div className="review-pagination">
            <button className="repository-secondary button" type="button" disabled={page === 1}
              onClick={() => { setSelected(undefined); setPage(page - 1); }}>Previous</button>
            <span>Page {page}</span>
            <button className="repository-secondary button" type="button" disabled={!list.current?.data?.hasMore}
              onClick={() => { setSelected(undefined); setPage(page + 1); }}>Next</button>
          </div>
        )}
        <p><a href="/change-review">View the sample review</a></p>
      </section>
      {!!number && !report.current && <LoadingStatus>Building review from GitHub and the repository index…</LoadingStatus>}
      {report.current?.error !== undefined && <ReviewError status={report.current.error} retry={report.retry} />}
      {report.current?.data && <LiveReport key={report.current.data.pull.number + report.current.data.headSha}
        report={report.current.data} repository={repository} />}
    </div>
  );
}

export function ChangeReview() {
  const params = new URLSearchParams(window.location.search);
  const repositoryId = params.get("repository");
  const branch = params.get("branch");
  const { connections, retry } = useRepositoryConnections();
  const repositories = connections.kind === "ready" ? connections.repositories : [];
  const repository = repositories.find((item) => item.repositoryId === repositoryId && item.branch === branch);

  return (
    <WorkspacePage page="review" navigation={
      <RepositorySidebar active="review" repository={repository} repositories={repositories} />
    }>
      {() => (
        <>
          {repositoryId && connections.kind === "loading" && <LoadingStatus>Loading repository navigation…</LoadingStatus>}
          {repositoryId && connections.kind === "error" && (
            <p role="alert">Could not load repository navigation. <button className="repository-text-action" type="button" onClick={retry}>Try again</button></p>
          )}
          {repository ? <RepositoryReview repository={repository} /> : !repositoryId ? <SampleReview /> :
            connections.kind === "ready" && <p>This branch is unavailable. <a href="/workspace#repositories">Choose a repository</a>.</p>}
        </>
      )}
    </WorkspacePage>
  );
}
