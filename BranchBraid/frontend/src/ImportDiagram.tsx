import { memo, useMemo, useState } from "react";
import { Background, Controls, Handle, MarkerType, Position, ReactFlow, type Edge, type Node, type NodeProps } from "@xyflow/react";
import { scalePoint } from "d3-scale";
import "@xyflow/react/dist/style.css";
import type { ImportEdge } from "./ImportGraph";

type DiagramNode = Node<{
  path: string;
  role: "Imports selected file" | "Selected file" | "Imported by selected file";
  choose?: () => void;
  active?: boolean;
}, "importFile">;

const FileNode = memo(function FileNode({ data }: NodeProps<DiagramNode>) {
  const name = data.path.split("/").at(-1);
  const label = <><span>{data.role}</span><strong>{name}</strong></>;
  return (
    <div title={data.path}>
      {data.role !== "Imports selected file" && <Handle type="target" position={Position.Left} />}
      {data.choose ? (
        <button className="nodrag diagram-file" type="button" onClick={data.choose} aria-pressed={data.active}
          aria-label={`${data.role}: ${data.path}`}>{label}</button>
      ) : <div className="diagram-file diagram-center" aria-label={`Selected file: ${data.path}`}>{label}</div>}
      {data.role !== "Imported by selected file" && <Handle type="source" position={Position.Right} />}
    </div>
  );
});

const nodeTypes = { importFile: FileNode };
const diagramLimit = 5;

export default function ImportDiagram({ file, incoming, outgoing, evidence, openFile }: {
  file: string;
  incoming: ImportEdge[];
  outgoing: ImportEdge[];
  evidence: (path: string, span?: ImportEdge["span"]) => string;
  openFile: (path: string) => void;
}) {
  const [selected, setSelected] = useState(0);
  const imports = useMemo(() => [
    ...incoming.slice(0, 40).map((edge) => ({ edge, incoming: true })),
    ...outgoing.slice(0, 40).map((edge) => ({ edge, incoming: false })),
  ], [incoming, outgoing]);
  const { nodes, edges } = useMemo(() => {
    const nodes: DiagramNode[] = [{
      id: "focus", type: "importFile", position: { x: 250, y: 170 },
      data: { path: file, role: "Selected file" },
    }];
    const edges: Edge[] = [];

    for (const inbound of [true, false]) {
      const indexes = imports.flatMap((item, index) => item.incoming === inbound ? [index] : []);
      const visible = indexes.slice(0, diagramLimit);
      if (indexes.includes(selected) && !visible.includes(selected)) visible[visible.length - 1] = selected;
      const position = scalePoint<number>().domain(visible).range([10, 330]);
      for (const index of visible) {
        const { edge } = imports[index];
        const id = `import-${index}`;
        const active = selected === index;
        nodes.push({
          id, type: "importFile", position: { x: inbound ? 0 : 500, y: position(index) ?? 170 },
          data: {
            path: inbound ? edge.source : edge.target,
            role: inbound ? "Imports selected file" : "Imported by selected file",
            choose: () => setSelected(index), active,
          },
        });
        const color = active ? "var(--accent-ink)" : "var(--muted)";
        edges.push({
          id, source: inbound ? id : "focus", target: inbound ? "focus" : id,
          markerEnd: { type: MarkerType.ArrowClosed, color },
          style: { stroke: color, strokeWidth: active ? 2.5 : 1.25, opacity: active ? 1 : 0.65 },
        });
      }
    }
    return { nodes, edges };
  }, [file, imports, selected]);
  const current = imports[selected];
  if (!current) return null;
  const { edge } = current;
  const neighbor = current.incoming ? edge.source : edge.target;

  return (
    <div className="diagram-content">
      <p className="diagram-help">Arrows point from the importing file to the imported file. Select a file to see its source evidence.</p>
      <div className="diagram-canvas" role="region" aria-label="Interactive direct imports">
        <ReactFlow nodes={nodes} edges={edges} nodeTypes={nodeTypes} fitView fitViewOptions={{ padding: 0.14, maxZoom: 1.1 }}
          nodesDraggable={false} nodesConnectable={false} elementsSelectable={false} nodesFocusable={false}
          edgesFocusable={false} zoomOnScroll={false} panOnDrag minZoom={0.15} maxZoom={2.5}
          nodeClickDistance={5}>
          <Background color="var(--border-strong)" gap={20} />
          <Controls showInteractive={false} />
        </ReactFlow>
      </div>
      {(incoming.length > diagramLimit || outgoing.length > diagramLimit) && (
        <p className="diagram-help">The canvas shows up to five links per direction. Choose another import below to bring it into view.</p>
      )}
      <label className="import-graph-picker">
        Inspect an import
        <select value={selected} onChange={(event) => setSelected(Number(event.currentTarget.value))}>
          {imports.map(({ edge }, index) => (
            <option key={index} value={index}>{edge.source} → {edge.target} · line {edge.span.start_line}</option>
          ))}
        </select>
      </label>
      <div className="diagram-evidence" aria-live="polite">
        <p><code>{edge.source}</code> imports <code>{edge.target}</code></p>
        <div className="import-graph-reference"><code>{edge.import}</code></div>
        <div className="import-graph-actions">
          <a href={evidence(edge.source, edge.span)}>Inspect source line {edge.span.start_line}</a>
          <button type="button" className="repository-text-action" onClick={() => openFile(neighbor)}>Explore related file</button>
        </div>
      </div>
    </div>
  );
}
