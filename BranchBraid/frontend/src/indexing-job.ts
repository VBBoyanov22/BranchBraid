import { useCallback, useEffect, useState } from "react";
import { postWithCsrf } from "./auth-request";
import { navigate } from "./navigation";

export type IndexingJob = {
  state: "idle" | "queued" | "fetching" | "parsing" | "ready" | "failed" | "reauthorize";
  commit: string | null;
  activeCommit?: string | null;
  counts: {
    trackedFiles: number;
    indexedFiles: number;
    parsedFiles: number;
    symbols: number;
    imports: number;
    languages: string[];
  } | null;
  failure: string | null;
};

export function isIndexing(job: IndexingJob | null) {
  return job?.state === "queued" || job?.state === "fetching" || job?.state === "parsing";
}

export function useIndexingJob(repositoryId: string, branch: string) {
  const path = `/v1/github/repositories/${encodeURIComponent(repositoryId)}/indexing`;
  const parameters = new URLSearchParams({ branch });
  const url = `${path}?${parameters}`;
  const [job, setJob] = useState<IndexingJob | null>(null);
  const [error, setError] = useState("");
  const [starting, setStarting] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const request = new AbortController();
    let poll: number | undefined;

    async function read() {
      try {
        const response = await fetch(url, { signal: request.signal, cache: "no-store" });
        if (request.signal.aborted) return;
        if (response.status === 401) {
          navigate("/login", true);
          return;
        }
        if (!response.ok) throw new Error("Status unavailable");
        const current: IndexingJob = await response.json();
        if (request.signal.aborted) return;
        setJob(current);
        setError("");
        if (isIndexing(current)) poll = window.setTimeout(read, 1250);
      } catch {
        if (!request.signal.aborted) setError("Could not load indexing status.");
      }
    }

    void read();
    return () => {
      request.abort();
      window.clearTimeout(poll);
    };
  }, [url, attempt]);

  const refresh = useCallback(() => {
    setError("");
    setAttempt((value) => value + 1);
  }, []);

  async function start() {
    setStarting(true);
    setError("");
    try {
      const response = await postWithCsrf(path, parameters);
      if (response.status === 401) {
        navigate("/login", true);
        return;
      }
      if (response.status === 412) {
        refresh();
        return;
      }
      if (!response.ok) throw new Error("Start failed");
      setJob(await response.json());
      refresh();
    } catch {
      setError("Could not start indexing. Refresh the status and try again.");
    } finally {
      setStarting(false);
    }
  }

  return { job, error, starting, start, refresh };
}
