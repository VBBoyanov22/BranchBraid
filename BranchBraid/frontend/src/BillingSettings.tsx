import { useEffect, useRef, useState } from "react";
import { postWithCsrf } from "./auth-request";
import { LoadingStatus } from "./LoadingStatus";
import { WorkspaceIcon } from "./WorkspacePage";

type PlanStatus = {
  plan: "free" | "trial" | "subscribed";
  trialEndsAt: string;
  paidUntil: string | null;
  checkoutAvailable: boolean;
  portalAvailable: boolean;
};

const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "long", timeStyle: "short" });

function PlanDate({ date }: { date: string }) {
  return <time dateTime={date}>{dateFormat.format(new Date(date))}</time>;
}

export function BillingSettings() {
  const section = useRef<HTMLElement>(null);
  const [status, setStatus] = useState<PlanStatus | null>(null);
  const [error, setError] = useState("");
  const [action, setAction] = useState<"checkout" | "portal" | null>(null);
  const [retry, setRetry] = useState(0);
  const [checking, setChecking] = useState(() => new URLSearchParams(location.search).get("billing") === "checkout");

  useEffect(() => {
    if (location.hash === "#billing") section.current?.scrollIntoView();
  }, []);

  useEffect(() => {
    const request = new AbortController();
    let pendingTimer: number | undefined;
    async function load(remaining: number) {
      try {
        const response = await fetch("/v1/billing", { signal: request.signal, cache: "no-store" });
        if (request.signal.aborted) return;
        if (response.status === 401) {
          window.location.replace("/login");
          return;
        }
        if (!response.ok) throw new Error("Cannot load plan");
        const plan: PlanStatus = await response.json();
        if (request.signal.aborted) return;
        setStatus(plan);
        if (remaining > 0 && plan.plan !== "subscribed") {
          pendingTimer = window.setTimeout(() => void load(remaining - 1), 2000);
        } else {
          setChecking(false);
        }
      } catch {
        if (!request.signal.aborted) {
          setError("Could not load your plan. Try again.");
          setChecking(false);
        }
      }
    }
    const afterCheckout = new URLSearchParams(location.search).get("billing") === "checkout";
    void load(afterCheckout ? 5 : 0);
    return () => {
      request.abort();
      window.clearTimeout(pendingTimer);
    };
  }, [retry]);

  async function openBilling(next: "checkout" | "portal") {
    setError("");
    setAction(next);
    try {
      const response = await postWithCsrf("/v1/billing/" + next);
      if (response.status === 401) {
        window.location.replace("/login");
        return;
      }
      if (!response.ok) throw new Error("Cannot open billing");
      const { url } = await response.json();
      window.location.assign(url);
    } catch {
      setError("Could not open Stripe. Try again.");
      setAction(null);
    }
  }

  return (
    <section className="account-card" id="billing" ref={section} aria-labelledby="billing-heading">
      <div className="account-card-row">
        <span className="account-icon"><WorkspaceIcon name="lock" /></span>
        <div className="account-card-copy">
          <h2 id="billing-heading">Plans and billing</h2>
          {status?.plan === "trial" && <p>Private repository trial ends on <PlanDate date={status.trialEndsAt} />. No automatic charge.</p>}
          {status?.plan === "subscribed" && status.paidUntil && <p>Private repository access is paid through <PlanDate date={status.paidUntil} />.</p>}
          {status?.plan === "free" && <p>Public repositories are free. Subscribe for access to private repositories.</p>}
          {!status && !error && <LoadingStatus>Loading your plan…</LoadingStatus>}
        </div>
        {status && (
          <div className="account-card-actions">
            <span className="account-badge">{status.plan === "trial" ? "Free trial" : status.plan === "subscribed" ? "Private plan" : "Free plan"}</span>
            {status.checkoutAvailable && status.plan !== "subscribed" && (
              <button type="button" className="button account-secondary" disabled={action !== null} onClick={() => openBilling("checkout")}>
                {action === "checkout" ? "Opening Stripe…" : "Subscribe"}
              </button>
            )}
            {status.portalAvailable && (
              <button type="button" className="button account-secondary" disabled={action !== null} onClick={() => openBilling("portal")}>
                {action === "portal" ? "Opening Stripe…" : "Manage billing"}
              </button>
            )}
          </div>
        )}
      </div>
      {status && !status.checkoutAvailable && <p>Checkout is currently unavailable.</p>}
      {checking && <LoadingStatus>Waiting for subscription confirmation…</LoadingStatus>}
      {!checking && status && status.plan !== "subscribed" && new URLSearchParams(location.search).get("billing") === "checkout" && (
        <p role="status">Your subscription is awaiting confirmation. <button className="repository-text-action" type="button" onClick={() => {
          setChecking(true);
          setError("");
          setRetry((value) => value + 1);
        }}>Check again</button></p>
      )}
      {error && <p className="account-feedback" role="alert">{error} {!status && (
        <button className="repository-text-action" type="button" onClick={() => {
          setError("");
          setRetry((value) => value + 1);
        }}>Retry</button>
      )}</p>}
    </section>
  );
}
