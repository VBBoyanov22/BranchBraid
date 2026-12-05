import { lazy, Suspense, useState } from "react";
import { LoadingStatus } from "./LoadingStatus";
import "./import-graph.css";

type Span = { start_line: number; end_line: number };
export type ImportEdge = { source: string; target: string; import: string; span: Span };

const ImportDiagram = lazy(() => import("./ImportDiagram"));

function RelationshipList({ edges, incoming, evidence, openFile }: {
  edges: ImportEdge[];
  incoming: boolean;
  evidence: (file: string, span?: Span) => string;
  openFile: (file: string) => void;
}) {
  const title = incoming ? "Files that import this file" : "Files this file imports";
  return (
    <section className="graph-relationships">
      <h3>{title}</h3>
      {edges.length === 0 ? <p>No resolved links in this direction.</p> : (
        <ul>
          {edges.slice(0, 40).map((edge, index) => {
            const neighbor = incoming ? edge.source : edge.target;
            return (
              <li key={index}>
                <details>
                  <summary><code>{neighbor}</code><span>Line {edge.span.start_line}</span></summary>
                  <div className="graph-relationship-detail">
                    <p><code>{edge.source}</code> imports <code>{edge.target}</code></p>
                    <div className="import-graph-reference"><code>{edge.import}</code></div>
                    <div className="import-graph-actions">
                      <a href={evidence(edge.source, edge.span)}>Inspect source evidence</a>
                      <button className="repository-text-action" type="button" onClick={() => openFile(neighbor)}>Explore this file</button>
                    </div>
                  </div>
                </details>
              </li>
            );
          })}
        </ul>
      )}
      {edges.length > 40 && <p>Showing the first 40 links.</p>}
    </section>
  );
}

export function ImportGraph({ file, incoming, outgoing, symbolCount, parseStatus, evidence, openFile, browseFiles }: {
  file: string;
  incoming: ImportEdge[];
  outgoing: ImportEdge[];
  symbolCount: number;
  parseStatus: string;
  evidence: (file: string, span?: Span) => string;
  openFile: (file: string) => void;
  browseFiles: () => void;
}) {
  const [diagramOpen, setDiagramOpen] = useState(false);
  const hasLinks = incoming.length > 0 || outgoing.length > 0;
  return (
    <div className="graph-summary">
      <dl className="graph-counts">
        <div><dt>Incoming import links</dt><dd>{incoming.length > 40 ? "40+" : incoming.length}</dd></div>
        <div><dt>Outgoing import links</dt><dd>{outgoing.length > 40 ? "40+" : outgoing.length}</dd></div>
        <div><dt><a href="#graph-symbols">Indexed symbols</a></dt><dd>{symbolCount > 80 ? "80+" : symbolCount}</dd></div>
      </dl>
      {hasLinks ? (
        <>
          <div className="graph-relationship-grid">
            <RelationshipList edges={incoming} incoming evidence={evidence} openFile={openFile} />
            <RelationshipList edges={outgoing} incoming={false} evidence={evidence} openFile={openFile} />
          </div>
          <details className="graph-diagram" onToggle={(event) => setDiagramOpen(event.currentTarget.open)}>
            <summary>Show dependency diagram</summary>
            {diagramOpen && (
              <Suspense fallback={<LoadingStatus>Loading dependency diagram…</LoadingStatus>}>
                <ImportDiagram file={file} incoming={incoming} outgoing={outgoing} evidence={evidence} openFile={openFile} />
              </Suspense>
            )}
          </details>
        </>
      ) : (
        <section className="graph-no-links">
          <h3>No resolved imports for this file</h3>
          <p>{parseStatus === "text_only" ? "This file was indexed as text, so structural analysis is unavailable."
            : parseStatus === "syntax_error" ? "The parser reported a syntax error while analyzing this file."
            : "The snapshot only shows direct imports resolved to files in this repository. External packages and unresolved imports are outside this graph."}</p>
          <button type="button" className="button repository-secondary" onClick={browseFiles}>Find another file</button>
        </section>
      )}
    </div>
  );
}
