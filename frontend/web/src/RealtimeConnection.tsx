import { useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert } from "./components";
import { YjsDocument } from "./realtime/YjsDocument";
import type { OnlineParticipant } from "./realtime/presence";
import type { RecoveryDraft } from "./realtime/outbox";

type Ticket = { webSocketUrl: string; expiresAt: string; expiresInSeconds: number };
function exportText(text: string, filename: string) {
  const url = URL.createObjectURL(new Blob([text], { type: "text/plain;charset=utf-8" }));
  const anchor = window.document.createElement("a");anchor.href=url;anchor.download=filename;
  anchor.click();URL.revokeObjectURL(url);
}

function deviceId() {
  const key = "ccw.device-id";
  try {
    const saved = localStorage.getItem(key);
    if (saved && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(saved)) return saved;
    const id = crypto.randomUUID();
    localStorage.setItem(key, id); // 只保存设备标识，不保存票据或连接 URL。
    return id;
  } catch { return crypto.randomUUID(); }
}

/** 最小正文编辑器，保留连接诊断入口；界面美化后续处理。 */
export default function RealtimeConnection({ documentId }: { documentId: number }) {
  const [status, setStatus] = useState("尚未连接");
  const [error, setError] = useState("");
  const [reply, setReply] = useState("");
  const [busy, setBusy] = useState(false);
  const [connected, setConnected] = useState(false);
  const clientId = useRef<string | null>(null);
  const socket = useRef<WebSocket | null>(null);
  const abort = useRef<AbortController | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const heartbeatTimer = useRef<ReturnType<typeof setInterval> | null>(null);
  const generation = useRef(0);
  const pending = useRef(false);
  const document = useRef<YjsDocument | null>(null);
  const [text, setText] = useState("");
  const [unsaved, setUnsaved] = useState(0);
  const [ready, setReady] = useState(false);
  const [editable, setEditable] = useState(false);
  const [canDraft, setCanDraft] = useState(false);
  const [recoveryNotice, setRecoveryNotice] = useState("");
  const [drafts, setDrafts] = useState<RecoveryDraft[]>([]);
  const retries = useRef(0);
  const failedEndpoints = useRef<string[]>([]);
  const retryTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [participants, setParticipants] = useState<OnlineParticipant[]>([]);
  const [presenceAvailable, setPresenceAvailable] = useState(false);
  const [presenceCapacity, setPresenceCapacity] = useState(false);

  function dispose() {
    generation.current++;
    pending.current = false;
    document.current?.disconnect();
    setReady(false);
    abort.current?.abort();
    if (timer.current) clearTimeout(timer.current);
    if (heartbeatTimer.current) clearInterval(heartbeatTimer.current);
    if (retryTimer.current) clearTimeout(retryTimer.current);
    retryTimer.current = null;
    heartbeatTimer.current = null;
    setParticipants([]); setPresenceAvailable(false);
    const ws = socket.current;
    socket.current = null;
    if (ws) {
      ws.onopen = ws.onclose = ws.onerror = ws.onmessage = null;
      ws.close();
    }
  }
  useEffect(() => {
    setCanDraft(false);setEditable(false);setText("");setDrafts([]);setRecoveryNotice("");retries.current=0;clientId.current=null;failedEndpoints.current=[];
    return () => { dispose(); document.current?.destroy(); document.current = null; };
  }, [documentId]);
  useEffect(() => {
    if (!unsaved && !(error && canDraft)) return;
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault();event.returnValue = ""; };
    window.addEventListener("beforeunload",warn);
    return () => window.removeEventListener("beforeunload",warn);
  }, [unsaved,error,canDraft]);

  async function connect(automatic = false) {
    if (pending.current || socket.current) return;
    if (!automatic) { retries.current = 0;failedEndpoints.current=[]; }
    dispose();
    const current = generation.current;
    const controller = new AbortController();
    abort.current = controller;
    pending.current = true;
    setBusy(true); setConnected(false); setError(""); setReply(""); setStatus("正在申请票据…");
    let attemptedEndpoint: string | null = null;
    function fail(message: string, retryable = true) {
      if (current !== generation.current) return;
      if (retryable && attemptedEndpoint && !failedEndpoints.current.includes(attemptedEndpoint)) {
        failedEndpoints.current=[...failedEndpoints.current,attemptedEndpoint].slice(-3);
      }
      dispose(); setBusy(false); setConnected(false); setStatus("连接失败"); setError(message);
      if (!retryable) { setEditable(false);document.current?.setWriteAllowed(false);return; }
      if (retries.current < 3) {
        const delay = [1500, 4000, 10000][retries.current++];
        setStatus(`同步暂时中断，正在准备第 ${retries.current}/3 次自动重连；已打开的可编辑文档可继续写本地草稿。`);
        retryTimer.current=setTimeout(()=>void connect(true),delay);
      } else setStatus("自动重连已暂停。草稿仍保留，可手动重试或导出；尚未确认云端保存。");
    }
    timer.current = setTimeout(() => fail("连接超时，请确认两个 Java 服务已启动，再重新申请连接。"), 10000);
    try {
      const owner = api.currentUserId?.();
      if (owner && !document.current) {
        const editor = new YjsDocument(String(documentId), owner);
        document.current = editor;
        editor.onChange = (value, count, synchronized) => { setText(value); setUnsaved(count); setReady(synchronized); };
        editor.onPresence = (members, available, capacity) => {
          setParticipants(members); setPresenceAvailable(available); setPresenceCapacity(capacity);
        };
        editor.onRecovery = (saved, message) => { setDrafts(saved);setRecoveryNotice(message); };
        editor.onFailure = (error) => fail(error.message);
        try { await editor.initialize(); }
        catch (error) { editor.destroy(); document.current = null; throw error; }
        if (current !== generation.current) return;
        clientId.current = editor.clientId;
      }
      if (document.current) document.current.onFailure = error => fail(error.message);
      clientId.current ??= crypto.randomUUID();
      const ticket = await api.request<Ticket>(`/documents/${documentId}/ws-tickets`, {
        ...json("POST", { deviceId: deviceId(), clientInstanceId: clientId.current,
          ...(failedEndpoints.current.length ? { failedEndpoints: failedEndpoints.current } : {}) }),
        signal: controller.signal,
      });
      if (current !== generation.current) return;
      setStatus("正在验证票据并建立连接…");
      attemptedEndpoint=ticket.webSocketUrl.split("?")[0]; // 保持注册元数据原样，不携带 ticket。
      const ws = new WebSocket(ticket.webSocketUrl);
      ws.binaryType = "arraybuffer";
      const joinRequestId = crypto.randomUUID();
      let joined = false;
      let heartbeatMs = 10000, heartbeatTimeoutMs = 30000, lastServerAt = Date.now();
      socket.current = ws;
      ws.onopen = () => {
        if (current !== generation.current) { ws.close(); return; }
        setStatus("连接已建立，正在复核权限并加入文档会话…");
        document.current?.attach(message => {
          if (ws.readyState === WebSocket.OPEN) ws.send(typeof message === "string" ? message : message.slice().buffer);
        });
        ws.send(JSON.stringify({ v: "0.1", type: "JOIN", requestId: joinRequestId,
          data: { documentId: String(documentId), clientInstanceId: clientId.current,
            lastSeenServerSeq: "0", schemaVersion: 1, recoveryAware: true } }));
      };
      let incoming = Promise.resolve();
      ws.onmessage = (event) => { incoming = incoming.then(async () => {
        if (current !== generation.current) return;
        lastServerAt = Date.now();
        try {
          if (event.data instanceof ArrayBuffer) { document.current?.receiveBinary(event.data); return; }
          if (typeof event.data !== "string") throw new Error("Unsupported frame");
          const message = JSON.parse(event.data);
          if (message?.v !== "0.1" || typeof message.type !== "string" || !message.data) {
            fail("服务器返回了无法识别的实时协议消息。"); return;
          }
          if (message.type === "HELLO") {
            const interval = Number(message.data.heartbeatIntervalMs), timeout = Number(message.data.heartbeatTimeoutMs);
            if (Number.isInteger(interval) && interval >= 100 && interval <= 40000) heartbeatMs = interval;
            if (Number.isInteger(timeout) && timeout >= 1000 && timeout <= 120000) heartbeatTimeoutMs = timeout;
          }
          if (message.type === "JOIN_ACCEPTED" && message.requestId === joinRequestId
            && message.data.documentId === String(documentId)) {
            joined = true;
            if (timer.current) clearTimeout(timer.current);
            pending.current = false;
            setBusy(false); setConnected(true); setStatus("已加入文档会话（当前权限验证通过）");
            setEditable(message.data.accessMode !== "VIEW");
            document.current?.setWriteAllowed(message.data.accessMode !== "VIEW");
            if (heartbeatTimer.current) clearInterval(heartbeatTimer.current);
            heartbeatTimer.current = setInterval(() => {
              if (current !== generation.current) return;
              if (Date.now() - lastServerAt > heartbeatTimeoutMs * 1.5) { fail("连接心跳超时，本地未保存内容仍保留，请重连。"); return; }
              if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ v: "0.1", type: "PING", requestId: crypto.randomUUID(), data: {} }));
            }, heartbeatMs);
          } else if (message.type === "ERROR") {
            const description = typeof message.data.message === "string" ? message.data.message.slice(0, 256) : "实时请求失败";
            const terminal = ["AUTH_REQUIRED","DOCUMENT_NOT_ACCESSIBLE","READ_ONLY","PROTOCOL_VERSION_UNSUPPORTED","MALFORMED_CONTROL_FRAME"].includes(String(message.data.code));
            fail(message.data.code === "RECOVERY_IN_PROGRESS" ? "文档正在恢复或需要处理，本地草稿不会自动丢弃。" : description, !terminal);
            return;
          }
          await document.current?.receiveControl(message.type, message.data);
          if (message.type === "SYNC_READY") {
            setStatus("正文同步完成，可以协作编辑");setCanDraft(true);retries.current=0;failedEndpoints.current=[];
          }
          if (!message.type.startsWith("SNAPSHOT_") && !["PROGRESS", "PRESENCE_SNAPSHOT"].includes(message.type)) setReply(event.data.slice(0, 512));
        } catch (failure) { fail(errorText(failure).slice(0,256)); }
      }); };
      ws.onerror = () => fail("握手失败：请检查服务、票据有效期与允许的页面来源。重试会申请新票据。");
      ws.onclose = (event) => {
        if (current !== generation.current) return;
        fail("连接已断开，未确认保存的内容仍保留。", ![4400,4401,4403,4406,1000].includes(event?.code));
      };
    } catch (e) {
      fail(e instanceof ApiError ? errorText(e) : "无法建立连接，请检查服务后重试。",
        !(e instanceof ApiError && [400,401,403,404].includes(e.status)));
    }
  }

  return <section aria-label="实时连接诊断">
    <p className="muted">加入后加载正文并同步编辑；只有 PostgreSQL 归档确认后，待保存计数才会清零。</p>
    <p role="status">{status}</p>
    <Alert message={error} />
    {recoveryNotice && <p role="status">{recoveryNotice}</p>}
    {!ready && canDraft && editable && <p role="status">本地草稿模式：可以继续输入，暂未确认云端保存。</p>}
    {drafts.filter(d => d.text).map(draft => <details key={draft.id}>
      <summary>恢复前草稿 · {new Date(draft.createdAt).toLocaleString()}</summary>
      <textarea aria-label="恢复前草稿" readOnly value={draft.text} rows={8} />
      <button className="secondary" onClick={() => exportText(draft.text, `document-${documentId}-recovery-draft.txt`)}>导出恢复前草稿</button>
      <p>请对照当前正文，复制需要保留的片段；不会自动用整篇草稿覆盖其他人的修改。</p>
    </details>)}
    <section aria-label="在线协作者">
      <p>{!connected ? "连接后显示在线协作者" : !presenceAvailable ? "在线状态暂不可用（不代表没有其他人）"
        : `当前显示 ${participants.length} 个在线连接${presenceCapacity ? "（达到展示上限 32）" : ""}`}</p>
      {presenceAvailable && <ul>{participants.map(person => <li key={person.connectionId}>
        <span style={{ color: person.color }}>●</span> 用户 {person.userId}{person.self ? "（当前连接）" : ""}
        {person.start === null ? " · 未定位光标" : person.start === person.end
          ? ` · 光标位置 ${person.start}` : ` · 选区 ${person.start}–${person.end}`}
      </li>)}</ul>}
    </section>
    <textarea aria-label="协作正文" value={text} readOnly={!canDraft || !editable}
      onSelect={event => document.current?.setSelection(event.currentTarget.selectionStart, event.currentTarget.selectionEnd)}
      onBlur={() => document.current?.setSelection(null, null)}
      rows={14} style={{ width: "100%" }} onChange={event => {
        try {
          document.current?.replaceText(event.target.value);
          document.current?.setSelection(event.target.selectionStart, event.target.selectionEnd);
        } catch (error) { setError(errorText(error)); }
      }} />
    <p>{unsaved ? `还有 ${unsaved} 条更新等待归档，本地保留重试记录` : ready ? "没有待归档更新" : "未连接云端，无法确认最新保存状态"}</p>
    <button className="secondary" onClick={() => exportText(text, `document-${documentId}.txt`)}>导出当前文本</button>
    {reply && <p aria-label="服务器响应">{reply}</p>}
    <div className="modal-actions">
      {!connected && <button className="primary" disabled={busy} onClick={() => void connect()}>
        {busy ? "正在连接…" : "建立实时连接"}
      </button>}
      {connected && <>
        <button className="primary" onClick={() => {
          if (socket.current?.readyState === WebSocket.OPEN) socket.current.send(JSON.stringify({
            v: "0.1", type: "PING", requestId: crypto.randomUUID(), data: {},
          }));
        }}>发送测试消息</button>
        <button className="secondary" onClick={() => {
          dispose(); setBusy(false); setConnected(false); setStatus("已主动断开");
        }}>断开连接</button>
      </>}
    </div>
  </section>;
}
