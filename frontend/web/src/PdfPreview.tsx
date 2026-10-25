import { useEffect, useRef, useState } from "react";
import type { PDFDocumentProxy, RenderTask } from "pdfjs-dist";
import workerUrl from "pdfjs-dist/build/pdf.worker.min.mjs?url";
import { Alert } from "./components";

/** Render pages as pixels; no document scripts, links or embedded attachments are executed. */
export default function PdfPreview({ url }: { url: string }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [document, setDocument] = useState<PDFDocumentProxy | null>(null),
    [page, setPage] = useState(1),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(true);
  useEffect(() => {
    let cancelled = false,
      passwordRequired = false,
      loading: ReturnType<typeof import("pdfjs-dist").getDocument> | undefined;
    setDocument(null);
    setPage(1);
    setBusy(true);
    setError("");
    void (async () => {
      try {
        const pdf = await import("pdfjs-dist");
        if (cancelled) return;
        pdf.GlobalWorkerOptions.workerSrc = workerUrl;
        loading = pdf.getDocument({
          url,
          maxImageSize: 16 * 1024 * 1024,
          enableXfa: false,
        });
        loading.onPassword = () => {
          passwordRequired = true;
          setError("此 PDF 需要密码，请下载后打开。");
          setBusy(false);
          void loading?.destroy();
        };
        const result = await loading.promise;
        if (!cancelled) setDocument(result);
      } catch (e) {
        if (!cancelled && !passwordRequired) {
          setError(
            e instanceof Error ? e.message : "PDF 无法预览，请下载查看。",
          );
          setBusy(false);
        }
      }
    })();
    return () => {
      cancelled = true;
      void loading?.destroy();
    };
  }, [url]);
  useEffect(() => {
    if (!document) return;
    let cancelled = false,
      task: RenderTask | undefined;
    setBusy(true);
    setError("");
    void (async () => {
      try {
        const p = await document.getPage(page);
        if (cancelled || !canvas.current) return;
        const base = p.getViewport({ scale: 1 });
        const scale = Math.min(1.5, 1400 / Math.max(base.width, base.height));
        const viewport = p.getViewport({ scale });
        const target = canvas.current;
        target.width = Math.ceil(viewport.width);
        target.height = Math.ceil(viewport.height);
        task = p.render({ canvas: target, viewport });
        await task.promise;
        if (!cancelled) setBusy(false);
      } catch (e) {
        if (!cancelled) {
          setError(e instanceof Error ? e.message : "PDF 页面渲染失败。");
          setBusy(false);
        }
      }
    })();
    return () => {
      cancelled = true;
      task?.cancel();
    };
  }, [document, page]);
  return (
    <div className="pdf-reader">
      <div className="sheet-tabs">
        <button
          disabled={!document || page <= 1 || busy}
          onClick={() => setPage((p) => p - 1)}
        >
          上一页
        </button>
        <span>
          第 {page} / {document?.numPages ?? "—"} 页
        </span>
        <button
          disabled={!document || page >= document.numPages || busy}
          onClick={() => setPage((p) => p + 1)}
        >
          下一页
        </button>
        {busy && <small role="status">正在渲染 PDF…</small>}
      </div>
      <Alert message={error} />
      <div className="pdf-pages">
        <canvas ref={canvas} aria-label={`PDF 第 ${page} 页`} />
      </div>
    </div>
  );
}
