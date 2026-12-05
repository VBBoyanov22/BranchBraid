import { useCallback, useEffect, useState } from "react";
import { navigate } from "./navigation";

export type ConnectedRepository = {
  repositoryId: string;
  fullName: string;
  branch: string;
  commit: string;
  activeCommit?: string | null;
  privateRepository: boolean;
};

type Connections =
  | { kind: "loading" }
  | { kind: "error" }
  | { kind: "ready"; repositories: ConnectedRepository[] };

export function indexingHref(repositoryId: string, branch: string) {
  return `/indexing?${new URLSearchParams({ repository: repositoryId, branch })}`;
}

export function overviewHref(repositoryId: string, branch: string) {
  return `/overview?${new URLSearchParams({ repository: repositoryId, branch })}`;
}

export function changeReviewHref(repositoryId: string, branch: string) {
  return `/change-review?${new URLSearchParams({ repository: repositoryId, branch })}`;
}

export function codeSearchHref(repositoryId: string, branch: string) {
  return `/code-search?${new URLSearchParams({ repository: repositoryId, branch })}`;
}

export function repositoryMapHref(repositoryId: string, branch: string, commit: string, file?: string, view?: "graph") {
  const params = new URLSearchParams({ repository: repositoryId, branch, commit });
  if (file) params.set("file", file);
  if (view) params.set("view", view);
  return `/repository-map?${params}`;
}

export function useRepositoryConnections() {
  const [connections, setConnections] = useState<Connections>({ kind: "loading" });
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const request = new AbortController();
    async function load() {
      try {
        const response = await fetch("/v1/github/connections", { signal: request.signal, cache: "no-store" });
        if (request.signal.aborted) return;
        if (response.status === 401) {
          navigate("/login", true);
          return;
        }
        if (!response.ok) throw new Error("Repositories unavailable");
        const repositories: ConnectedRepository[] = await response.json();
        if (!request.signal.aborted) setConnections({ kind: "ready", repositories });
      } catch {
        if (!request.signal.aborted) {
          setConnections((current) => current.kind === "ready" ? current : { kind: "error" });
        }
      }
    }
    void load();
    return () => request.abort();
  }, [attempt]);

  const refresh = useCallback(() => setAttempt((value) => value + 1), []);

  function retry() {
    setConnections({ kind: "loading" });
    refresh();
  }

  return { connections, retry, refresh };
}
