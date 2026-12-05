import { ApiImpactPage } from "./ApiImpactPage";
import { RepositoryAssistant } from "./RepositoryAssistant";
import { HotspotTrends, ModelEvaluation } from "./RepositoryAnalytics";
import { SourceEvidence } from "./SourceEvidence";
import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { appPath, useAppRoute } from "./navigation";
import { ProductStory } from "./ProductStory";
import { AuthPage, VerifyEmailPage } from "./AuthPage";
import { ConnectRepository } from "./ConnectRepository";
import { CodeSearch } from "./CodeSearch";
import { ChangeReview } from "./ChangeReview";
import { RepositoryOverview } from "./RepositoryOverview";
import { RepositoryMap } from "./RepositoryMap";
import { IndexingPage } from "./IndexingPage";
import { WorkspaceHome } from "./WorkspaceHome";
import { ThemePicker, ThemeWordmark } from "./theme";
import { AccountSettings } from "./AccountSettings";
import "./style.css";
import "./motion.css";

const modules = [
  { file: "auth/session.py", symbol: "validate_session", line: 18 },
  { file: "auth/tokens.py", symbol: "decode_token", line: 16 },
];
const steps = [
  [
    "Index the repository",
    "Connect a branch and map its files, symbols, and imports at a fixed commit.",
  ],
  [
    "Follow a dependency",
    "Inspect a graph edge and jump straight to the source lines that establish it.",
  ],
  [
    "Review a change",
    "Follow likely effects through imports and see which tests to inspect.",
  ],
];
function Brand() {
  return (
    <a href="#top" aria-label="BranchBraid home">
      <ThemeWordmark className="brand" />
    </a>
  );
}

function Landing() {
  const dialog = useRef<HTMLDialogElement>(null);
  const [selected, setSelected] = useState(0);
  const evidence = modules[selected];
  function inspect(index: number) {
    setSelected(index);
    dialog.current?.showModal();
  }
  return (
    <div className="page" id="top">
      <a className="skip" href="#main">
        Skip to content
      </a>
      <header>
        <Brand />
        <nav aria-label="Main navigation">
          <a className="product" href="#product">
            Product
          </a>
          <a href="/login">
            Log in
          </a>
          <a
            className="button"
            href="/register"
          >
            Create workspace
          </a>
          <ThemePicker />
        </nav>
      </header>
      <main id="main">
        <section className="hero">
          <div className="hero-copy">
            <h1>
              See what a code change touches.
            </h1>
            <p className="intro">
              Connect a repository, follow its dependencies, and review the exact lines a change could affect across branches and repositories.
            </p>
            <div className="actions">
              <a
                className="button lime"
                href="/register"
              >
                Create workspace
              </a>
              <button className="link" onClick={() => inspect(0)}>
                Inspect sample import
              </button>
            </div>
          </div>
          <div className="trace">
            <div className="trace-head">
              <span>Import trace</span>
              <span className="pill">2 edges</span>
            </div>
            <div className="map">
              <svg
                viewBox="0 0 100 100"
                preserveAspectRatio="none"
                aria-hidden="true"
              >
                <path d="M37 50H46Q48 50 48 46V29Q48 25 51 25H57 M46 50Q48 50 48 54V71Q48 75 51 75H57" />
              </svg>
              <span className="source">api/routes.py</span>
              {modules.map((m, i) => (
                <button
                  key={m.file}
                  className={"target t" + i}
                  onClick={() => inspect(i)}
                  aria-label={"Inspect import of " + m.file}
                >
                  {m.file}
                </button>
              ))}
            </div>
            <div className="commit">Sample snapshot / main @ 7ac91e2</div>
          </div>
        </section>
        <section className="workflow" id="product">
          <h2>From a commit to a review plan</h2>
          <ol>
            {steps.map(([title, body], i) => (
              <li key={title}>
                <span className="number">0{i + 1}</span>
                <h3>{title}</h3>
                <p>{body}</p>
              </li>
            ))}
          </ol>
        </section>
        <ProductStory onInspect={() => inspect(0)} />
      </main>
      <footer>
        <Brand />
        <a href="#product">Explore the workflow</a>
      </footer>
      <dialog ref={dialog} aria-labelledby="evidence-title">
        <div className="dialog-head">
          <span className="number">Sample snapshot · 7ac91e2</span>
          <form method="dialog">
            <button autoFocus>Close</button>
          </form>
        </div>
        <h2 id="evidence-title">Import evidence</h2>
        <p>
          The route handler imports <code>{evidence.symbol}</code> from{" "}
          <code>{evidence.file}</code>.
        </p>
        <div className="choices">
          {modules.map((m, i) => (
            <button
              key={m.file}
              aria-pressed={i === selected}
              onClick={() => setSelected(i)}
            >
              {m.file}
            </button>
          ))}
        </div>
        <pre>
          <code>
            {"api/routes.py · line " +
              evidence.line +
              "\n\nfrom " +
              evidence.file.replace(".py", "").replace("/", ".") +
              " import " +
              evidence.symbol}
          </code>
        </pre>
      </dialog>
    </div>
  );
}
function Page({ path }: { path: string }) {
  if (path === "/workspace") return <WorkspaceHome />;
  if (path === "/account") return <AccountSettings />;
  if (path === "/source-evidence") return <SourceEvidence />;
  if (path === "/assistant") return <RepositoryAssistant />;
  if (path === "/api-impact") return <ApiImpactPage />;
  if (path === "/evaluation") return <ModelEvaluation />;
  if (path === "/hotspots") return <HotspotTrends />;
  if (path === "/code-search") return <CodeSearch />;
  if (path === "/change-review") return <ChangeReview />;
  if (path === "/overview") return <RepositoryOverview />;
  if (path === "/repository-map") return <RepositoryMap />;
  if (path === "/indexing") return <IndexingPage />;
  if (path === "/connect-repository") return <ConnectRepository />;
  if (path === "/verify-email") return <VerifyEmailPage />;
  if (path === "/login" || path === "/register") {
    return <AuthPage registering={path === "/register"} />;
  }
  return <Landing />;
}

const pageTitles: Record<string, string> = {
  "/workspace": "Workspace",
  "/account": "Account settings",
  "/connect-repository": "Connect a repository",
  "/indexing": "Repository indexing",
  "/overview": "Repository overview",
  "/repository-map": "Repository map",
  "/change-review": "Change review",
  "/source-evidence": "Source evidence",
  "/assistant": "Assistant",
  "/api-impact": "Cross-repository impact",
  "/evaluation": "Model evaluation",
  "/hotspots": "Hotspot trends",
  "/code-search": "Code search",
  "/login": "Log in",
  "/register": "Create a workspace",
  "/verify-email": "Verify your email",
};

function App() {
  const route = useAppRoute();
  const path = appPath(window.location.pathname);
  const title = path === "/repository-map" && new URLSearchParams(window.location.search).get("view") === "graph"
    ? "Graph Explorer"
    : pageTitles[path];

  useEffect(() => {
    document.title = title ? `${title} | BranchBraid` : "BranchBraid";
  }, [title]);

  return <div key={route} className="route-content"><Page path={path} /></div>;
}

createRoot(document.getElementById("root")!).render(<App />);
