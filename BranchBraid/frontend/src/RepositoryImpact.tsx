import { useState } from "react";

type Step = { source: string; target: string; line: number; reference: string };
type Trace = { path: string; steps: Step[]; test: boolean };
export type ImpactReport = {
  file: string | null;
  depth: number;
  suggestions: { path: string; direct: number }[];
  traces: Trace[];
  direct: number;
  indirect: number;
  tests: number;
};

export function RepositoryImpact({ report, select, evidence }: {
  report: ImpactReport;
  select: (file: string) => void;
  evidence: (step: Step) => string;
}) {
  const [testsOnly, setTestsOnly] = useState(false);
  const traces = testsOnly ? report.traces.filter((trace) => trace.test) : report.traces;
  const total = testsOnly ? report.tests : report.direct + report.indirect;
  return (
    <section className="indexing-card impact-panel" aria-labelledby="impact-title">
      <div className="impact-list-heading">
        <h2 id="impact-title">What could this change affect?</h2>
        <a href="#map-query">Find a different file</a>
      </div>
      <p className="impact-scope">Follows resolved imports in this snapshot up to {report.depth} steps. Other kinds of dependencies may be missing.</p>
      {!!report.suggestions.length && (
        <div className="impact-starters">
          <h3>Most directly imported files</h3>
          <ul>
            {report.suggestions.map((item) => (
              <li key={item.path}>
                <button type="button" aria-pressed={item.path === report.file} onClick={() => select(item.path)}>
                  <code>{item.path}</code><span>{item.direct} importing {item.direct === 1 ? "file" : "files"}</span>
                </button>
              </li>
            ))}
          </ul>
        </div>
      )}
      {!report.file ? <p>This snapshot has no resolved imports. Use file search to explore its indexed source.</p> : (
        <>
          <div className="impact-selection">
            <div>
              <h3>Inspect before changing</h3>
              <code>{report.file}</code>
            </div>
            <dl className="impact-counts">
              <div><dt>Direct</dt><dd>{report.direct}</dd></div>
              <div><dt>Indirect</dt><dd>{report.indirect}</dd></div>
              <div><dt>Related tests</dt><dd>{report.tests}</dd></div>
            </dl>
          </div>
          {report.direct + report.indirect === 0 ? (
            <p>No incoming import paths were found for this file. Pick another file above or use search.</p>
          ) : (
            <>
              <div className="impact-list-heading">
                <h3>Files to check</h3>
                {report.tests > 0 && (
                  <label><input type="checkbox" checked={testsOnly} onChange={(event) => setTestsOnly(event.target.checked)} /> Tests only</label>
                )}
              </div>
              <ul className="impact-results">
                {traces.map((trace) => (
                  <li key={trace.path}>
                    <details>
                      <summary>
                        <code>{trace.path}</code>
                        <span>{trace.steps.length === 1 ? "Direct import" : `${trace.steps.length} import steps`}{trace.test ? " · Test file" : ""}</span>
                      </summary>
                      <ol>
                        {trace.steps.map((step) => (
                          <li key={step.source}>
                            <a href={evidence(step)}><code>{step.source}:{step.line}</code></a>
                            <span> imports </span><code>{step.target}</code>
                          </li>
                        ))}
                      </ol>
                      <button type="button" className="repository-text-action" onClick={() => select(trace.path)}>Inspect this file</button>
                    </details>
                  </li>
                ))}
              </ul>
              {total > traces.length && <p className="impact-scope">Showing {traces.length} of {total} {testsOnly ? "test files" : "dependent files"}.</p>}
            </>
          )}
        </>
      )}
    </section>
  );
}
