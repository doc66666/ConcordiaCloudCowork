import { useEffect, useState } from "react";
import { fileDrafts, downloadDraft, type FileDraft } from "./drafts";
export default function LocalDrafts({ ownerId }: { ownerId: string }) {
  const [drafts, setDrafts] = useState<FileDraft[]>([]), [error, setError] = useState("");
  useEffect(() => {
    let alive = true;
    const load = () => { void fileDrafts.list(ownerId).then(rows => { if (alive) setDrafts(rows); }).catch(() => {}); };
    load(); window.addEventListener("concordia:drafts-changed", load);
    return () => { alive = false; window.removeEventListener("concordia:drafts-changed", load); };
  }, [ownerId]);
  if (!drafts.length) return null;
  return <details className="local-drafts"><summary>本地草稿（{drafts.length}）</summary>
    <p>仅保存在此浏览器、按账号显示。失去空间权限后仍可下载已输入内容；重新打开同一文件可选择恢复。清理站点数据会删除草稿。</p>
    {error && <p role="alert">{error}</p>}
    {drafts.map(d => <div key={d.id}><strong>{d.name}</strong> · {d.source === "agent" ? "助手" : "编辑器"} · {new Date(d.updatedAt).toLocaleString()}
      {d.volatile && <em>尚未落盘，刷新会丢失；请立即下载备份。</em>}
      <button onClick={() => void downloadDraft(d).catch(e => setError(e.message))}>下载草稿</button>
      <button onClick={() => { if (window.confirm(`永久删除本机的“${d.name}”草稿？`)) void fileDrafts.remove(d.id, d.revision).catch(e => setError(e.message)); }}>删除本地草稿</button>
    </div>)}
  </details>;
}
