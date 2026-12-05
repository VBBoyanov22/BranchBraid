import { useEffect, useState } from "react";
import { postWithCsrf } from "./auth-request";
import { navigate } from "./navigation";
import { indexingHref } from "./repository-connections";

type BranchReport = {
  state: "idle" | "discovering" | "running" | "ready" | "partial" | "failed" | "reauthorize";
  total: number;
  currentBranch: string | null;
  branches: { branch: string; commit: string; state: string; failure: string | null }[];
  failure: string | null;
};

function isRunning(report: BranchReport | null) {
  return report?.state === "discovering" || report?.state === "running";
}

export function BranchIndexing({ repositoryId, branch, onComplete }: {
  repositoryId: string;
  branch: string;
  onComplete: () => void;
}) {
  const path = `/v1/github/repositories/${encodeURIComponent(repositoryId)}/indexing/branches`;
  const url = `${path}?${new URLSearchParams({ branch })}`;
  const [report, setReport] = useState<BranchReport | null>(null);
  const [starting, setStarting] = useState(false);
  const [error, setError] = useState("");
  const [refresh, setRefresh] = useState(0);
  const running = isRunning(report);
  const finished = report?.state === "ready" || report?.state === "partial" || report?.state === "failed";

  useEffect(() => {
    if (finished) onComplete();
  }, [finished, onComplete]);

  useEffect(() => {
    if (starting) return;
    const controller = new AbortController();
    let poll: number | undefined;
    async function read() {
      try {
        const response = await fetch(url, { signal: controller.signal, cache: "no-store" });
        if (controller.signal.aborted) return;
        if (response.status === 401) {
          navigate("/login", true);
          return;
        }
        if (!response.ok) throw new Error("Status unavailable");
        const result: BranchReport = await response.json();
        if (controller.signal.aborted) return;
        setReport(result);
        if (isRunning(result)) poll = window.setTimeout(read, 1800);
      } catch {
        if (!controller.signal.aborted) setError("Could not load branch indexing status.");
      }
    }
    void read();
    return () => {
      controller.abort();
      window.clearTimeout(poll);
    };
  }, [url, refresh, starting]);

  async function start() {
    setStarting(true);
    setError("");
    try {
      const response = await postWithCsrf(path, new URLSearchParams({ branch }));
      if (response.status === 401) {
        navigate("/login", true);
        return;
      }
      if (!response.ok) throw new Error("Start failed");
      setReport(await response.json());
    } catch {
      setError("Could not start all-branches indexing.");
    } finally {
      setStarting(false);
    }
  }

  const ready = report?.branches.filter((item) => item.state === "ready").length ?? 0;
  let summary = "Discover and index the current commits for every branch on GitHub.";
  if (report?.state === "discovering") summary = "Discovering branches on GitHub…";
  if (report?.state === "running") summary = `Indexing ${report.currentBranch} · ${report.branches.length} of ${report.total} processed`;
  if (finished && report.total) summary = `${ready} of ${report.total} branches ready.`;
  if (report?.state === "ready" && !report.total) summary = "GitHub returned no branches.";

  return (
    <section className="indexing-card indexing-branches" aria-labelledby="indexing-branches-title">
      <h2 id="indexing-branches-title">All branches</h2>
      <p role="status">{summary}</p>
      {report?.failure && <p role="alert">{report.failure}</p>}
      {error && <p role="alert">{error}</p>}
      {error ? (
        <button className="button indexing-action" type="button" onClick={() => {
          setError("");
          setRefresh((value) => value + 1);
        }}>Refresh branch status</button>
      ) : report?.state === "reauthorize" ? (
        <a className="button indexing-action" href="/connect-repository">Reconnect GitHub</a>
      ) : (
        <button className="button indexing-action" type="button" disabled={!report || running || starting}
          onClick={() => void start()}>
          {starting || running ? "Indexing branches…" : "Index all branches"}
        </button>
      )}
      {!!report?.branches.length && (
        <ul className="indexing-branch-list">
          {report.branches.map((item) => (
            <li key={item.branch}>
              <a href={indexingHref(repositoryId, item.branch)}>{item.branch}</a>
              <code title={item.commit}>{item.commit.slice(0, 7)}</code>
              <span>{item.state === "ready" ? "Ready" : item.failure ?? "Check branch status"}</span>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
