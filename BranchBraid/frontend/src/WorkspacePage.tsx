import { navigate } from "./navigation";
import { useEffect, useState, type ReactNode } from "react";
import { postWithCsrf } from "./auth-request";
import { ThemePicker, ThemeWordmark } from "./theme";
import { LoadingStatus } from "./LoadingStatus";
import "./workspace.css";

export type WorkspaceAccount = {
  email: string;
  displayName: string | null;
  emailVerified: boolean;
  githubLinked: boolean;
  hasPassword: boolean;
  avatarVersion: string | null;
};

function accountInitials(account: WorkspaceAccount) {
  const name = account.displayName?.trim();
  const words = name?.split(/\s+/) ?? [];
  const initials = words.length > 1
    ? [words[0], words[words.length - 1]].map((word) => Array.from(word)[0])
    : Array.from(name || account.email.split("@")[0]).slice(0, 2);
  return initials.join("").toUpperCase();
}

export function AccountAvatar({ account, className }: { account: WorkspaceAccount; className?: string }) {
  const [unavailable, setUnavailable] = useState<string | null>(null);
  const version = account.avatarVersion;
  return (
    <span className={className ? `account-avatar ${className}` : "account-avatar"} aria-hidden="true">
      {accountInitials(account)}
      {version && version !== unavailable && (
        <img key={version} src={`/v1/auth/account/avatar?v=${encodeURIComponent(version)}`}
          alt="" onError={() => setUnavailable(version)} />
      )}
    </span>
  );
}

type AccountUpdate = Partial<Pick<WorkspaceAccount, "displayName" | "avatarVersion">>;

const paths = {
  assistant: "M2 3h14v9H8l-4 3v-3H2zM5 7h3m2 0h3",
  contract: "M2 4h5v4H2zM11 10h5v4h-5zM7 6h3v6h1",
  evaluation: "M3 3v12h12M6 11l3-3 2 2 4-5",
  hotspots: "M2 13h3M7 13h3m2 0h4M2 9h3M7 9h3m2 0h4M2 5h3M7 5h3m2 0h4",
  search: "M12 12l4 4M13 8a5 5 0 1 1-10 0 5 5 0 0 1 10 0",
  review: "M3 3h7v4H3zM8 11h7v4H8zM5 7v6h3",
  index: "M2 4h14M2 9h11M2 14h8",
  home: "M2 8l7-6 7 6v8H2zM7 16v-5h4v5",
  folder: "M2 5h5l2 2h7v8H2z",
  settings: "M2 4h14M2 9h14M2 14h14M6 2v4M12 7v4M8 12v4",
  branch: "M5 5v8m8-8v2a4 4 0 0 1-4 4H5M3 3a2 2 0 1 0 4 0 2 2 0 1 0-4 0m8 0a2 2 0 1 0 4 0 2 2 0 1 0-4 0M3 15a2 2 0 1 0 4 0 2 2 0 1 0-4 0",
  plus: "M9 3v12M3 9h12",
  check: "m3 9 4 4 8-8",
  lock: "M4 8h10v8H4zM6 8V5a3 3 0 0 1 6 0v3",
  logout: "M7 3H3v12h4m2-6h7m-3-3 3 3-3 3",
};

export function WorkspaceIcon({ name }: { name: keyof typeof paths }) {
  return (
    <svg aria-hidden="true" width="18" height="18" viewBox="0 0 18 18" fill="none">
      <path d={paths[name]} stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

type SessionState = { kind: "loading" } | { kind: "error" } | { kind: "ready"; account: WorkspaceAccount };

export function WorkspacePage({ page, navigation, children }: {
  page: "home" | "account" | "overview" | "indexing" | "map" | "graph" | "review" | "search" | "source" | "assistant" | "evaluation" | "hotspots" | "api-impact";
  navigation?: ReactNode;
  children: (account: WorkspaceAccount, updateAccount: (update: AccountUpdate) => void) => ReactNode;
}) {
  const [session, setSession] = useState<SessionState>({ kind: "loading" });
  const [attempt, setAttempt] = useState(0);
  const [signingOut, setSigningOut] = useState(false);
  const [signOutError, setSignOutError] = useState("");

  useEffect(() => {
    const request = new AbortController();
    async function load() {
      try {
        const response = await fetch("/v1/auth/session", { signal: request.signal, cache: "no-store" });
        if (request.signal.aborted) return;
        if (response.status === 401) {
          navigate("/login", true);
          return;
        }
        if (!response.ok) throw new Error("Session unavailable");
        const account: WorkspaceAccount = await response.json();
        if (!request.signal.aborted) setSession({ kind: "ready", account });
      } catch {
        if (!request.signal.aborted) setSession({ kind: "error" });
      }
    }
    void load();
    return () => request.abort();
  }, [attempt]);

  async function signOut() {
    setSigningOut(true);
    setSignOutError("");
    try {
      const response = await postWithCsrf("/v1/auth/logout");
      if (!response.ok && response.status !== 401) throw new Error("Sign-out failed");
      navigate("/login", true);
    } catch {
      setSignOutError("Could not sign out. Try again.");
      setSigningOut(false);
    }
  }

  return (
    <div className="workspace-page">
      <a className="skip" href="#workspace-main">Skip to content</a>
      <header className="workspace-header">
        <a className="workspace-brand" href="/workspace">
          <ThemeWordmark />
        </a>
        <span className="connect-workspace">{page === "account" ? "Account settings" : "Workspace"}</span>
        <ThemePicker />
        {session.kind === "ready" && (
          <a className="workspace-avatar" href="/account" aria-label="Account settings" title={session.account.email}>
            <AccountAvatar account={session.account} />
          </a>
        )}
      </header>

      {session.kind === "ready" ? (
        <div className="workspace-layout">
          {navigation ?? <nav className="workspace-nav" aria-label="Workspace navigation">
            <div className="workspace-nav-group">
              <p>Workspace</p>
              <a href="/workspace" aria-current={page === "home" ? "page" : undefined}><WorkspaceIcon name="home" />Workspace home</a>
              <a href={page === "home" ? "#repositories" : "/workspace#repositories"}><WorkspaceIcon name="folder" />Repositories</a>
            </div>
            <div className="workspace-nav-group workspace-preferences">
              <p>Preferences</p>
              <a href="/account" aria-current={page === "account" ? "page" : undefined}><WorkspaceIcon name="settings" />Account settings</a>
            </div>
            <div className="workspace-sign-out">
              <button type="button" onClick={signOut} disabled={signingOut} aria-busy={signingOut}>
                <WorkspaceIcon name="logout" />{signingOut ? "Signing out…" : "Sign out"}
              </button>
              {signOutError && <p role="alert">{signOutError}</p>}
            </div>
          </nav>}

          <main id="workspace-main" tabIndex={-1} className={page === "account" ? "workspace-content account-content" : "workspace-content"}>
            {children(session.account, (update) => {
              setSession((current) => current.kind === "ready"
                ? { kind: "ready", account: { ...current.account, ...update } }
                : current);
            })}
          </main>
        </div>
      ) : (
        <main id="workspace-main" tabIndex={-1} className="workspace-content workspace-session-feedback">
          {session.kind === "loading" ? <LoadingStatus>Loading workspace…</LoadingStatus> : (
            <>
              <p role="alert">Could not load your workspace. Try again.</p>
              <button type="button" className="button" onClick={() => {
                setSession({ kind: "loading" });
                setAttempt((value) => value + 1);
              }}>Retry</button>
            </>
          )}
        </main>
      )}
    </div>
  );
}
