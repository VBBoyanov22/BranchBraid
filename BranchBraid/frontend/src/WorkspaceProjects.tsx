import { useEffect, useRef, useState, type FormEvent } from "react";
import { navigate } from "./navigation";
import { ProjectSetupPanel } from "./ProjectSetupPanel";
import { LoadingStatus } from "./LoadingStatus";
import type { useRepositoryConnections } from "./repository-connections";

type Project = { id: string; name: string; bound: boolean };
type Connections = ReturnType<typeof useRepositoryConnections>["connections"];

function writeError(reason: unknown, fallback: string) {
  return reason instanceof Error && !(reason instanceof TypeError) ? reason.message : fallback;
}

async function writeProject(path: string, method: "POST" | "PUT", data: unknown, key?: string): Promise<Project> {
  const csrf = await fetch("/v1/auth/csrf", { cache: "no-store" });
  if (!csrf.ok) throw new Error("Could not verify the session. Try again.");
  const { headerName, token } = await csrf.json();
  const response = await fetch(path, { method, body: JSON.stringify(data),
    headers: { "Content-Type": "application/json", [headerName]: token, ...(key ? { "Idempotency-Key": key } : {}) } });
  if (response.status === 401) navigate("/login", true);
  if (response.status === 409 && method === "POST") throw new Error("Your project allowance has been reached.");
  if (response.status === 412) throw new Error("Reconnect GitHub to link this private repository.");
  if (!response.ok) throw new Error(method === "POST" ? "Could not create the project. Try again." :
    "Could not link that branch. Check your repository connection and try again.");
  return response.json();
}

function ProjectRow({ project, connections, update, refreshConnections }: { project: Project; connections: Connections; update: (p: Project) => void; refreshConnections: () => void }) {
  const [selected, setSelected] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const repos = connections.kind === "ready" ? connections.repositories : [];
  const connection = repos.find((r) => JSON.stringify([r.repositoryId, r.branch]) === selected);
  async function bind(event: FormEvent) {
    event.preventDefault();
    if (!connection || saving) return;
    setSaving(true);
    setError("");
    try {
      update(await writeProject(`/v1/projects/${project.id}/connection`, "PUT",
        { repositoryId: connection.repositoryId, branch: connection.branch }));
    } catch (reason) { setError(writeError(reason, "Connection interrupted. Try linking the branch again.")); }
    finally { setSaving(false); }
  }
  return <li className="workspace-repository">
    <div><h3>{project.name}</h3><p>{project.bound ? "Repository linked" : "No repository linked"}</p></div>
    {!project.bound && connections.kind === "ready" && (repos.length ? <form onSubmit={bind} className="project-fields">
      <select aria-label={`Repository branch for ${project.name}`} value={selected} onChange={(e) => setSelected(e.target.value)} disabled={saving}>
        <option value="">Choose a saved branch</option>
        {repos.map((r) => { const key = JSON.stringify([r.repositoryId, r.branch]); return <option key={key} value={key}>{r.fullName} · {r.branch}</option>; })}
      </select>
      <button className="repository-text-action" disabled={!connection || saving}>{saving ? "Linking…" : "Link branch"}</button>
    </form> : <a className="repository-text-action" href="/connect-repository">Connect a repository</a>)}
    {!project.bound && <ProjectSetupPanel projectId={project.id} approved={() => { update({ ...project, bound: true }); refreshConnections(); }} />}
    {error && <p role="alert" className="project-error">{error}</p>}
  </li>;
}

export function WorkspaceProjects({ connections, refreshConnections }: { connections: Connections; refreshConnections: () => void }) {
  const [projects, setProjects] = useState<Project[] | null>(null);
  const [loadError, setLoadError] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [name, setName] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const retryKey = useRef<{ name: string; key: string } | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    setLoadError(false);
    async function load() {
      try {
        const response = await fetch("/v1/projects", { signal: controller.signal, cache: "no-store" });
        if (response.status === 401) { navigate("/login", true); return; }
        if (!response.ok) throw new Error();
        const records = await response.json();
        if (!controller.signal.aborted) setProjects(records);
      } catch { if (!controller.signal.aborted) setLoadError(true); }
    }
    void load();
    return () => controller.abort();
  }, [attempt]);

  function update(project: Project) {
    setProjects((current) => current?.some((p) => p.id === project.id)
      ? current.map((p) => p.id === project.id ? project : p) : [...(current ?? []), project]);
  }
  async function create(event: FormEvent) {
    event.preventDefault();
    if (saving || projects === null) return;
    const trimmed = name.trim();
    setSaving(true);
    setError("");
    try {
      if (retryKey.current?.name !== trimmed) retryKey.current = { name: trimmed, key: crypto.randomUUID() };
      update(await writeProject("/v1/projects", "POST", { name: trimmed }, retryKey.current.key));
      retryKey.current = null;
      setName("");
    } catch (reason) { setError(writeError(reason, "Connection interrupted. Retry to confirm project creation.")); }
    finally { setSaving(false); }
  }

  return <section className="workspace-repositories" aria-labelledby="workspace-projects-title">
    <div className="workspace-list-heading"><h2 id="workspace-projects-title">Projects</h2></div>
    {loadError ? <p role="alert">Could not load projects. <button className="repository-text-action" onClick={() => setAttempt((n) => n + 1)}>Try again</button></p>
      : projects === null ? <LoadingStatus>Loading projects…</LoadingStatus> : <>
        <form onSubmit={create} className="project-fields project-create">
          <label htmlFor="project-name">Project name <small>(optional)</small></label>
          <input id="project-name" maxLength={100} value={name} onChange={(e) => setName(e.target.value)} disabled={saving} placeholder="Untitled project" />
          <button className="button" disabled={saving}>{saving ? "Creating…" : "Create project"}</button>
        </form>
        {error && <p role="alert" className="project-error">{error}</p>}
        {projects.length === 0 ? <p className="workspace-intro">Create your first project. You can link a repository later.</p> :
          <ul className="workspace-repository-list">{projects.map((p) => <ProjectRow key={p.id} project={p} connections={connections} update={update} refreshConnections={refreshConnections} />)}</ul>}
      </>}
  </section>;
}
