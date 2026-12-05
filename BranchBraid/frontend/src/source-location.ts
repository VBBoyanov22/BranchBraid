export type SourceSpan = { start_line: number; end_line: number };
export type SourceKind = "import" | "definition" | "source";

export function sourceEvidenceHref(repositoryId: string, branch: string, commit: string, file: string,
  span: SourceSpan, kind: SourceKind) {
  return `/source-evidence?${new URLSearchParams({
    repository: repositoryId, branch, commit, file, start: String(span.start_line),
    end: String(span.end_line), kind,
  })}`;
}

export function sourceLocation(params: URLSearchParams) {
  const commit = params.get("commit") ?? "";
  const file = params.get("file") ?? "";
  const start = Number(params.get("start"));
  const end = Number(params.get("end") ?? start);
  if (!/^[a-f0-9]{40}$/.test(commit) || file.length > 4096 ||
      file.split("/").some((part) => !part || part === "." || part === "..") ||
      !Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start < 1 || end < start) return null;
  return { commit, file, start, end };
}

export function githubSourceUrls(fullName: string, location: NonNullable<ReturnType<typeof sourceLocation>>) {
  const encode = (path: string) => path.split("/").map(encodeURIComponent).join("/");
  const { commit, file, start, end } = location;
  const repo = encode(fullName);
  const path = encode(file);
  const lines = end === start ? `#L${start}` : `#L${start}-L${end}`;
  return {
    blob: `https://github.com/${repo}/blob/${commit}/${path}${lines}`,
    raw: `https://raw.githubusercontent.com/${repo}/${commit}/${path}`,
  };
}
