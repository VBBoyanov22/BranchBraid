import { useState } from "react";
import { postWithCsrf } from "./auth-request";

type Status = { state: "inactive" | "waiting" | "proposed" | "approved"; repositoryUrl: string; branch: string; head: string; expiresAt: string };
type Action = "status" | "issue" | "revoke" | "approve";

export function ProjectSetupPanel({ projectId, approved }: { projectId: string; approved: () => void }) {
  const [open,setOpen] = useState(false);
  const [busy,setBusy] = useState(false);
  const [state,setState] = useState<Status>();
  const [link,setLink] = useState("");
  const [error,setError] = useState("");
  const path = `/v1/projects/${projectId}/setup`;

  async function act(action: Action) {
    setBusy(true);
    setError("");
    try {
      if (action === "issue") {
        const response = await postWithCsrf(path);
        if (!response.ok) throw new Error();
        const {token} = await response.json();
        if (!/^bbs_[A-Za-z0-9_-]{43}$/.test(token)) throw new Error();
        setLink(`${location.origin}/project-setup#${token}`);
      } else if (action === "revoke" || action === "approve") {
        const csrf = await fetch("/v1/auth/csrf", { cache: "no-store" });
        if (!csrf.ok) throw new Error();
        const {headerName,token} = await csrf.json();
        const response = await fetch(action === "approve" ? path+"/approve" : path, {
          method: action === "approve" ? "POST" : "DELETE",
          headers: {[headerName]:token,"Content-Type":"application/json"},
          body: action === "approve" && state ? JSON.stringify({repositoryUrl:state.repositoryUrl,branch:state.branch,head:state.head}) : undefined,
        });
        if (!response.ok) throw new Error();
        setLink("");
        if (action === "approve") { approved(); return; }
      }
      const response = await fetch(path,{cache:"no-store"});
      if (!response.ok) throw new Error();
      const status: Status = await response.json();
      setState(status);
      if (status.state !== "waiting") setLink("");
      if (status.state === "approved") approved();
    } catch { setError(action === "approve" ? "Approval failed. Check the latest proposal and public branch HEAD before retrying." :
      "Could not update setup. Check your connection and try again."); }
    finally { setBusy(false); }
  }

  return <section className="project-setup">
    <button className="repository-text-action" type="button" aria-expanded={open} aria-controls={`setup-${projectId}`}
      disabled={busy} onClick={() => {setOpen(!open); if (!open) void act("status");}}>Agent setup</button>
    {open && <div id={`setup-${projectId}`}>
      {state?.state === "proposed" ? <>
        <p>Review the branch your agent proposed before indexing this commit.</p>
        <dl><dt>Public repository</dt><dd>{state.repositoryUrl}</dd><dt>Branch</dt><dd>{state.branch}</dd><dt>Commit</dt><dd><code>{state.head}</code></dd></dl>
        <button className="button" disabled={busy} onClick={() => void act("approve")}>Approve and index</button>
      </> : state && <>
        <p>{state.state === "waiting" ? "Waiting for your agent to propose a public GitHub branch." : "Create a ten-minute link to give your coding agent in the local workspace."}</p>
        <button className="repository-text-action" disabled={busy} onClick={() => void act("issue")}>{state.state === "waiting" ? "Replace setup link" : "Create setup link"}</button>
      </>}
      {link && <label>Setup link<input value={link} readOnly onFocus={(event) => event.currentTarget.select()} /></label>}
      {(state?.state === "waiting" || state?.state === "proposed") && <button className="repository-text-action" disabled={busy} onClick={() => void act("revoke")}>Revoke setup</button>}
      <button className="repository-text-action" disabled={busy} onClick={() => void act("status")}>{busy ? "Checking…" : "Check proposal"}</button>
      {error && <p role="alert" className="project-error">{error}</p>}
    </div>}
  </section>;
}
