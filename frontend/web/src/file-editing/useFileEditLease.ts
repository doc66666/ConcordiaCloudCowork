import { useEffect, useRef, useState } from "react";
import { api, ApiError } from "../api";
import { acquireFileLease, renewFileLease, releaseFileLease, leaseRenewDelay, type FileLease } from "./fileLease";

type Coordinator = {
  focus: (value: boolean) => void;
  withLease: <T>(action: (lease: FileLease, signal: AbortSignal) => Promise<T>) => Promise<T>;
};
const contents = ".cm-content, .rich-document, .editable-grid input, [data-file-edit-content]";

/** A tab being mounted is not activity. Only focused content holds a human permit. */
export function useFileEditLease(workspaceId: number, nodeId: number, enabled: boolean, active: boolean, resource = "files") {
  const root = useRef<HTMLElement>(null), manager = useRef<Coordinator | null>(null);
  const [granted, setGranted] = useState(false), [notice, setNotice] = useState("");
  useEffect(() => {
    const identity = api.currentUserId(), clientId = crypto.randomUUID();
    let alive = true, focused = false, saving = 0, failed = false;
    let lease: FileLease | null = null, queue: Promise<unknown> = Promise.resolve();
    let renewal: ReturnType<typeof setTimeout> | undefined, expiry: ReturnType<typeof setTimeout> | undefined;
    const operations = new Set<AbortController>();
    const usable = () => alive && enabled && active && identity !== null && api.currentUserId() === identity;
    const enqueue = <T,>(action: () => Promise<T>) => { const next = queue.then(action); queue = next.catch(() => {}); return next; };
    const timers = () => { clearTimeout(renewal); clearTimeout(expiry); };
    const publish = (allowed: boolean, text: string) => { if (alive) { setGranted(allowed); setNotice(text); } };
    const release = async (value: FileLease) => {
      // If identity has changed the old token must not be sent as the new user; TTL recovers it.
      if (api.currentUserId() === identity) await releaseFileLease(workspaceId, nodeId, value.token, resource).catch(() => {});
    };
    const drop = async () => { timers(); const old = lease; lease = null; publish(false, ""); if (old) await release(old); };
    const reject = (error: unknown) => {
      failed = true; timers(); const old = lease; lease = null;
      for (const operation of operations) operation.abort();
      publish(false, error instanceof ApiError && error.code === "FILE_EDIT_BUSY"
        ? "Agent 正在独占编辑此文件，暂时不能编辑或保存。已有修改仍保留；稍后点击编辑区重试。"
        : "编辑许可暂时不可用，已暂停编辑。已有修改仍保留，请点击编辑区重试或下载备份。");
      if (old) void release(old);
    };
    const install = (value: FileLease) => {
      timers(); lease = value;
      if (Date.parse(value.expiresAt) <= Date.now()) { reject(new Error("expired")); return; }
      publish(true, "");
      expiry = setTimeout(() => {
        if (lease?.token === value.token) reject(new Error("expired"));
      }, Math.max(0, Date.parse(value.expiresAt) - Date.now()));
      renewal = setTimeout(() => { void enqueue(async () => {
        if (!usable() || (!focused && saving === 0)) { await drop(); return; }
        const previous = lease;
        if (!previous) return;
        try {
          const next = await renewFileLease(workspaceId, nodeId, previous.token, undefined, resource);
          // An expiry, blur or unmount while the renewal was in flight cannot resurrect activity.
          if (!usable() || lease?.token !== previous.token || (!focused && saving === 0)) { await release(next); return; }
          install(next);
        } catch (error) { reject(error); }
      }); }, leaseRenewDelay(value));
    };
    const reconcile = async () => {
      if (!usable() || (!focused && saving === 0)) { await drop(); return; }
      if (lease || failed) return;
      publish(false, "正在申请编辑许可，请稍候…");
      try {
        // Do not abort on blur: receive the token so a late successful acquisition can be released.
        const acquired = await acquireFileLease(workspaceId, nodeId, clientId, "HUMAN", undefined, resource);
        if (!usable() || (!focused && saving === 0)) { await release(acquired); publish(false, ""); return; }
        install(acquired);
      } catch (error) { reject(error); }
    };
    const focus = (value: boolean) => {
      focused = value && usable() && document.visibilityState !== "hidden";
      if (focused) failed = false;
      if (!focused && saving === 0) publish(false, "");
      void enqueue(reconcile);
    };
    const controller: Coordinator = {
      focus,
      async withLease(action) {
        if (!usable()) throw new Error("文件当前不能保存，请重新进入编辑区。");
        saving++; failed = false;
        const operation = new AbortController(); operations.add(operation);
        try {
          await enqueue(reconcile);
          const current = lease;
          if (!usable() || !current || operation.signal.aborted || Date.parse(current.expiresAt) <= Date.now())
            throw new Error("未取得有效编辑许可，当前修改仍保留。");
          return await action(current, operation.signal);
        } finally { operations.delete(operation); saving--; void enqueue(reconcile); }
      },
    };
    manager.current = controller; publish(false, "");
    const inContent = () => {
      const element = document.activeElement;
      return document.hasFocus() && element instanceof HTMLElement && root.current?.contains(element) && Boolean(element.closest(contents));
    };
    const onFocus = () => focus(Boolean(inContent()));
    // A rich-text toolbar click or moving between cells may change activeElement in a microtask.
    const onBlur = () => { queueMicrotask(() => { if (alive) onFocus(); }); };
    const onPointer = (event: Event) => {
      if (event.target instanceof Element && event.target.closest(contents)) {
        // Lets a still-focused, denied editor be retried without changing tabs.
        queueMicrotask(() => { if (alive) onFocus(); });
      }
    };
    const onWindowBlur = () => focus(false);
    const onVisibility = () => document.visibilityState === "hidden" ? focus(false) : onFocus();
    const element = root.current;
    element?.addEventListener("focusin", onFocus); element?.addEventListener("focusout", onBlur);
    element?.addEventListener("pointerdown", onPointer);
    window.addEventListener("blur", onWindowBlur); window.addEventListener("focus", onFocus);
    document.addEventListener("visibilitychange", onVisibility);
    if (enabled && active) onFocus();
    return () => {
      alive = false; focused = false; timers();
      for (const operation of operations) operation.abort();
      if (manager.current === controller) manager.current = null;
      element?.removeEventListener("focusin", onFocus); element?.removeEventListener("focusout", onBlur);
      element?.removeEventListener("pointerdown", onPointer);
      window.removeEventListener("blur", onWindowBlur); window.removeEventListener("focus", onFocus);
      document.removeEventListener("visibilitychange", onVisibility);
      void enqueue(drop);
    };
  }, [workspaceId, nodeId, enabled, active, resource]);
  return { root, granted: enabled && active && granted, notice,
    withLease: <T,>(action: (lease: FileLease, signal: AbortSignal) => Promise<T>) => {
      if (!manager.current) return Promise.reject<T>(new Error("编辑器尚未就绪，请稍后重试。"));
      return manager.current.withLease(action);
    } };
}
