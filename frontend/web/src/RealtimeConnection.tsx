import { useEffect, useRef, useState } from "react";
import { api, ApiError, errorText, json } from "./api";
import { Alert } from "./components";
import { YjsDocument } from "./realtime/YjsDocument";
import type { OnlineParticipant } from "./realtime/presence";
import type { RecoveryDraft } from "./realtime/outbox";
import CodeEditor, { type CodeEditorHandle } from "./CodeEditor";
import { personLabel, usePeople } from "./people";
import { useFileEditLease } from "./file-editing/useFileEditLease";

type Ticket = {
  webSocketUrl: string;
  expiresAt: string;
  expiresInSeconds: number;
};
function exportText(text: string, filename: string) {
  const url = URL.createObjectURL(
    new Blob([text], { type: "text/plain;charset=utf-8" }),
  );
  const anchor = window.document.createElement("a");
  anchor.href = url;
  anchor.download = filename;
  anchor.click();
  URL.revokeObjectURL(url);
}

function deviceId() {
  const key = "ccw.device-id";
  try {
    const saved = localStorage.getItem(key);
    if (
      saved &&
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(
        saved,
      )
    )
      return saved;
    const id = crypto.randomUUID();
    localStorage.setItem(key, id); // 只保存设备标识，不保存票据或连接 URL。
    return id;
  } catch {
    return crypto.randomUUID();
  }
}

export default function RealtimeConnection({
  documentId,
  workspaceId,
  name = "文档",
  autoConnect = false,
  active = true,
  onDirty,
}: {
  documentId: number;
  workspaceId?: number;
  name?: string;
  autoConnect?: boolean;
  active?: boolean;
  onDirty?: (dirty: boolean) => void;
}) {
  const [status, setStatus] = useState("尚未连接");
  const [error, setError] = useState("");
  const editorView = useRef<CodeEditorHandle>(null);
  const [position, setPosition] = useState([1, 1]);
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
  const editing = useFileEditLease(workspaceId ?? 0, documentId, canDraft && editable && !!workspaceId, active, "documents");
  const [recoveryNotice, setRecoveryNotice] = useState("");
  const [drafts, setDrafts] = useState<RecoveryDraft[]>([]);
  const retries = useRef(0);
  const failedEndpoints = useRef<string[]>([]);
  const retryTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [participants, setParticipants] = useState<OnlineParticipant[]>([]);
  const [presenceAvailable, setPresenceAvailable] = useState(false);
  const [presenceCapacity, setPresenceCapacity] = useState(false);
  const people = usePeople(
    workspaceId,
    participants.map((p) => p.userId),
  );
  const dirtyCallback = useRef(onDirty);
  dirtyCallback.current = onDirty;
  useEffect(() => {
    dirtyCallback.current?.(unsaved > 0 || !!(error && canDraft));
  }, [unsaved, error, canDraft]);
  useEffect(() => {
    if (!active) document.current?.setSelection(null, null);
  }, [active]);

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
    setParticipants([]);
    setPresenceAvailable(false);
    const ws = socket.current;
    socket.current = null;
    if (ws) {
      ws.onopen = ws.onclose = ws.onerror = ws.onmessage = null;
      ws.close();
    }
  }
  useEffect(() => {
    setCanDraft(false);
    setEditable(false);
    setText("");
    setDrafts([]);
    setRecoveryNotice("");
    retries.current = 0;
    clientId.current = null;
    failedEndpoints.current = [];
    return () => {
      dispose();
      document.current?.destroy();
      document.current = null;
    };
  }, [documentId]);
  useEffect(() => {
    if (!autoConnect) return;
    const start = setTimeout(() => void connect(), 0);
    return () => clearTimeout(start);
  }, [documentId, autoConnect]);
  useEffect(() => {
    if (!unsaved && !(error && canDraft)) return;
    const warn = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [unsaved, error, canDraft]);

  async function connect(automatic = false) {
    if (pending.current || socket.current) return;
    if (!automatic) {
      retries.current = 0;
      failedEndpoints.current = [];
    }
    dispose();
    const current = generation.current;
    const controller = new AbortController();
    abort.current = controller;
    pending.current = true;
    setBusy(true);
    setConnected(false);
    setError("");
    setStatus("正在连接…");
    let attemptedEndpoint: string | null = null;
    function fail(message: string, retryable = true) {
      if (current !== generation.current) return;
      if (
        retryable &&
        attemptedEndpoint &&
        !failedEndpoints.current.includes(attemptedEndpoint)
      ) {
        failedEndpoints.current = [
          ...failedEndpoints.current,
          attemptedEndpoint,
        ].slice(-3);
      }
      dispose();
      setBusy(false);
      setConnected(false);
      setStatus("连接失败");
      setError(message);
      if (!retryable) {
        setEditable(false);
        document.current?.setWriteAllowed(false);
        return;
      }
      if (retries.current < 3) {
        const delay = [1500, 4000, 10000][retries.current++];
        setStatus(
          `同步暂时中断，正在准备第 ${retries.current}/3 次自动重连；已打开的可编辑文档可继续写本地草稿。`,
        );
        retryTimer.current = setTimeout(() => void connect(true), delay);
      } else
        setStatus(
          "自动重连已暂停。草稿仍保留，可手动重试或导出；尚未确认云端保存。",
        );
    }
    timer.current = setTimeout(
      () => fail("文档连接超时，请检查网络后重试。已输入的内容请先保留或导出。"),
      10000,
    );
    try {
      const owner = api.currentUserId?.();
      if (owner && !document.current) {
        const editor = new YjsDocument(String(documentId), owner);
        document.current = editor;
        editor.onChange = (value, count, synchronized) => {
          editorView.current?.setText(value);
          setText(value);
          setUnsaved(count);
          setReady(synchronized);
        };
        editor.onPresence = (members, available, capacity) => {
          setParticipants(members);
          setPresenceAvailable(available);
          setPresenceCapacity(capacity);
        };
        editor.onRecovery = (saved, message) => {
          setDrafts(saved);
          setRecoveryNotice(message);
        };
        editor.onFailure = (error) => fail(error.message);
        try {
          await editor.initialize();
        } catch (error) {
          editor.destroy();
          document.current = null;
          throw error;
        }
        if (current !== generation.current) return;
        clientId.current = editor.clientId;
      }
      if (document.current)
        document.current.onFailure = (error) => fail(error.message);
      clientId.current ??= crypto.randomUUID();
      const ticket = await api.request<Ticket>(
        `/documents/${documentId}/ws-tickets`,
        {
          ...json("POST", {
            deviceId: deviceId(),
            clientInstanceId: clientId.current,
            ...(failedEndpoints.current.length
              ? { failedEndpoints: failedEndpoints.current }
              : {}),
          }),
          signal: controller.signal,
        },
      );
      if (current !== generation.current) return;
      setStatus("正在连接文档…");
      attemptedEndpoint = ticket.webSocketUrl.split("?")[0]; // 保持注册元数据原样，不携带 ticket。
      const ws = new WebSocket(ticket.webSocketUrl);
      ws.binaryType = "arraybuffer";
      const joinRequestId = crypto.randomUUID();
      let joined = false;
      let heartbeatMs = 10000,
        heartbeatTimeoutMs = 30000,
        lastServerAt = Date.now();
      socket.current = ws;
      ws.onopen = () => {
        if (current !== generation.current) {
          ws.close();
          return;
        }
        setStatus("连接成功，正在载入文档…");
        document.current?.attach((message) => {
          if (ws.readyState === WebSocket.OPEN)
            ws.send(
              typeof message === "string" ? message : message.slice().buffer,
            );
        });
        ws.send(
          JSON.stringify({
            v: "0.1",
            type: "JOIN",
            requestId: joinRequestId,
            data: {
              documentId: String(documentId),
              clientInstanceId: clientId.current,
              lastSeenServerSeq: "0",
              schemaVersion: 1,
              recoveryAware: true,
            },
          }),
        );
      };
      let incoming = Promise.resolve();
      ws.onmessage = (event) => {
        incoming = incoming.then(async () => {
          if (current !== generation.current) return;
          lastServerAt = Date.now();
          try {
            if (event.data instanceof ArrayBuffer) {
              document.current?.receiveBinary(event.data);
              return;
            }
            if (typeof event.data !== "string")
              throw new Error("Unsupported frame");
            const message = JSON.parse(event.data);
            if (
              message?.v !== "0.1" ||
              typeof message.type !== "string" ||
              !message.data
            ) {
              fail("服务器返回了无法识别的实时协议消息。");
              return;
            }
            if (message.type === "HELLO") {
              const interval = Number(message.data.heartbeatIntervalMs),
                timeout = Number(message.data.heartbeatTimeoutMs);
              if (
                Number.isInteger(interval) &&
                interval >= 100 &&
                interval <= 40000
              )
                heartbeatMs = interval;
              if (
                Number.isInteger(timeout) &&
                timeout >= 1000 &&
                timeout <= 120000
              )
                heartbeatTimeoutMs = timeout;
            }
            if (
              message.type === "JOIN_ACCEPTED" &&
              message.requestId === joinRequestId &&
              message.data.documentId === String(documentId)
            ) {
              joined = true;
              if (timer.current) clearTimeout(timer.current);
              pending.current = false;
              setBusy(false);
              setConnected(true);
              setStatus("正在同步正文…");
              setEditable(message.data.accessMode !== "VIEW");
              document.current?.setWriteAllowed(
                message.data.accessMode !== "VIEW",
              );
              if (heartbeatTimer.current) clearInterval(heartbeatTimer.current);
              heartbeatTimer.current = setInterval(() => {
                if (current !== generation.current) return;
                if (Date.now() - lastServerAt > heartbeatTimeoutMs * 1.5) {
                  fail("连接心跳超时，本地未保存内容仍保留，请重连。");
                  return;
                }
                if (ws.readyState === WebSocket.OPEN)
                  ws.send(
                    JSON.stringify({
                      v: "0.1",
                      type: "PING",
                      requestId: crypto.randomUUID(),
                      data: {},
                    }),
                  );
              }, heartbeatMs);
            } else if (message.type === "ERROR") {
              const description =
                typeof message.data.message === "string"
                  ? message.data.message.slice(0, 256)
                  : "实时请求失败";
              const terminal = [
                "AUTH_REQUIRED",
                "DOCUMENT_NOT_ACCESSIBLE",
                "READ_ONLY",
                "PROTOCOL_VERSION_UNSUPPORTED",
                "MALFORMED_CONTROL_FRAME",
              ].includes(String(message.data.code));
              fail(
                message.data.code === "RECOVERY_IN_PROGRESS"
                  ? "文档正在恢复或需要处理，本地草稿不会自动丢弃。"
                  : description,
                !terminal,
              );
              return;
            }
            await document.current?.receiveControl(message.type, message.data);
            if (message.type === "SYNC_READY") {
              setStatus("正文同步完成，可以协作编辑");
              setCanDraft(true);
              retries.current = 0;
              failedEndpoints.current = [];
            }
          } catch (failure) {
            fail(errorText(failure).slice(0, 256));
          }
        });
      };
      ws.onerror = () =>
        fail(
          "握手失败：请检查服务、票据有效期与允许的页面来源。重试会申请新票据。",
        );
      ws.onclose = (event) => {
        if (current !== generation.current) return;
        fail(
          "连接已断开，未确认保存的内容仍保留。",
          ![4400, 4401, 4403, 4406, 1000].includes(event?.code),
        );
      };
    } catch (e) {
      fail(
        e instanceof ApiError
          ? errorText(e)
          : "无法建立连接，请检查服务后重试。",
        !(e instanceof ApiError && [400, 401, 403, 404].includes(e.status)),
      );
    }
  }

  return (
    <section ref={editing.root} className="document-editor" aria-label="文档编辑器">
      <Alert message={editing.notice} />
      <div className="editor-toolbar">
        <span className={`save-state ${ready ? "synced" : ""}`} role="status">
          {unsaved ? "正在保存…" : ready ? "已保存到云端" : status}
        </span>
        <div className="editor-people" aria-label="在线协作者">
          {presenceAvailable ? (
            participants.map((p) => (
              <span
                className="collaborator"
                key={p.connectionId}
                style={{ borderColor: p.color }}
                title={personLabel(people[p.userId]) + (p.self ? " · 我" : "")}
              >
                <i style={{ background: p.color }} />
                {people[p.userId]?.displayName || "协作成员"}
                {p.self ? "（我）" : ""}
              </span>
            ))
          ) : (
            <small>{connected ? "在线状态暂不可用" : "连接中"}</small>
          )}
          {presenceCapacity && <small>已显示 32 个连接</small>}
        </div>
        <button className="text-button" onClick={() => exportText(text, name)}>
          导出文本
        </button>
        {!connected && (
          <button
            className="secondary"
            disabled={busy}
            onClick={() => void connect()}
          >
            {busy ? "正在连接…" : "建立实时连接"}
          </button>
        )}
      </div>
      <Alert message={error} />
      {recoveryNotice && (
        <p className="editor-notice" role="status">
          {recoveryNotice}
        </p>
      )}
      {!ready && canDraft && editable && (
        <p className="editor-notice">
          离线草稿模式 · 可以继续输入，尚未保存到云端。
        </p>
      )}
      {drafts
        .filter((d) => d.text)
        .map((draft) => (
          <details className="recovery-draft" key={draft.id}>
            <summary>
              恢复前草稿 · {new Date(draft.createdAt).toLocaleString()}
            </summary>
            <textarea
              aria-label="恢复前草稿"
              readOnly
              value={draft.text}
              rows={8}
            />
            <button
              onClick={() => exportText(draft.text, `${name}-recovery.txt`)}
            >
              导出恢复前草稿
            </button>
            <p>对照正文保留需要的片段，不会自动覆盖其他人的修改。</p>
          </details>
        ))}
      <CodeEditor
        ref={editorView}
        text={text}
        name={name}
        readOnly={!canDraft || !editable || (!!workspaceId && !editing.granted)}
        participants={participants}
        people={people}
        onPosition={(line, column) => setPosition([line, column])}
        onSelection={(start, end) => document.current?.setSelection(start, end)}
        onEdit={(_value, edits) => {
          if (workspaceId && !editing.granted) { editorView.current?.setText(text); return; }
          try {
            document.current?.applyEdits(edits);
          } catch (failure) {
            setError(errorText(failure));
            queueMicrotask(() => editorView.current?.setText(text));
          }
        }}
      />
      <footer className="editor-status">
        <span>
          行 {position[0]}，列 {position[1]}
        </span>
        <span>{editable ? "可编辑" : "只读"} · UTF-8</span>
        <span>
          {unsaved
            ? `${unsaved} 项修改等待云端确认`
            : ready
              ? "实时同步"
              : "等待同步"}
        </span>
      </footer>
    </section>
  );
}
