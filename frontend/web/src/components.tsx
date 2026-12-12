import { useEffect, useRef, useId } from "react";
import type { ReactNode } from "react";

export function Icon({
  name,
  size = 18,
}: {
  name:
    | "eye"
    | "eyeOff"
    | "forward"
    | "pause"
    | "play"
    | "sparkles"
    | "list"
    | "upload"
    | "folder"
    | "file"
    | "plus"
    | "arrow"
    | "refresh"
    | "grid"
    | "logout"
    | "search"
    | "edit"
    | "move"
    | "trash"
    | "close"
    | "menu"
    | "chat"
    | "people"
    | "download";
  size?: number;
}) {
  const paths: Record<string, ReactNode> = {
    eye: (
      <>
        <path d="M2 12q10-15 20 0-10 15-20 0Z" />
        <circle cx="12" cy="12" r="3" />
      </>
    ),
    eyeOff: (
      <path d="m3 3 18 18M9 5q7-2 13 7l-3 4M6 7l-4 5q6 10 15 6M10 10a3 3 0 0 0 4 4" />
    ),
    forward: <path d="M4 12h16m-7-7 7 7-7 7" />,
    pause: <path strokeWidth="3" d="M8 5v14M16 5v14" />,
    play: <path fill="currentColor" d="M7 4l13 8-13 8Z" />,
    sparkles: (
      <path d="M10 4C9 11 8 12 2 13c6 1 7 2 8 9 1-7 2-8 8-9-6-1-7-2-8-9ZM18 2v7M14.5 5.5h7M19 17v4M17 19h4" />
    ),
    list: <path d="M8 5h13M8 12h13M8 19h13M3 5h.5M3 12h.5M3 19h.5" />,
    upload: <path d="M12 16V3m-5 5 5-5 5 5M4 16v4h16v-4" />,
    download: <path d="M12 3v12m-5-5 5 5 5-5M4 17v4h16v-4" />,
    menu: <path d="M4 6h16M4 12h16M4 18h16" />,
    chat: <path d="M4 4h16v12H9l-5 4V4Z M8 8h8M8 12h5" />,
    people: (
      <>
        <circle cx="9" cy="8" r="3" />
        <path d="M3 21v-3a6 6 0 0 1 12 0v3M16 5a3 3 0 0 1 0 6M18 15a5 5 0 0 1 3 5" />
      </>
    ),
    folder: <path d="M3 7V5h6l2 2h10v13H3V7Z" />,
    file: (
      <>
        <path d="M5 3h9l5 5v13H5V3Z M14 3v6h5" />
        <path d="M9 13h6M9 17h5" />
      </>
    ),
    plus: <path d="M12 5v14M5 12h14" />,
    arrow: <path d="m9 5 7 7-7 7" />,
    refresh: (
      <>
        <path d="M20 10a8 8 0 1 0-1 7M20 4v6h-6" />
      </>
    ),
    grid: (
      <>
        <rect x="3" y="3" width="7" height="7" rx="1" />
        <rect x="14" y="3" width="7" height="7" rx="1" />
        <rect x="3" y="14" width="7" height="7" rx="1" />
        <rect x="14" y="14" width="7" height="7" rx="1" />
      </>
    ),
    logout: <path d="M10 4H4v16h6M9 12h12m-5-5 5 5-5 5" />,
    search: (
      <>
        <circle cx="10" cy="10" r="6" />
        <path d="m15 15 5 5" />
      </>
    ),
    edit: <path d="m4 16 12-12 4 4-12 12H4v-4Z M13 7l4 4" />,
    move: <path d="M3 7V5h6l2 2h10v13H3V7Z M8 13h8m-3-3 3 3-3 3" />,
    trash: <path d="M3 6h18M9 6V3h6v3M6 6l1 15h10l1-15M10 10v7M14 10v7" />,
    close: <path d="m6 6 12 12M6 18 18 6" />,
  };
  return (
    <svg
      aria-hidden="true"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.65"
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      {paths[name]}
    </svg>
  );
}
export function Logo() {
  return (
    <span className="brand">
      <img src="/favicon.svg" alt="" />
      Concordia
    </span>
  );
}

/** Decorative file identity; the adjacent filename remains the accessible name. */
export function FileGlyph({
  name,
  folder = false,
}: {
  name: string;
  folder?: boolean;
}) {
  const ext = name.split(".").at(-1)?.toLowerCase() ?? "";
  const kind = folder
    ? "folder"
    : ["xlsx", "xls", "csv"].includes(ext)
      ? "sheet"
      : ["png", "jpg", "jpeg", "gif", "webp", "svg"].includes(ext)
        ? "image"
        : ext === "pdf"
          ? "pdf"
          : [
                "java",
                "ts",
                "tsx",
                "js",
                "jsx",
                "py",
                "rs",
                "go",
                "json",
                "html",
                "css",
                "sql",
              ].includes(ext)
            ? "code"
            : "text";
  return (
    <span className={`file-glyph glyph-${kind}`} aria-hidden="true">
      {folder ? (
        <Icon name="folder" size={17} />
      ) : (
        <span>
          {kind === "code"
            ? "‹›"
            : kind === "sheet"
              ? "▦"
              : kind === "image"
                ? "▧"
                : kind === "pdf"
                  ? "P"
                  : "≡"}
        </span>
      )}
    </span>
  );
}

export function Modal({
  title,
  children,
  close,
  busy = false,
}: {
  title: string;
  children: ReactNode;
  close: () => void;
  busy?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const titleId = useId();
  useEffect(() => {
    const dialog = ref.current!;
    const previous = document.activeElement as HTMLElement | null;
    dialog.showModal();
    dialog
      .querySelector<HTMLElement>(
        "input:not([disabled]), select:not([disabled]), textarea:not([disabled])",
      )
      ?.focus();
    return () => {
      dialog.close();
      if (previous?.isConnected) previous.focus();
    };
  }, []);
  return (
    <dialog
      ref={ref}
      className="modal"
      aria-labelledby={titleId}
      onCancel={(e) => {
        e.preventDefault();
        if (!busy) close();
      }}
    >
      <div className="modal-head">
        <h2 id={titleId}>{title}</h2>
        <button
          className="icon-button"
          aria-label="关闭窗口"
          disabled={busy}
          onClick={close}
        >
          <Icon name="close" />
        </button>
      </div>
      {children}
    </dialog>
  );
}
export function Alert({ message }: { message: string }) {
  return message ? (
    <div className="alert" role="alert">
      {message}
    </div>
  ) : null;
}
