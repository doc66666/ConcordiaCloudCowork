import { memo, useEffect, useState } from "react";
import ReactMarkdown from "react-markdown";
import { agentHistory, type DisplayTurn, type HistoryImage } from "./history";
import type { AgentEvent } from "./runtime";

const toolNames: Record<string, string> = {
  current_user: "当前身份", create_file: "生成并上传文件", delete_node: "删除文件或文件夹",
  open_file_for_edit: "加锁并读取最新内容", write_file: "修改本地草稿", save_file: "保存到空间",
  replace_file_text: "替换本地文本", rename_node: "重命名", move_node: "移动文件", create_workspace: "创建空间", invite_member: "邀请成员",
  load_skill: "加载工作指引",
  list_skills: "查看技能库", install_skill: "安装技能", manage_skill: "管理技能", read_skill_file: "读取技能附件",
  list_mcp_tools: "发现外部工具", call_mcp_tool: "调用外部工具", read_mcp_result: "读取工具结果", mcp_resource: "读取 MCP 资源",
  read_session_history: "浏览会话问答概要", select_session_context: "筛选会话引用", read_session_details: "展开会话原文与工具结果",
  list_nodes: "查看空间文件", list_tree: "浏览空间目录树", read_documents: "只读查阅文档", create_document: "创建文档", create_folder: "创建文件夹",
  read_image: "查看空间原图", read_history_image: "按需恢复历史原图",
};
export function AgentAttachment({ attachment }: { attachment: Extract<AgentEvent, { type: "attachment" }> }) {
  const [url, setUrl] = useState("");
  useEffect(() => { const objectUrl = URL.createObjectURL(attachment.blob); setUrl(objectUrl); return () => URL.revokeObjectURL(objectUrl); }, [attachment.blob]);
  return <figure className="agent-attachment">
    {url && attachment.mimeType.startsWith("image/") && <img src={url} alt={attachment.name} />}
    {url && attachment.mimeType.startsWith("audio/") && <audio controls src={url} />}
    <figcaption>{attachment.name} · {attachment.mimeType} <a href={url} download={attachment.name}>下载附件</a></figcaption>
    <small>{attachment.imageId ? "原图已保存在本机历史，压缩后仍可按需恢复。" : "附件仅保留在本轮面板内存中。"}</small>
  </figure>;
}

function SavedImage({ ownerId, sessionId, image }: { ownerId: number; sessionId: string; image: HistoryImage }) {
  const [blob, setBlob] = useState<Blob>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => { setBlob(undefined); setError(""); }, [ownerId, sessionId, image.id]);
  async function load() {
    setBusy(true); setError("");
    try { setBlob(await agentHistory.readImage(ownerId, sessionId, image.id)); }
    catch { setError("原图不可读取：来源未启用、引用已移除或本机图片已清理。"); }
    finally { setBusy(false); }
  }
  return <div className="agent-history-image" data-image-id={image.id}>
    <button type="button" disabled={busy} onClick={() => blob ? setBlob(undefined) : void load()}>
      {busy ? "读取原图…" : blob ? "收起原图" : "查看原图"} · {image.name}
    </button>
    <small> {image.width} × {image.height} · {Math.ceil(image.bytes / 1024)} KiB · 本机保存</small>
    {error && <p role="alert">{error}</p>}
    {blob && <AgentAttachment attachment={{ type: "attachment", name: image.name, mimeType: image.mimeType, blob, imageId: image.id }} />}
  </div>;
}
type ToolEvent = Extract<AgentEvent, { type: "tool" }>;

const toolLabel = (name: string) => Object.hasOwn(toolNames, name) ? toolNames[name] : name;
const ToolResult = memo(function ToolResult({ name, result }: { name: string; result: string }) {
  const [expanded, setExpanded] = useState(false);
  let label = "已返回", formatted = result;
  try {
    const value = JSON.parse(result);
    if (value?.error || value?.isError) label = "返回错误";
    else if (value?.saved === true) label = "已保存";
    else if (value?.created === true) label = "已创建";
    if (expanded) formatted = JSON.stringify(value, null, 2);
  } catch { /* Plain text and partial MCP results are valid display content. */ }
  return <details className="agent-tool-result" onToggle={event => setExpanded(event.currentTarget.open)}>
    <summary>{toolLabel(name)} <code>{Object.hasOwn(toolNames, name) ? name : ""}</code>
      <span className={label === "返回错误" ? "is-error" : ""}>{label}</span></summary>
    {expanded && <pre tabIndex={0}>{formatted || "工具未返回文本。"}</pre>}
  </details>;
});

const ToolEvents = memo(function ToolEvents({ events }: { events: ToolEvent[] }) {
  if (!events.length) return null;
  return <details className="agent-tools"><summary>工具执行记录 · {events.filter(e => e.phase === "start").length} 项</summary>
    <ol>{events.map((event, index) => event.phase === "start" && events[index + 1]?.result !== undefined ? null
      : <li key={index}>{event.result !== undefined ? <ToolResult name={event.name} result={event.result} /> : <>
      <span>{event.phase === "start" ? "调用" : "返回"} · {toolLabel(event.name)}</span>
      {event.detail && <small>{event.detail}</small>}
    </>}</li>)}</ol>
  </details>;
});

function Thinking({ text, active }: { text?: string; active: boolean }) {
  if (!text) return null;
  return <details className="agent-thinking">
    <summary>{active ? "正在思考" : "思考内容"}<span>模型返回 · {text.length} 字符</span></summary>
    <pre tabIndex={0}>{text}</pre>
  </details>;
}

export function AgentReply({ text }: { text: string }) {
  return <div className="agent-markdown"><ReactMarkdown skipHtml components={{
    // Untrusted model output never loads remote images or executes raw HTML.
    img: ({ alt }) => <span className="muted">[图片：{alt || "未加载"}]</span>,
    a: ({ href, children }) => href ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
  }}>{text}</ReactMarkdown></div>;
}

const statuses = { running: "执行中或意外中断", completed: "已完成", cancelled: "已停止", failed: "未完成", interrupted: "意外中断" };
interface LiveTurn {
  id: string; prompt: string; thinking: string; answer: string; events: ToolEvent[]; busy: boolean; status: string;
}
const ConversationTurn = memo(function ConversationTurn({ item }: { item: DisplayTurn | LiveTurn }) {
  const turn = "messages" in item ? item : null;
  const live = "events" in item ? item : null;
  const messages = turn?.messages ?? [];
  const tools = live?.events ?? messages.filter(m => m.role === "tool").flatMap<ToolEvent>(m => [
    { type: "tool", name: m.name ?? "工具", phase: "start" },
    { type: "tool", name: m.name ?? "工具", phase: "end", result: m.content },
  ]);
  // Partial output already includes previous model steps. Do not append it twice.
  const reply = live?.answer ?? (turn?.status !== "completed" && turn?.partialAnswer
    ? turn.partialAnswer : messages.filter(m => m.role === "assistant").map(m => m.content).filter(Boolean).join("\n\n"));
  const question = live?.prompt ?? messages.filter(m => m.role === "user").map(m => m.content).join("\n");
  const placeholder = live?.busy ? live.status : turn?.status === "completed" ? "本次操作已结束。" : "本次没有收到完整回复，已保留记录。";
  return <div className={live ? "agent-turn agent-live-turn" : "agent-turn"} data-turn-id={turn?.id}>
    <article className="agent-message agent-message-user">
      <span className="agent-message-label">你</span><p>{question}</p>
    </article>
    <article className="agent-message agent-message-assistant">
      <span className="agent-message-label">空间助手 {turn ? <small>{statuses[turn.status]}</small> : live?.busy && <small className="agent-working">处理中</small>}</span>
      {turn?.displayThinking === "" ? <small className="agent-no-thinking">本轮未返回可展示的思考内容</small>
        : <Thinking text={live?.thinking ?? turn?.displayThinking} active={Boolean(live?.busy && live.status === "正在思考…")} />}
      <ToolEvents events={tools} />
      {reply ? <AgentReply text={reply} /> : <p className="muted">{placeholder}</p>}
      {turn && [...new Map(messages.flatMap(m => m.images ?? []).map(i => [i.id, i])).values()].map(image =>
        <SavedImage key={image.id} ownerId={turn.ownerId} sessionId={turn.sessionId} image={image} />)}
    </article>
  </div>;
});

export const SavedConversation = memo(function SavedConversation({ turns, live }: { turns: DisplayTurn[]; live?: LiveTurn }) {
  // Keep the same React key across the handoff to IndexedDB, so expanded
  // disclosures and their scroll offsets survive the final stream update.
  const rows = turns.filter(t => t.id !== live?.id).map(turn => <ConversationTurn key={turn.id} item={turn} />);
  if (live) rows.push(<ConversationTurn key={live.id} item={live} />);
  return rows;
});
