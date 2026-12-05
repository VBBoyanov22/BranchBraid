import { useEffect, useRef, useState } from "react";
import { postWithCsrf } from "./auth-request";

type Link = { url: string; expiresAt: number };

export function AgentPairing({ repositoryId, branch, commit }: {
  repositoryId: string;
  branch: string;
  commit: string;
}) {
  const [link, setLink] = useState<Link>();
  const [creating, setCreating] = useState(false);
  const [expired, setExpired] = useState(false);
  const [error, setError] = useState("");
  const [copyStatus, setCopyStatus] = useState("");
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!link) return;
    const timer = window.setTimeout(() => setExpired(true), Math.max(0, link.expiresAt - Date.now()));
    return () => window.clearTimeout(timer);
  }, [link]);

  async function create() {
    setCreating(true);
    setError("");
    setLink(undefined);
    setExpired(false);
    setCopyStatus("");
    try {
      const response = await postWithCsrf(`/v1/github/repositories/${encodeURIComponent(repositoryId)}/mcp-pairing`,
        new URLSearchParams({ branch, commit }));
      if (response.status === 401 || response.status === 403) {
        setError("Sign in again before creating an agent setup link.");
        return;
      }
      if (response.status === 404) {
        setError("Agent setup is unavailable. Check that local MCP is enabled and this snapshot is published.");
        return;
      }
      if (!response.ok) throw new Error("Could not create pairing");
      const { path, expiresAt } = await response.json();
      const expiry = Date.parse(expiresAt);
      if (typeof path !== "string" || !/^\/mcp\/setup\/[a-f0-9-]{36}$/.test(path) || !Number.isFinite(expiry)) {
        throw new Error("Invalid pairing link");
      }
      setLink({ url: new URL(path, window.location.origin).href, expiresAt: expiry });
    } catch {
      setError("Could not create an agent setup link. Try again.");
    } finally {
      setCreating(false);
    }
  }

  async function copy() {
    if (!link || link.expiresAt <= Date.now()) return;
    try {
      await navigator.clipboard.writeText(link.url);
      setCopyStatus("Link copied.");
    } catch {
      input.current?.focus();
      input.current?.select();
      setCopyStatus("Copy the selected link.");
    }
  }

  return (
    <section className="indexing-agent-pairing" aria-labelledby="agent-pairing-title">
      <h3 id="agent-pairing-title">Connect a coding agent</h3>
      <button className="button indexing-action" type="button" disabled={creating} onClick={() => void create()}>
        {creating ? "Creating link…" : link ? "Create a new setup link" : "Create agent setup link"}
      </button>
      {error && <p role="alert">{error}</p>}
      {expired && <p role="status">This setup link expired. Create a new link to connect your agent.</p>}
      {link && !expired && <>
        <p>Give this link to your agent. It expires in ten minutes.</p>
        <label htmlFor="agent-setup-link">Agent setup link</label>
        <input ref={input} id="agent-setup-link" className="repository-search" readOnly value={link.url}
          onFocus={(event) => event.currentTarget.select()} />
        <button className="button indexing-action" type="button" onClick={() => void copy()}>Copy setup link</button>
        {copyStatus && <p role="status">{copyStatus}</p>}
      </>}
    </section>
  );
}
