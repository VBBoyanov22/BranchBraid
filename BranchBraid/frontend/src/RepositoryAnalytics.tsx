import { useState } from "react";
import "./repository-analytics.css";
import { InsightError, RepositoryInsight } from "./RepositoryInsight";
import { LoadingStatus } from "./LoadingStatus";
import { useMapData } from "./RepositoryMap";
import { changeReviewHref, type ConnectedRepository } from "./repository-connections";

type Evaluation = { commits: number; warmup: number; cases: number; k: number; metrics: { name: string; recall: number }[] };
type Hotspots = { commits: number; window: number; recentWindow: number; files: { file: string; previous: number; recent: number }[] };
const percent = new Intl.NumberFormat(undefined, { style: "percent", maximumFractionDigits: 1 });

const historyScope = "Uses up to 24 commits from the pinned commit’s first-parent history. Merge commits and changes with more than 80 files are skipped.";

function hotspotHref(repository: ConnectedRepository) {
  return `/hotspots?${new URLSearchParams({ repository: repository.repositoryId, branch: repository.branch })}`;
}

function EvaluationResults({ data, repository }: { data?: Evaluation; repository: ConnectedRepository }) {
  const values = [
    [`Recall@${data?.k ?? 5}`, data?.metrics[0] && percent.format(data.metrics[0].recall), "Ranker · fraction of hidden files found"],
    ["Co-change baseline", data?.metrics[1] && percent.format(data.metrics[1].recall), "Same held-out changes and seeds"],
    ["Held-out changes", data?.cases, "Time-ordered evaluation set"],
  ];
  return <>
    <dl className="analytics-summary">
      {values.map(([label, value, detail]) => <div className="insight-card" key={label}>
        <dt>{label}</dt><dd><strong>{value ?? "—"}</strong><small>{detail}</small></dd>
      </div>)}
    </dl>
    <div className="analytics-comparison">
      <section className="insight-card">
        <h2>Ranking quality</h2>
        <p className="workspace-kicker">Recall@{data?.k ?? 5} / Higher is better</p>
        {data?.metrics.length ? <ul className="insight-metrics analytics-ranking">
          {[...data.metrics].reverse().map(({ name, recall }) => <li key={name}>
            <span>{name}</span><meter min={0} max={1} value={recall} aria-label={name} /><strong>{percent.format(recall)}</strong>
          </li>)}
        </ul> : <p>{data
          ? "Scoring needs five warm-up commits and a later change that touches at least two files. Try another branch with more history."
          : "Run the benchmark to see how the methods compare."}</p>}
        {data && <p>{data.commits} eligible commits · {data.warmup} warm-up commits</p>}
      </section>
      <section className="insight-card analytics-method">
        <p className="workspace-kicker">Evaluation method</p>
        <h2>Replay a past change</h2>
        <p>Reveal one changed file. Rank the others using only earlier history.</p>
        <p>Compare the top {data?.k ?? 5} suggestions with the files actually changed.</p>
      </section>
    </div>
    <div className="analytics-section-heading">
      <h2>Review hotspots</h2>
      <a className="button" href={hotspotHref(repository)}>View hotspot trends</a>
    </div>
  </>;
}

function HotspotResults({ data, repository }: { data: Hotspots; repository: ConnectedRepository }) {
  if (!data.recentWindow || !data.files.length) return <p>No eligible commits were found in this snapshot. Try another branch or a newer snapshot.</p>;
  const top = data.files.slice(0, 6);
  return <>
    <section className="insight-card">
      <h2>Most changed files</h2>
      <p className="workspace-kicker">Recent activity / {data.recentWindow} eligible {data.recentWindow === 1 ? "commit" : "commits"}</p>
      <ul className="analytics-bars" aria-label="Recent commits per file">
        {top.map(({ file, recent }, index) => <li key={file}>
          <div className="analytics-bar-track">
            <div className="analytics-bar-fill" style={{ height: `${100 * recent / data.recentWindow}%` }}><strong>{recent}</strong></div>
          </div>
          <a href={`#hotspot-${index}`} title={file}>{file.split("/").at(-1)}</a>
        </li>)}
      </ul>
    </section>
    <section>
      <div className="analytics-section-heading">
        <h2>Modules to inspect</h2>
        <a className="button" href={changeReviewHref(repository.repositoryId, repository.branch)}>Open Change Review</a>
      </div>
      <ul className="analytics-files">
        {data.files.map(({ file, previous, recent }, index) => <li id={`hotspot-${index}`} key={file}>
          <div><code>{file}</code>
            <small>{recent} recent {recent === 1 ? "commit" : "commits"}{data.window > 0 && ` · ${previous} in the previous ${data.window}-commit window`}</small>
          </div>
          <a href={`https://github.com/${repository.fullName.split("/").map(encodeURIComponent).join("/")}/commits/${repository.commit}/${file.split("/").map(encodeURIComponent).join("/")}`}
            target="_blank" rel="noreferrer">View history</a>
        </li>)}
      </ul>
    </section>
  </>;
}

function AnalyticsPanel({ repository, feature }: { repository: ConnectedRepository; feature: "evaluation" | "hotspots" }) {
  const [requested, setRequested] = useState(false);
  const params = new URLSearchParams({ branch: repository.branch, commit: repository.commit });
  const endpoint = `/v1/github/repositories/${encodeURIComponent(repository.repositoryId)}/${feature}?${params}`;
  const response = useMapData<Evaluation | Hotspots>(requested ? endpoint : null);
  const data = response.current?.data;
  const busy = requested && !response.current;
  const evaluation = feature === "evaluation";
  return <div className="repository-analytics" aria-busy={busy}>
    <section className="analytics-controls">
      <div className="insight-card-header">
        <div>
          <details>
            <summary>{evaluation ? "Benchmark scope" : "History scope"}</summary>
            <p>{historyScope}</p>
          </details>
        </div>
        <button className="button" type="button" disabled={busy} onClick={() => {
          if (requested) response.retry();
          else setRequested(true);
        }}>{evaluation ? "Run benchmark" : "Load trends"}</button>
      </div>
      {busy && <LoadingStatus>Reading commit history from GitHub…</LoadingStatus>}
      {response.current?.error !== undefined && <InsightError status={response.current.error} retry={response.retry} />}
    </section>
    {evaluation && <EvaluationResults data={data && "metrics" in data ? data : undefined} repository={repository} />}
    {!evaluation && data && "files" in data && <HotspotResults data={data} repository={repository} />}
  </div>;
}

export function ModelEvaluation() {
  return <RepositoryInsight page="evaluation" title="Model evaluation" description="Compare the BranchBraid ranker with two simple baselines on this repository’s history.">
    {(repository) => <AnalyticsPanel key={`${repository.repositoryId}:${repository.branch}:${repository.commit}`} repository={repository} feature="evaluation" />}
  </RepositoryInsight>;
}

export function HotspotTrends() {
  return <RepositoryInsight page="hotspots" title="Hotspot trends" description="See which files are changing most and where activity has picked up.">
    {(repository) => <AnalyticsPanel key={`${repository.repositoryId}:${repository.branch}:${repository.commit}`} repository={repository} feature="hotspots" />}
  </RepositoryInsight>;
}
