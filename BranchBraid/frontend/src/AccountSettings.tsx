import { useState, type FormEvent } from "react";
import { postWithCsrf } from "./auth-request";
import { passwordRequirements } from "./password-requirements";
import { WorkspaceIcon, WorkspacePage, type WorkspaceAccount } from "./WorkspacePage";
import { BillingSettings } from "./BillingSettings";
import { ProfilePhoto } from "./ProfilePhoto";
import "./account-settings.css";

type Feedback = { message: string; error?: boolean };

function AccountFeedback({ feedback }: { feedback: Feedback | null }) {
  return feedback && <p className="account-feedback" role={feedback.error ? "alert" : "status"}>{feedback.message}</p>;
}

function Profile({ account, updateDisplayName, updateAvatar }: {
  account: WorkspaceAccount;
  updateDisplayName: (name: string) => void;
  updateAvatar: (version: string | null) => void;
}) {
  const [name, setName] = useState(account.displayName ?? "");
  const [saving, setSaving] = useState(false);
  const [feedback, setFeedback] = useState<Feedback | null>(null);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const displayName = name.trim();
    setFeedback(null);
    setSaving(true);
    try {
      const response = await postWithCsrf("/v1/auth/account/profile", new URLSearchParams({ displayName }));
      if (response.status === 401) {
        window.location.replace("/login");
        return;
      }
      if (!response.ok) throw new Error("Profile could not be saved");
      setName(displayName);
      updateDisplayName(displayName);
      setFeedback({ message: "Profile saved." });
    } catch {
      setFeedback({ message: "Could not save your profile. Try again.", error: true });
    } finally {
      setSaving(false);
    }
  }

  return (
    <section className="account-card account-profile" aria-labelledby="account-profile-heading">
      <h2 id="account-profile-heading">Profile</h2>
      <p>Your BranchBraid account details.</p>
      <ProfilePhoto account={account} onChange={updateAvatar} />
      <form className="account-profile-form" onSubmit={save}>
        <label>
          Display name
          <input name="displayName" autoComplete="nickname" maxLength={80}
            placeholder="Enter your name" value={name} disabled={saving}
            onChange={(event) => {
              setName(event.currentTarget.value);
              setFeedback(null);
            }} />
        </label>
        <div className="account-email-field">
          <label htmlFor="settings-email">Email address</label>
          <div className="account-email-value">
            <input id="settings-email" type="email" autoComplete="email" value={account.email} readOnly
              aria-describedby={account.emailVerified ? "settings-email-verified" : undefined} />
            {account.emailVerified && (
              <span className="account-badge" id="settings-email-verified"><WorkspaceIcon name="check" />Verified</span>
            )}
          </div>
        </div>
        <button type="submit" className="button account-save" disabled={saving || name.trim() === (account.displayName ?? "")} aria-busy={saving}>
          {saving ? "Saving…" : "Save changes"}
        </button>
      </form>
      <AccountFeedback feedback={feedback} />
    </section>
  );
}

function githubFeedback(linked: boolean): Feedback | null {
  switch (new URLSearchParams(window.location.search).get("github")) {
    case "linked": return linked ? { message: "GitHub account linked." } : null;
    case "cancelled": return { message: "GitHub authorization was cancelled.", error: true };
    case "link-conflict": return { message: "This GitHub account is already linked to another BranchBraid account.", error: true };
    case "error": return { message: "Could not link GitHub. Try again.", error: true };
    default: return null;
  }
}

function GitHubConnection({ linked }: { linked: boolean }) {
  const [connecting, setConnecting] = useState(false);
  const [feedback, setFeedback] = useState(() => githubFeedback(linked));

  async function connect() {
    setConnecting(true);
    setFeedback(null);
    try {
      const response = await postWithCsrf("/v1/github/link");
      if (response.status === 401) {
        window.location.replace("/login");
        return;
      }
      if (response.ok) {
        const { url } = await response.json();
        window.location.assign(url);
        return;
      }
      setFeedback({ message: response.status === 503 ? "GitHub is temporarily unavailable." : "Could not link GitHub. Try again.", error: true });
    } catch {
      setFeedback({ message: "Could not reach BranchBraid. Try again.", error: true });
    }
    setConnecting(false);
  }

  return (
    <section className="account-card account-connection" aria-labelledby="settings-github-heading">
      <div className="account-card-row">
        <span className="account-icon"><WorkspaceIcon name="branch" /></span>
        <div className="account-card-copy">
          <h2 id="settings-github-heading">GitHub connection</h2>
          <p>{linked ? "GitHub is linked for sign-in and repository access." : "Link your GitHub account to sign in with GitHub."}</p>
        </div>
        <div className="account-card-actions">
          <span className={linked ? "account-badge" : "account-badge account-badge-offline"}>{linked ? "Connected" : "Not linked"}</span>
          {linked ? (
            <a className="button account-secondary" href="https://github.com/settings/installations" target="_blank" rel="noreferrer">Manage on GitHub</a>
          ) : (
            <button type="button" className="button account-secondary" onClick={connect} disabled={connecting} aria-busy={connecting}>
              {connecting ? "Opening GitHub…" : "Link GitHub account"}
            </button>
          )}
        </div>
      </div>
      <AccountFeedback feedback={feedback} />
    </section>
  );
}

function PasswordSettings({ hasPassword }: { hasPassword: boolean }) {
  const [expanded, setExpanded] = useState(false);
  const [saving, setSaving] = useState(false);
  const [password, setPassword] = useState("");
  const [feedback, setFeedback] = useState<Feedback | null>(null);
  const rules = passwordRequirements(password);

  async function changePassword(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setFeedback(null);
    const formData = new FormData(event.currentTarget);
    const currentPassword = String(formData.get("currentPassword"));
    const passwordConfirmation = String(formData.get("passwordConfirmation"));
    if (!rules.every((rule) => rule.met) || password !== passwordConfirmation || currentPassword === password) {
      setFeedback({ message: "Choose a different password that meets the rules and matches your confirmation.", error: true });
      return;
    }
    setSaving(true);
    try {
      const response = await postWithCsrf("/v1/auth/account/password",
        new URLSearchParams({ currentPassword, password, passwordConfirmation }));
      if (response.status === 401) {
        window.location.replace("/login");
        return;
      }
      if (!response.ok) {
        setFeedback({ message: response.status === 422 ? "Your current password is incorrect." : "Could not change your password. Try again.", error: true });
        return;
      }
      setPassword("");
      setExpanded(false);
      setFeedback({ message: "Password changed." });
    } catch {
      setFeedback({ message: "Could not reach BranchBraid. Try again.", error: true });
    } finally {
      setSaving(false);
    }
  }

  return (
    <section className="account-card account-security" aria-labelledby="account-password-heading">
      <div className="account-card-row">
        <span className="account-icon"><WorkspaceIcon name="lock" /></span>
        <div className="account-card-copy">
          <h2 id="account-password-heading">Password</h2>
          <p>{hasPassword ? "Change the password you use to sign in with email." : "This account signs in with GitHub."}</p>
        </div>
        {hasPassword && (
          <button type="button" className="button account-secondary" aria-expanded={expanded}
            aria-controls={expanded ? "account-password-form" : undefined} disabled={saving}
            onClick={() => {
              setExpanded(!expanded);
              setPassword("");
              setFeedback(null);
            }}>{expanded ? "Cancel" : "Change password"}</button>
        )}
      </div>
      {expanded && (
        <form className="account-password-form" id="account-password-form" onSubmit={changePassword}>
          <div className="account-password-fields">
            <label>Current password
              <input name="currentPassword" type="password" autoComplete="current-password" maxLength={256} required />
            </label>
            <label>New password
              <input name="password" type="password" autoComplete="new-password" maxLength={256}
                aria-describedby="account-password-rules" value={password}
                onChange={(event) => setPassword(event.currentTarget.value)} required />
            </label>
            <label>Confirm new password
              <input name="passwordConfirmation" type="password" autoComplete="new-password" maxLength={256} required />
            </label>
          </div>
          <ul className="account-password-rules" id="account-password-rules">
            {rules.map(({ label, met }) => <li key={label} data-met={met}>{met ? "✓ " : "○ "}{label}</li>)}
          </ul>
          <button type="submit" className="button account-save" disabled={saving} aria-busy={saving}>{saving ? "Saving…" : "Update password"}</button>
        </form>
      )}
      <AccountFeedback feedback={feedback} />
    </section>
  );
}

export function AccountSettings() {
  return (
    <WorkspacePage page="account">
      {(account, updateAccount) => (
        <>
          <div className="page-heading">
            <h1>Account settings</h1>
            <p className="workspace-intro">Manage your profile, GitHub connection, and sign-in options.</p>
          </div>
          <div className="account-sections">
            <Profile account={account}
            updateDisplayName={(name) => updateAccount({ displayName: name || null })}
            updateAvatar={(avatarVersion) => updateAccount({ avatarVersion })} />
            <GitHubConnection linked={account.githubLinked} />
            <BillingSettings />
            <PasswordSettings hasPassword={account.hasPassword} />
          </div>
        </>
      )}
    </WorkspacePage>
  );
}
