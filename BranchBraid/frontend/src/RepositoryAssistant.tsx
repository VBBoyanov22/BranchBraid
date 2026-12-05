import { useState, type FormEvent } from "react";
import { InsightError, RepositoryInsight } from "./RepositoryInsight";
import { LoadingStatus } from "./LoadingStatus";
import { useMapData, type FileDetail, type FileSummary } from "./RepositoryMap";
import { indexingHref, type ConnectedRepository } from "./repository-connections";
import { sourceEvidenceHref } from "./source-location";

const questions = {
  definitions: "Where is it defined?",
  incoming: "What imports this file?",
  outgoing: "What does this file import?",
};
type Question = keyof typeof questions;

function AssistantSearch({ repository }: { repository: ConnectedRepository }) {
  const [input, setInput] = useState("");
  const [request, setRequest] = useState<{ query: string; question: Question }>();
  const [question, setQuestion] = useState<Question>("definitions");
  const [selected, setSelected] = useState("");
  const { repositoryId, branch } = repository;
  const commit = repository.activeCommit ?? repository.commit;
  const path = `/v1/github/repositories/${encodeURIComponent(repositoryId)}/map`;
  const parameters = new URLSearchParams({ branch, commit });
  const suggestions = useMapData<{ files: FileSummary[] }>(request ? null : `${path}?${parameters}`);
  const suggestedFiles = suggestions.current?.data?.files.slice(0, 40)
    .filter((item) => item.symbolCount > 0).slice(0, 3) ?? [];
  const results = useMapData<{ files: FileSummary[] }>(request
    ? `${path}?${parameters}&${new URLSearchParams({ query: request.query })}` : null);
  const files = results.current?.data?.files.slice(0, 40);
  const file = files?.find((item) => item.path === selected)?.path ?? files?.[0]?.path;
  const detail = useMapData<FileDetail>(file ? `${path}?${parameters}&${new URLSearchParams({ file })}` : null);
  const data = detail.current?.data;
  const symbols = data?.file?.symbols.slice(0, 80).filter((symbol) =>
    file?.toLowerCase().includes(request?.query.toLowerCase() ?? "") ||
    symbol.qualified_name.toLowerCase().includes(request?.query.toLowerCase() ?? ""));
  const imports = request?.question === "incoming" ? data?.incoming : data?.outgoing;

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!input.trim()) return;
    setSelected("");
    setRequest({ query: input.trim(), question });
  }

  return <>
    <form className="insight-card insight-form" onSubmit={submit}>
      <label>Question <select value={question} onChange={(event) => setQuestion(event.target.value as Question)}>
        {Object.entries(questions).map(([key, title]) => <option key={key} value={key}>{title}</option>)}
      </select></label>
      <label>File path or symbol <input required value={input} onChange={(event) => setInput(event.target.value)}
        placeholder="e.g. src/session.ts" maxLength={200} /></label>
      <button className="button" type="submit">Find evidence</button>
    </form>
    {!request && suggestedFiles.length > 0 && <section className="insight-card" aria-label="Suggested files">
      <h2>Start with an indexed file</h2>
      <div className="insight-suggestions">
        {suggestedFiles.map(({ path }) => <button key={path} type="button" className="button repository-secondary"
          onClick={() => {
            setInput(path);
            setSelected(path);
            setRequest({ query: path, question });
          }}><code>{path}</code></button>)}
      </div>
    </section>}
    {!request && suggestions.current?.error === 404 &&
      <p>This snapshot needs an index before Assistant can find source lines. <a href={indexingHref(repositoryId, branch)}>Open indexing</a>.</p>}
    {request && <section className="insight-card insight-result" aria-labelledby="assistant-result">
      <h2 id="assistant-result">{questions[request.question]}</h2>
      {!results.current && <LoadingStatus>Searching the pinned index…</LoadingStatus>}
      {results.current?.error === 404 ? <p>This commit needs an index. <a href={indexingHref(repositoryId, branch)}>Open indexing</a>.</p>
        : results.current?.error !== undefined && <InsightError status={results.current.error} retry={results.retry} />}
      {files?.length === 0 && <p>No indexed files match “{request.query}”. Try a shorter file path or a symbol name.</p>}
      {file && <>
        <label className="insight-field">Matching file <select value={file} onChange={(event) => setSelected(event.target.value)}>
          {files?.map((item) => <option key={item.path}>{item.path}</option>)}
        </select></label>
        {!detail.current && <LoadingStatus>Loading source relationships…</LoadingStatus>}
        {detail.current?.error !== undefined && <InsightError status={detail.current.error} retry={detail.retry} />}
        {data && <ul className="insight-evidence" aria-label="Source references">
          {request.question === "definitions" ? symbols?.map((symbol, index) => <li key={index}>
            <a href={sourceEvidenceHref(repositoryId, branch, commit, file, symbol.span, "definition")}><code>{symbol.qualified_name}</code></a>
            <span>{symbol.kind} · line {symbol.span.start_line}</span>
          </li>) : imports?.slice(0, 40).map((edge, index) => <li key={index}>
            <code>{edge.source}</code> imports <code>{edge.target}</code>
            <a href={sourceEvidenceHref(repositoryId, branch, commit, edge.source, edge.span, "import")}>Inspect line {edge.span.start_line}</a>
          </li>)}
        </ul>}
        {data && (request.question === "definitions" ? !symbols?.length : !imports?.length) &&
          <p>The index has no matching evidence for this file. Select another result or try a different question.</p>}
      </>}
    </section>}
  </>;
}

export function RepositoryAssistant() {
  return <RepositoryInsight page="assistant" title="Assistant" description="Ask about a definition or an import and open the lines behind the answer.">
    {(repository) => <AssistantSearch key={repository.commit} repository={repository} />}
  </RepositoryInsight>;
}
