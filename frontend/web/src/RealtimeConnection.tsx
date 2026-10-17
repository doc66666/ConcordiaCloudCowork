import { useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert } from "./components";
import { YjsDocument } from "./realtime/YjsDocument";

type Ticket = { webSocketUrl: string; expiresAt: string; expiresInSeconds: number };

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
  const generation = useRef(0);
  const pending = useRef(false);
  const document = useRef<YjsDocument | null>(null);
  const [text, setText] = useState("");
  const [unsaved, setUnsaved] = useState(0);
  const [ready, setReady] = useState(false);
  const [editable, setEditable] = useState(false);

  function dispose() {
    generation.current++;
    pending.current = false;
    document.current?.disconnect();
    setReady(false);
    abort.current?.abort();
    if (timer.current) clearTimeout(timer.current);
    const ws = socket.current;
    socket.current = null;
    if (ws) {
      ws.onopen = ws.onclose = ws.onerror = ws.onmessage = null;
      ws.close();
    }
  }
  useEffect(() => () => { dispose(); document.current?.destroy(); document.current = null; }, [documentId]);

  async function connect() {
    if (pending.current || socket.current) return;
    dispose();
    const current = generation.current;
    const controller = new AbortController();
    abort.current = controller;
    pending.current = true;
    setBusy(true); setConnected(false); setError(""); setReply(""); setStatus("正在申请票据…");
    function fail(message: string) {
      if (current !== generation.current) return;
      dispose(); setBusy(false); setConnected(false); setStatus("连接失败"); setError(message);
    }
    timer.current = setTimeout(() => fail("连接超时，请确认两个 Java 服务已启动，再重新申请连接。"), 10000);
    try {
      const owner = api.currentUserId?.();
      if (owner && !document.current) {
        const editor = new YjsDocument(String(documentId), owner);
        document.current = editor;
        editor.onChange = (value, count, synchronized) => { setText(value); setUnsaved(count); setReady(synchronized); };
        editor.onFailure = (error) => fail(error.message);
        try { await editor.initialize(); }
        catch (error) { editor.destroy(); document.current = null; throw error; }
        if (current !== generation.current) return;
        clientId.current = editor.clientId;
      }
      if (document.current) document.current.onFailure = error => fail(error.message);
      clientId.current ??= crypto.randomUUID();
      const ticket = await api.request<Ticket>(`/documents/${documentId}/ws-tickets`, {
        ...json("POST", { deviceId: deviceId(), clientInstanceId: clientId.current }),
        signal: controller.signal,
      });
      if (current !== generation.current) return;
      setStatus("正在验证票据并建立连接…");
      const ws = new WebSocket(ticket.webSocketUrl);
      ws.binaryType = "arraybuffer";
      const joinRequestId = crypto.randomUUID();
      let joined = false;
      socket.current = ws;
      ws.onopen = () => {
        if (current !== generation.current) { ws.close(); return; }
        setStatus("连接已建立，正在复核权限并加入文档会话…");
        document.current?.attach(message => {
          if (ws.readyState === WebSocket.OPEN) ws.send(typeof message === "string" ? message : message.slice().buffer);
        });
        ws.send(JSON.stringify({ v: "0.1", type: "JOIN", requestId: joinRequestId,
          data: { documentId: String(documentId), clientInstanceId: clientId.current,
            lastSeenServerSeq: "0", schemaVersion: 1 } }));
      };
      let incoming = Promise.resolve();
      ws.onmessage = (event) => { incoming = incoming.then(async () => {
        if (current !== generation.current) return;
        try {
          if (event.data instanceof ArrayBuffer) { document.current?.receiveBinary(event.data); return; }
          if (typeof event.data !== "string") throw new Error("Unsupported frame");
          const message = JSON.parse(event.data);
          if (message?.v !== "0.1" || typeof message.type !== "string" || !message.data) {
            fail("服务器返回了无法识别的实时协议消息。"); return;
          }
          if (message.type === "JOIN_ACCEPTED" && message.requestId === joinRequestId
            && message.data.documentId === String(documentId)) {
            joined = true;
            if (timer.current) clearTimeout(timer.current);
            pending.current = false;
            setBusy(false); setConnected(true); setStatus("已加入文档会话（当前权限验证通过）");
            setEditable(message.data.accessMode !== "VIEW");
          } else if (message.type === "ERROR") {
            const description = typeof message.data.message === "string" ? message.data.message.slice(0, 256) : "实时请求失败";
            if (!joined) fail(description);
            else setError(description);
          }
          await document.current?.receiveControl(message.type, message.data);
          if (message.type === "SYNC_READY") setStatus("正文同步完成，可以协作编辑");
          if (!message.type.startsWith("SNAPSHOT_") && message.type !== "PROGRESS") setReply(event.data.slice(0, 512));
        } catch { fail("服务器返回了无法识别的实时协议消息。"); }
      }); };
      ws.onerror = () => fail("握手失败：请检查服务、票据有效期与允许的页面来源。重试会申请新票据。");
      ws.onclose = () => {
        if (current !== generation.current) return;
        dispose(); setBusy(false); setConnected(false); setStatus("连接已断开，可重新申请");
      };
    } catch (e) {
      fail(e instanceof ApiError ? errorText(e) : "无法建立连接，请检查服务后重试。");
    }
  }

  return <section aria-label="实时连接诊断">
    <p className="muted">加入后加载正文并同步编辑；只有 PostgreSQL 归档确认后，待保存计数才会清零。</p>
    <p role="status">{status}</p>
    <Alert message={error} />
    <textarea aria-label="协作正文" value={text} readOnly={!ready || !editable}
      rows={14} style={{ width: "100%" }} onChange={event => {
        try { document.current?.replaceText(event.target.value); } catch (error) { setError(errorText(error)); }
      }} />
    <p>{unsaved ? `还有 ${unsaved} 条更新等待归档，本地保留重试记录` : "没有待归档更新"}</p>
    <button className="secondary" onClick={() => {
      const url = URL.createObjectURL(new Blob([text], { type: "text/plain;charset=utf-8" }));
      const anchor = window.document.createElement("a"); anchor.href = url; anchor.download = `document-${documentId}.txt`;
      anchor.click(); URL.revokeObjectURL(url);
    }}>导出当前文本</button>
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
