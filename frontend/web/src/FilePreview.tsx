import { useEffect, useState } from "react";
import { api, errorText } from "./api";
import type { DocumentNode } from "./types";
import { Alert } from "./components";
import CodeEditor from "./CodeEditor";
import PdfPreview from "./PdfPreview";
import { parseCsv, type SheetPreview } from "./preview";

export default function FilePreview({
  workspaceId,
  node,
}: {
  workspaceId: number;
  node: DocumentNode;
}) {
  const [url, setUrl] = useState(""),
    [kind, setKind] = useState("loading"),
    [text, setText] = useState(""),
    [error, setError] = useState("");
  const [sheets, setSheets] = useState<SheetPreview[]>([]),
    [sheet, setSheet] = useState(0);
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    setKind("loading");
    setError("");
    setUrl("");
    setText("");
    setSheets([]);
    setSheet(0);
    const abort = new AbortController();
    let objectUrl = "",
      worker: Worker | undefined,
      timer: ReturnType<typeof setTimeout> | undefined;
    void (async () => {
      try {
        const blob = await api.request<Blob>(
          `/workspaces/${workspaceId}/files/${node.id}/content`,
          { signal: abort.signal },
          true,
        );
        if (abort.signal.aborted) return;
        const ext = node.name.split(".").at(-1)?.toLowerCase() ?? "";
        const bytes = await blob.arrayBuffer();
        if (abort.signal.aborted) return;
        const head = new Uint8Array(bytes.slice(0, 16));
        const signature = String.fromCharCode(...head);
        const imageType =
          head[0] === 137 && signature.slice(1, 4) === "PNG"
            ? "image/png"
            : head[0] === 255 && head[1] === 216
              ? "image/jpeg"
              : signature.startsWith("GIF8")
                ? "image/gif"
                : signature.startsWith("RIFF") &&
                    signature.slice(8, 12) === "WEBP"
                  ? "image/webp"
                  : "";
        const mime =
          imageType ||
          (signature.startsWith("%PDF-")
            ? "application/pdf"
            : "application/octet-stream");
        objectUrl = URL.createObjectURL(new Blob([bytes], { type: mime }));
        setUrl(objectUrl);
        if (imageType) {
          setKind("image");
          return;
        }
        if (mime === "application/pdf") {
          setKind("pdf");
          return;
        }
        if (ext === "xlsx") {
          if (blob.size > 5 * 1024 * 1024)
            throw new Error("表格超过 5 MiB，请下载查看。");
          worker = new Worker(
            new URL("./spreadsheet.worker.ts", import.meta.url),
            { type: "module" },
          );
          timer = setTimeout(() => {
            worker?.terminate();
            setError("表格解析超时，请下载查看。");
            setKind("unsupported");
          }, 8000);
          worker.onmessage = (e) => {
            if (abort.signal.aborted) return;
            clearTimeout(timer);
            worker?.terminate();
            if (e.data.error) {
              setError(e.data.error);
              setKind("unsupported");
            } else {
              setSheets(e.data.sheets);
              setKind("table");
            }
          };
          worker.onerror = () => {
            if (abort.signal.aborted) return;
            clearTimeout(timer);
            worker?.terminate();
            setError("表格解析失败，请下载查看。");
            setKind("unsupported");
          };
          worker.postMessage(bytes, [bytes]);
          return;
        }
        if (
          [
            "txt",
            "md",
            "markdown",
            "json",
            "csv",
            "java",
            "py",
            "js",
            "ts",
            "jsx",
            "tsx",
            "html",
            "css",
            "xml",
            "yaml",
            "yml",
            "sql",
            "log",
            "rs",
            "go",
            "c",
            "cpp",
            "h",
            "sh",
          ].includes(ext)
        ) {
          if (blob.size > 2 * 1024 * 1024)
            throw new Error("文本超过 2 MiB，请下载查看。");
          const content = new TextDecoder("utf-8", { fatal: true }).decode(
            bytes,
          );
          if (ext === "csv") {
            setSheets([{ name: node.name, rows: parseCsv(content) }]);
            setKind("table");
          } else {
            setText(content);
            setKind("text");
          }
          return;
        }
        setKind("unsupported");
      } catch (e) {
        if (!abort.signal.aborted) {
          setError(errorText(e));
          setKind("error");
        }
      }
    })();
    return () => {
      abort.abort();
      worker?.terminate();
      clearTimeout(timer);
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [workspaceId, node.id, node.name, revision]);
  return (
    <section className="file-preview" aria-label={`预览 ${node.name}`}>
      <header className="preview-toolbar">
        <span>{node.name} · 只读预览</span>
        {url && (
          <a className="secondary" href={url} download={node.name}>
            下载原文件
          </a>
        )}
      </header>
      <Alert message={error} />
      {kind === "loading" && (
        <p className="preview-empty" role="status">
          正在加载预览…
        </p>
      )}
      {kind === "image" && (
        <div className="image-preview">
          <img
            src={url}
            alt={node.name}
            onError={() => {
              setKind("error");
              setError("图片无法解码，文件可能损坏。可以重新加载或下载检查。");
            }}
          />
        </div>
      )}
      {kind === "pdf" && <PdfPreview url={url} />}
      {kind === "text" && <CodeEditor text={text} readOnly name={node.name} />}
      {kind === "table" && (
        <>
          <div className="sheet-tabs">
            {sheets.map((s, i) => (
              <button
                className={i === sheet ? "active" : ""}
                key={i}
                onClick={() => setSheet(i)}
              >
                {s.name}
              </button>
            ))}
            <small>预览前 10 张表，每表最多 500 行 × 50 列；不计算公式。</small>
          </div>
          <div className="spreadsheet-preview">
            <table>
              <tbody>
                {sheets[sheet]?.rows.map((row, i) => (
                  <tr key={i}>
                    <th>{i + 1}</th>
                    {row.map((cell, j) => (
                      <td key={j}>{cell}</td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
      {kind === "error" && (
        <div className="preview-empty">
          <h3>暂时无法预览</h3>
          <p>检查网络或访问权限后，可以重新加载。</p>
          <button
            className="secondary"
            onClick={() => setRevision((v) => v + 1)}
          >
            重新加载预览
          </button>
        </div>
      )}
      {kind === "unsupported" && (
        <div className="preview-empty">
          <h3>此文件暂不支持在线预览</h3>
          <p>
            可以下载原文件，在本机应用中打开。支持图片、PDF、UTF-8 文本、CSV 和
            XLSX 预览。
          </p>
        </div>
      )}
    </section>
  );
}
