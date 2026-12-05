import { useState } from "react";
import "./product-story.css";

const changes = [
  {
    label: "API field rename",
    source: "session-api",
    change: "expires_at → expiresAt",
    affected: "session-client",
    file: "src/session.ts:4",
    evidence:
      "The client still reads session.expires_at. The proposed API response only has expiresAt.",
    test: "Session expiry parsing",
    sourceUrl: "https://github.com/VBBoyanov22/branchbraid-demo-session-client/blob/96f69bf9a5e8a198454141b03b93afda2c2b5296/src/session.ts#L4",
  },
  {
    label: "Validation change",
    source: "core-api",
    change: "validate_session()",
    affected: "core-api",
    file: "api/routes.py:18",
    evidence:
      "The route handler imports validate_session directly. A change to the validator can affect requests handled here.",
    test: "Expired session handling",
    sourceUrl: null,
  },
] as const;

const scores = [
  { method: "Direct imports", score: 38 },
  { method: "Historical co-changes", score: 52 },
  { method: "Combined ranking", score: 68 },
];

export function ProductStory({ onInspect }: { onInspect: () => void }) {
  const [selected, setSelected] = useState(0);
  const example = changes[selected];

  return (
    <div className="story">
      <section
        className="story-section story-grid"
        aria-labelledby="dependency-heading"
      >
        <div className="story-copy">
          <p className="number">Dependency graph</p>
          <h2 id="dependency-heading">Follow a change across repositories</h2>
          <p>
            Compare two OpenAPI snapshots to find client code that still reads
            a removed response field. Each match points to the exact line at the
            indexed commit.
          </p>
          <p>
            Switch examples to see how an API field rename differs from a direct
            import inside one repository.
          </p>
          <a className="story-link" href="https://github.com/VBBoyanov22/branchbraid-demo-session-api/pull/1">
            Open the demo pull request
          </a>
        </div>
        <div className="story-card impact-card">
          <div className="story-card-head">
            <h3>Trace a dependency</h3>
            <span className="number">{example.sourceUrl ? "Demo repository" : "Sample import"}</span>
          </div>
          <div
            className="example-switch"
            data-selected={selected}
            role="group"
            aria-label="Change example"
          >
            {changes.map(({ label }, index) => (
              <button
                type="button"
                key={label}
                aria-pressed={selected === index}
                onClick={() => setSelected(index)}
              >
                {label}
              </button>
            ))}
          </div>
          <div aria-live="polite">
            <div className="impact-graph" key={example.label}>
              <div>
                <small>Proposed change</small>
                <strong>{example.source}</strong>
                <code>{example.change}</code>
              </div>
              <span className="graph-edge" aria-hidden="true" />
              <div>
                <small>Affected code</small>
                <strong>{example.affected}</strong>
                <code>{example.file}</code>
              </div>
            </div>
            <p className="graph-evidence" key={example.label + "-evidence"}>
              {example.evidence}
              {" "}{example.sourceUrl ? <a href={example.sourceUrl}>View the source line</a> :
                <button type="button" className="repository-text-action" onClick={onInspect}>Inspect the import</button>}
            </p>
          </div>
        </div>
      </section>

      <section
        className="story-section review-section"
        aria-labelledby="review-heading"
      >
        <div className="story-copy">
          <p className="number">Pull request review</p>
          <h2 id="review-heading">Know what to inspect before you merge</h2>
          <p>
            Change Review shows changed files, import relationships from the
            indexed snapshot, and tests to inspect. Use the source links to check
            why a file appeared in the report.
          </p>
        </div>
        <div className="review-grid">
          <article>
            <span className="number">Inspect affected code</span>
            <h3>{example.file}</h3>
            <p>{example.evidence}</p>
          </article>
          <article>
            <span className="number">Choose a test</span>
            <h3>{example.test}</h3>
            <p>
              Start with the behavior touched by the change, then widen the test
              run as needed.
            </p>
          </article>
          <article>
            <span className="number">Check project history</span>
            <h3>Find related changes</h3>
            <p>
              Review earlier pull requests and CI results, when available, to
              understand how similar changes were tested.
            </p>
          </article>
        </div>
      </section>

      <section
        className="story-section story-grid evaluation-section"
        aria-labelledby="evaluation-heading"
      >
        <div className="story-copy">
          <p className="number">Model evaluation</p>
          <h2 id="evaluation-heading">Measure whether the ranking helps</h2>
          <p>
            Replay a past change by revealing one changed file and ranking the
            others using earlier history. Recall@5 measures how many of the
            hidden changed files appear in the first five suggestions.
          </p>
          <p>
            Compare the team’s combined ranking with simpler baselines on the
            same historical changes.
          </p>
        </div>
        <figure className="story-card score-card">
          <figcaption>
            <h3>Recall@5 by ranking method</h3>
            <p>Illustrative values for this preview</p>
          </figcaption>
          {scores.map(({ method, score }) => (
            <div className="score-row" key={method}>
              <div>
                <span>{method}</span>
                <strong>{score}%</strong>
              </div>
              <div className="score-track" aria-hidden="true">
                <div style={{ width: `${score}%` }} />
              </div>
            </div>
          ))}
          <div className="score-scale" aria-hidden="true">
            <span>0%</span>
            <span>50%</span>
            <span>100%</span>
          </div>
        </figure>
      </section>

      <section
        className="story-section story-faq"
        aria-labelledby="faq-heading"
      >
        <h2 id="faq-heading">Common questions</h2>
        <div>
          <details>
            <summary>What does BranchBraid index?</summary>
            <p>
              BranchBraid indexes eligible text files at a pinned commit. It
              extracts symbols in supported languages and resolves local Python,
              explicit Java, and static relative JavaScript and TypeScript imports.
            </p>
          </details>
          <details>
            <summary>Where does a recommendation come from?</summary>
            <p>
              Dependency evidence points to a source line at a known commit.
              Ranked suggestions can also use patterns from earlier changes,
              such as files that are often edited together.
            </p>
          </details>
          <details>
            <summary>Can I use it from my editor?</summary>
            <p>
              Pair a compatible coding assistant through MCP to search the
              indexed snapshot and trace the impact of a changed file from your editor.
            </p>
          </details>
        </div>
      </section>
    </div>
  );
}
