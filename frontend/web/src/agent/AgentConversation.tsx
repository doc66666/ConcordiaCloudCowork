import { memo, useEffect, useState } from "react";
import ReactMarkdown from "react-markdown";
import { agentHistory, type HistoryTurn, type HistoryImage } from "./history";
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
export function ToolEvents({ events }: { events: Extract<AgentEvent, { type: "tool" }>[] }) {
  if (!events.length) return null;
  return <details className="agent-tools"><summary>工具执行记录 · {events.filter(e => e.phase === "start").length} 项</summary>
    <ol>{events.map((event, index) => <li key={index}>
      <span>{event.phase === "start" ? "调用" : "返回"} · {toolNames[event.name] ?? event.name}</span>
      {event.detail && <small>{event.detail}</small>}
    </li>)}</ol>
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
export const SavedConversation = memo(function SavedConversation({ turns }: { turns: HistoryTurn[] }) {
  return turns.map(turn => {
    const tools = turn.messages.filter(message => message.role === "tool");
    // Partial text is the accumulated reply, including any earlier model steps.
    // Showing it alongside those steps would duplicate text after cancellation.
    const reply = turn.status !== "completed" && turn.partialAnswer
      ? turn.partialAnswer : turn.messages.filter(m => m.role === "assistant").map(m => m.content).filter(Boolean).join("\n\n");
    return <div className="agent-turn" key={turn.id} data-turn-id={turn.id}>
      {turn.messages.filter(m => m.role === "user").map(message => <article className="agent-message agent-message-user" key={message.id}>
        <span className="agent-message-label">你</span><p>{message.content}</p>
      </article>)}
      <article className="agent-message agent-message-assistant">
        <span className="agent-message-label">空间助手 <small>{statuses[turn.status]}</small></span>
        {reply ? <AgentReply text={reply} /> : <p className="muted">{turn.status === "completed" ? "本次操作已结束。" : "本次没有收到完整回复，已保留记录。"}</p>}
        {tools.length > 0 && <details className="agent-tools"><summary>工具执行记录 · {tools.length} 项</summary>
          {tools.map(message => <details key={message.id} className="agent-tool-result">
            <summary>{toolNames[message.name ?? ""] ?? message.name ?? "工具返回"}</summary>
            <pre>{message.content}</pre>
          </details>)}
        </details>}
        {[...new Map(turn.messages.flatMap(m => m.images ?? []).map(i => [i.id, i])).values()].map(image =>
          <SavedImage key={image.id} ownerId={turn.ownerId} sessionId={turn.sessionId} image={image} />)}
      </article>
    </div>;
  });
});
