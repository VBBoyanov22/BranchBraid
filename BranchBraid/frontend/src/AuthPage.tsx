import { navigate } from "./navigation";
import { useEffect, useState, type FormEvent } from "react";
import "@fontsource/ibm-plex-mono/latin-400.css";
import { RegistrationCaptcha } from "./RegistrationCaptcha";
import { postWithCsrf } from "./auth-request";
import { ThemePicker } from "./theme";
import { LoadingStatus } from "./LoadingStatus";
import { passwordRequirements } from "./password-requirements";
import "./auth.css";

const githubMessages: Partial<Record<string, string>> = {
  cancelled: "GitHub authorization was cancelled. You can try again.",
  error: "Could not complete GitHub authorization. Try again.",
  "email-permission": "BranchBraid needs GitHub’s read-only email permission to create your account.",
  "email-required": "Verify your primary email on GitHub, then try again.",
  "account-exists": "A BranchBraid account already uses this email. Log in with your password, then choose Link GitHub account.",
};
const auth = "/v1/auth";

function AuthBrandPanel() {
  return (
    <aside className="auth-brand-panel">
      <a href="/" aria-label="BranchBraid home" className="auth-brand">
        <img src="/branchbraid-on-dark.svg" width="378" height="68" alt="BranchBraid" />
      </a>
      <div className="auth-brand-story">
        <h2>Every edge has{" "}<br />a source.</h2>
        <figure className="auth-trace" aria-label="Dependency trace: api/routes.py imports auth/session.py and auth/tokens.py">
          <figcaption className="auth-trace-caption">
            <span>Dependency trace</span><span className="pill">2 edges</span>
          </figcaption>
          <div className="auth-graph" aria-hidden="true">
            <svg viewBox="0 0 504 316" preserveAspectRatio="none">
              <path d="M155 153H172Q182 153 182 143V102Q182 92 192 92H236M155 153H172Q182 153 182 163V210Q182 220 192 220H236" />
            </svg>
            <code className="auth-node auth-node-source">api/routes.py</code>
            <code className="auth-node auth-node-session">auth/session.py</code>
            <code className="auth-node auth-node-tokens">auth/tokens.py</code>
          </div>
          <span className="auth-trace-commit">Sample snapshot / main @ 7ac91e2</span>
        </figure>
      </div>
    </aside>
  );
}

async function post(action: string, data?: URLSearchParams) {
  return postWithCsrf(auth + "/" + action, data);
}

export function AuthPage({ registering }: { registering: boolean }) {
  const [error, setError] = useState(() => {
    const outcome = new URLSearchParams(window.location.search).get("github") ?? "";
    return Object.hasOwn(githubMessages, outcome) ? githubMessages[outcome] ?? "" : "";
  });
  const [pending, setPending] = useState<"form" | "github" | null>(null);
  const [notice, setNotice] = useState("");
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [showRules, setShowRules] = useState(false);
  const [siteKey, setSiteKey] = useState<string | null>(null);
  const [captchaToken, setCaptchaToken] = useState("");
  const [captchaFailed, setCaptchaFailed] = useState(false);
  const [captchaVersion, setCaptchaVersion] = useState(0);
  const [emailSent, setEmailSent] = useState(false);
  const passwordRules = passwordRequirements(password);
  const passwordValid = passwordRules.every(({ met }) => met);
  const passwordsMatch = password.length > 0 && password === confirmation;

  useEffect(() => {
    const controller = new AbortController();
    fetch(auth + "/session", { signal: controller.signal, cache: "no-store" })
      .then((response) => {
        if (response.ok && !controller.signal.aborted) navigate("/workspace", true);
      })
      .catch(() => undefined);
    return () => controller.abort();
  }, []);

  useEffect(() => {
    if (!registering) return;
    const request = new AbortController();
    fetch(auth + "/registration-config", { signal: request.signal })
      .then(async (response) => response.ok ? (await response.json()).captchaSiteKey : "")
      .then((key) => { if (!request.signal.aborted) setSiteKey(key || ""); })
      .catch(() => { if (!request.signal.aborted) setSiteKey(""); });
    return () => request.abort();
  }, [registering]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const credentials = new URLSearchParams({
      email: String(data.get("email")),
      password: String(data.get("password")),
    });
    setError("");
    setNotice("");
    if (registering) {
      setShowRules(true);
      if (!passwordValid || !passwordsMatch) {
        setError("Check the password requirements and make sure both entries match.");
        return;
      }
      if (!captchaToken) {
        setError("Complete the CAPTCHA before creating your workspace.");
        return;
      }
      credentials.set("passwordConfirmation", confirmation);
      credentials.set("captchaToken", captchaToken);
    }
    setPending("form");
    try {
      if (registering) {
        const registration = await post("register", credentials);
        if (!registration.ok) {
          setError(registration.status === 422
            ? "The CAPTCHA could not be verified. Complete the new challenge."
            : registration.status === 400
              ? "Check your email address, password requirements, and confirmation."
              : "Could not send the verification email. Try again.");
          return;
        }
        form.reset();
        setPassword("");
        setConfirmation("");
        setEmailSent(true);
        return;
      }
      const login = await post("login", credentials);
      if (!login.ok) {
        setError(login.status === 401 ? "Check your email and password. New accounts must verify their email before signing in." : "Could not log in. Try again.");
        return;
      }
      navigate("/workspace", true);
    } catch {
      setError("Could not reach BranchBraid. Try again.");
    } finally {
      setPending(null);
      if (registering) {
        setCaptchaToken("");
        setCaptchaVersion((version) => version + 1);
      }
    }
  }

  async function continueWithGitHub() {
    setPending("github");
    setError("");
    try {
      const result = await postWithCsrf("/v1/github/sign-in", new URLSearchParams({ registering: String(registering) }));
      if (result.status === 503) {
        setError("GitHub is unavailable until the BranchBraid GitHub App is configured.");
      } else if (result.ok) {
        const { url } = await result.json();
        window.location.assign(url);
        return;
      } else {
        setError("Could not start GitHub authorization. Refresh and try again.");
      }
    } catch {
      setError("Could not reach BranchBraid. Try again.");
    }
    setPending(null);
  }

  return (
    <main className="auth-page">
      <AuthBrandPanel />

      <section className="auth-content" aria-labelledby="auth-heading" key={emailSent ? "email-sent" : "form"}>
        <ThemePicker />
        {emailSent ? (
          <>
            <h1 id="auth-heading">Check your inbox</h1>
            <p>If this address can be registered, you’ll receive a verification link. Open it before logging in.</p>
            <p className="auth-alternate"><a href="/login">Back to log in</a><a href="/register">Register again</a></p>
          </>
        ) : (
          <>
            <h1 id="auth-heading">{registering ? "Create your workspace" : "Welcome back"}</h1>
            <p>{registering ? "Start with a repository you want to understand." : "Log in to your BranchBraid workspace."}</p>
            <button type="button" className="auth-github" onClick={continueWithGitHub}
              disabled={pending !== null} aria-busy={pending === "github"}>
              <img src="/github-mark.svg" width="18" height="18" alt="" />
              {pending === "github" ? "Opening GitHub…" : "Continue with GitHub"}
            </button>
            <div className="auth-divider"><span>or</span></div>
            <form className="auth-form" onSubmit={submit}>
              <label>Email address <input type="email" name="email" autoComplete="username" placeholder="you@example.com" required maxLength={254} /></label>
              <label>Password <input type="password" name="password" autoComplete={registering ? "new-password" : "current-password"} placeholder={registering ? "At least 12 characters" : "Enter your password"} required maxLength={registering ? 257 : 256}
                aria-describedby={registering && showRules ? "password-rules" : undefined}
                aria-invalid={registering && showRules && !passwordValid ? true : undefined}
                onChange={registering ? (event) => {
                  setPassword(event.currentTarget.value);
                  setShowRules(true);
                } : undefined} /></label>
              {registering && showRules && (
                <ul className="auth-rules" id="password-rules">
                  {passwordRules.map(({ label, met }) => (
                    <li key={label} data-met={met}>
                      {met ? "✓ " : "○ "}{label}
                    </li>
                  ))}
                </ul>
              )}
              {registering && (
                <>
                  <label className="auth-confirmation">Confirm password
                    <input type="password" name="passwordConfirmation" autoComplete="new-password" placeholder="Enter your password again" required maxLength={257}
                      aria-invalid={confirmation.length > 0 && !passwordsMatch ? true : undefined}
                      aria-describedby="password-match"
                      onChange={(event) => setConfirmation(event.currentTarget.value)} />
                  </label>
                  <p className="auth-match" id="password-match" data-met={passwordsMatch}>
                    {confirmation && (passwordsMatch ? "Passwords match." : "Passwords do not match.")}
                  </p>
                  <div className="auth-captcha">
                    {siteKey && <RegistrationCaptcha key={captchaVersion} siteKey={siteKey} onToken={setCaptchaToken} onError={setCaptchaFailed} />}
                    {siteKey === null && <LoadingStatus>Loading CAPTCHA…</LoadingStatus>}
                    {siteKey === "" && <p role="status">Registration is currently unavailable.</p>}
                    {captchaFailed && (
                      <button type="button" className="auth-recovery" onClick={() => {
                        setCaptchaFailed(false);
                        setCaptchaVersion((version) => version + 1);
                      }}>Retry CAPTCHA</button>
                    )}
                  </div>
                </>
              )}
              {!registering && (
                <button type="button" className="auth-recovery" onClick={() => setNotice("Password reset is currently unavailable.")}>
                  Forgot password?
                </button>
              )}
              <button type="submit" className="button" disabled={pending !== null || (registering && !siteKey)}
                aria-busy={pending === "form"}>
                {pending === "form" ? (registering ? "Creating workspace…" : "Logging in…") : registering ? "Create workspace" : "Log in"}
              </button>
            </form>
            <p className="auth-alternate">
              {registering ? "Already have a workspace?" : "New to BranchBraid?"}
              <a href={registering ? "/login" : "/register"}>{registering ? "Log in" : "Create a workspace"}</a>
            </p>
            <p className="auth-notice" role="status">{notice}</p>
          </>
        )}
        {error && <p className="auth-error" role="alert">{error}</p>}
      </section>
    </main>
  );
}

export function VerifyEmailPage() {
  const [token] = useState(() => window.location.hash.slice(1));
  const [status, setStatus] = useState<"ready" | "pending" | "verified" | "invalid" | "unavailable">(
    /^[A-Za-z0-9_-]{43}$/.test(token) ? "ready" : "invalid",
  );

  async function verifyEmail() {
    setStatus("pending");
    try {
      const response = await post("verify-email", new URLSearchParams({ token }));
      setStatus(response.ok ? "verified" : response.status === 400 ? "invalid" : "unavailable");
      if (response.ok || response.status === 400) {
        window.history.replaceState(null, "", "/verify-email");
      }
    } catch {
      setStatus("unavailable");
    }
  }

  return (
    <main className="auth-page">
      <AuthBrandPanel />
      <section className="auth-content" aria-labelledby="auth-heading">
        <ThemePicker />
        <h1 id="auth-heading">{status === "verified" ? "Email verified" : "Verify your email"}</h1>
        <p role="status">
          {status === "verified" ? "Your account is ready. You can now log in."
            : status === "invalid" ? "This link is invalid, expired, or already used."
            : status === "unavailable" ? "Verification is temporarily unavailable. Try again."
            : "Confirm this email to activate your BranchBraid account."}
        </p>
        {(status === "ready" || status === "pending" || status === "unavailable") && (
          <button type="button" className="button auth-verify" disabled={status === "pending"} aria-busy={status === "pending"} onClick={verifyEmail}>
            {status === "pending" ? "Verifying…" : "Verify email"}
          </button>
        )}
        <p className="auth-alternate"><a href="/login">Go to log in</a><a href="/register">Register again</a></p>
      </section>
    </main>
  );
}
