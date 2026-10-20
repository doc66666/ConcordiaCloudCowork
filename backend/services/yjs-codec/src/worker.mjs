import { parentPort } from "node:worker_threads";
import * as Y from "yjs";
parentPort.on("message", job => { try {
  const decode = (value, max) => {
    if (typeof value !== "string" || !value.length || value.length % 4 !== 0 || value.length > Math.ceil(max / 3) * 4)
      throw new Error("Invalid base64");
    // A repeated four-character regex group can exhaust V8's regexp stack on legal multi-MiB
    // snapshots. Check padding/length separately, then scan with a single character class.
    const unpadded = value.endsWith("==") ? value.slice(0, -2) : value.endsWith("=") ? value.slice(0, -1) : value;
    if (/[^A-Za-z0-9+/]/.test(unpadded)) throw new Error("Invalid base64");
    const bytes = Buffer.from(value, "base64");
    if (!bytes.length || bytes.length > max) throw new Error("Invalid size");
    Y.decodeUpdate(bytes); // 验证 Yjs V1 格式；不能把任意二进制当成合法正文。
    return bytes;
  };
  const { path, body } = job;
  if (path === "/validate") {
    decode(body.update, 1024 * 1024);
    parentPort.postMessage({ ok: true });
  } else if (path === "/merge-snapshots") {
    // 独立内部端点：合并后的 delta 本身可能超过单条客户端更新的 1 MiB 上限。
    // 不放宽 /validate 或 /merge 的单条更新限制。旧版服务器对新路径返回 404，不能静默忽略 delta。
    const merged = Y.mergeUpdates([decode(body.snapshot, 8 * 1024 * 1024), decode(body.delta, 8 * 1024 * 1024)]);
    if (merged.length > 8 * 1024 * 1024) throw new Error("Snapshot exceeds 8 MiB limit");
    parentPort.postMessage({ snapshot: Buffer.from(merged).toString("base64") });
  } else {
    const snapshot = decode(body.snapshot, 8 * 1024 * 1024);
    if (!Array.isArray(body.updates) || body.updates.length > 64) throw new Error("Invalid batch");
    let updateBytes = 0;
    const updates = body.updates.map(u => {
      const bytes = decode(u, 1024 * 1024);
      updateBytes += bytes.length;
      if (updateBytes > 8 * 1024 * 1024) throw new Error("Batch exceeds 8 MiB limit");
      return bytes;
    });
    const merged = Y.mergeUpdates([snapshot, ...updates]);
    if (merged.length > 8 * 1024 * 1024) throw new Error("Snapshot exceeds 8 MiB limit");
    // mergeUpdates 保留尚缺依赖的结构；不能只导出可见文本，否则会丢掉 CRDT 信息。
    if (path === "/materialize") {
      const doc = new Y.Doc();
      try { Y.applyUpdate(doc, merged); parentPort.postMessage({ text: doc.getText("content").toString() }); }
      finally { doc.destroy(); }
    } else parentPort.postMessage({ snapshot: Buffer.from(merged).toString("base64") });
  }
} catch { parentPort.postMessage({ error: "Invalid or oversized Yjs content" }); } });
