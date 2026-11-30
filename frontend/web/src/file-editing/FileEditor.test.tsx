// @vitest-environment jsdom
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import FileEditor from "./FileEditor";
import { webcrypto } from "node:crypto";
import "fake-indexeddb/auto";
import { fileDrafts } from "./drafts";
import { api, ApiError } from "../api";
import type { DocumentNode } from "../types";
const editorTexts = vi.hoisted(() => vi.fn());
Object.defineProperty(crypto, "subtle", { value: webcrypto.subtle, configurable: true });
Blob.prototype.arrayBuffer = function () { return new Promise((resolve, reject) => {
  const r = new FileReader(); r.onload = () => resolve(r.result as ArrayBuffer); r.onerror = reject; r.readAsArrayBuffer(this);
}); };
vi.mock("../api", async original => ({ ...(await original<typeof import("../api")>()), api: { request: vi.fn(), currentUserId: () => "1" } }));
vi.mock("../CodeEditor", () => ({ default: ({ text, readOnly, onEdit }: any) => { editorTexts(text); return <textarea data-file-edit-content aria-label="文本正文" value={text} readOnly={readOnly} onChange={e => onEdit(e.target.value)} />; } }));
vi.mock("./RichEditor", () => ({ default: () => null }));
const node = { id: 9, name: "readme.md", parentId: null, rowVersion: 2 } as DocumentNode;
function load(saveResult: unknown = { ...node, rowVersion: 3 }, content = "# 标题") {
  vi.mocked(api.request).mockImplementation(async (path, options) => {
    if (path.includes("/edit-lease")) return options?.method === "DELETE" ? true : { token: "lease-test", mode: "HUMAN", expiresAt: new Date(Date.now() + 30000).toISOString() } as any;
    if (options?.method === "PUT") { if (saveResult instanceof Error) throw saveResult; return saveResult as any; }
    if (path.includes("/content")) return { arrayBuffer: async () => new TextEncoder().encode(content).buffer } as any;
    return node as any;
  });
}
async function edit(user: ReturnType<typeof userEvent.setup>, text: string) {
  const input = await screen.findByLabelText("文本正文");
  await user.click(input);
  await waitFor(() => expect((input as HTMLTextAreaElement).readOnly).toBe(false));
  await user.type(input, text);
}
afterEach(() => { cleanup(); vi.resetAllMocks(); });
it("restores a draft after unmount and keeps newer server versions read-only", async () => {
  const saved = { id: crypto.randomUUID(), revision: crypto.randomUUID(), ownerId: "1", workspaceId: 7, nodeId: 9,
    name: "readme.md", rowVersion: 1, updatedAt: Date.now(), source: "human" as const,
    content: { kind: "text" as const, text: "must survive forced logout", bom: false, crlf: false } };
  await fileDrafts.save(saved); load();
  // Slow storage must never expose a publish action for a conflicting draft.
  let resume!: () => void;
  const pending = new Promise<void>(resolve => { resume = resolve; });
  const saveDraft = fileDrafts.save.bind(fileDrafts);
  const delayedSave = vi.spyOn(fileDrafts, "save").mockImplementationOnce(async draft => {
    await pending;
    return saveDraft(draft);
  });
  try {
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={vi.fn()} onSaved={vi.fn()} />);
  await userEvent.setup().click(await screen.findByRole("button", { name: "恢复本地草稿" }));
  expect((screen.getByLabelText("文本正文") as HTMLTextAreaElement).value).toBe("must survive forced logout");
  expect((screen.getByLabelText("文本正文") as HTMLTextAreaElement).readOnly).toBe(true);
  expect(screen.queryByRole("button", { name: "保存" })).toBeNull();
  expect(screen.getByRole("button", { name: "下载当前内容" })).toBeTruthy();
  } finally {
    resume();
    delayedSave.mockRestore();
  }
  await screen.findByText("本地草稿已恢复");
  for (const draft of await fileDrafts.list("1")) await fileDrafts.remove(draft.id, draft.revision);
});
it("saves using the version paired with the loaded bytes and clears dirty only on success", async () => {
  load();
  const onDirty = vi.fn(), onSaved = vi.fn(), user = userEvent.setup();
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={onDirty} onSaved={onSaved} />);
  await edit(user, "修改");
  await user.click(screen.getByRole("button", { name: "保存" }));
  await screen.findByText("已保存到空间");
  expect(api.request).toHaveBeenCalledWith("/workspaces/7/files/9/content?rowVersion=2&leaseToken=lease-test", expect.objectContaining({ method: "PUT", body: expect.any(FormData), signal: expect.any(AbortSignal) }));
  expect(onSaved).toHaveBeenCalledWith(expect.objectContaining({ rowVersion: 3 }));
  expect(onDirty).toHaveBeenLastCalledWith(false);
});
it("conflict leaves edits dirty and does not reload or overwrite", async () => {
  load(new ApiError("DOCUMENT_VERSION_CONFLICT", 409, "conflict"));
  const onDirty = vi.fn(), user = userEvent.setup();
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={onDirty} onSaved={vi.fn()} />);
  await edit(user, "保留我");
  await user.click(screen.getByRole("button", { name: "保存" }));
  await screen.findByRole("alert");
  await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("未覆盖服务器内容"));
  expect((screen.getByLabelText("文本正文") as HTMLTextAreaElement).value).toContain("保留我");
  expect(onDirty).toHaveBeenLastCalledWith(true);
  expect(vi.mocked(api.request).mock.calls.filter(([path]) => path.includes("/content"))).toHaveLength(2);
});
it("viewer gets a read-only editor and no save action", async () => {
  load(); render(<FileEditor workspaceId={7} node={node} canEdit={false} onDirty={vi.fn()} onSaved={vi.fn()} />);
  expect((await screen.findByLabelText("文本正文") as HTMLTextAreaElement).readOnly).toBe(true);
  expect(screen.queryByRole("button", { name: "保存" })).toBeNull();
  expect(vi.mocked(api.request).mock.calls.some(([path]) => path.includes("/edit-lease"))).toBe(false);
});

it("keeps a dirty local draft when a newer server version arrives", async () => {
  load(); const user = userEvent.setup(), onDirty = vi.fn(), onSaved = vi.fn();
  const view = render(<FileEditor workspaceId={7} node={node} canEdit onDirty={onDirty} onSaved={onSaved} />);
  await edit(user, "本地草稿");
  view.rerender(<FileEditor workspaceId={7} node={{ ...node, rowVersion: 3 }} canEdit onDirty={onDirty} onSaved={onSaved} />);
  await screen.findByText(/服务器已有新版本/);
  expect((screen.getByLabelText("文本正文") as HTMLTextAreaElement).value).toContain("本地草稿");
  expect(vi.mocked(api.request).mock.calls.filter(([path]) => path.includes("/content"))).toHaveLength(1);
});

it("does not acquire a lease merely by opening or hiding a tab", async () => {
  load(); const props = { workspaceId: 7, node, canEdit: true, onDirty: vi.fn(), onSaved: vi.fn() };
  const view = render(<FileEditor {...props} />);
  const input = await screen.findByLabelText("文本正文");
  expect((input as HTMLTextAreaElement).readOnly).toBe(true);
  expect(vi.mocked(api.request).mock.calls.some(([path]) => path.includes("/edit-lease"))).toBe(false);
  view.rerender(<FileEditor {...props} active={false} />);
  await userEvent.setup().click(input);
  expect(vi.mocked(api.request).mock.calls.some(([path]) => path.includes("/edit-lease"))).toBe(false);
});

it("normalizes downloaded CRLF for the editor and preserves CRLF in saved bytes", async () => {
  load({ ...node, rowVersion: 3 }, "第一行\r\n第二行\r\n");
  const user = userEvent.setup();
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={vi.fn()} onSaved={vi.fn()} />);
  const input = await screen.findByLabelText("文本正文");
  expect(editorTexts).toHaveBeenLastCalledWith("第一行\n第二行\n");
  await user.click(input);
  await waitFor(() => expect((input as HTMLTextAreaElement).readOnly).toBe(false));
  await user.clear(input); await user.type(input, "修改一行{Enter}修改二行");
  await user.click(screen.getByRole("button", { name: "保存" }));
  await screen.findByText("已保存到空间");
  const [, request] = vi.mocked(api.request).mock.calls.find(([path, options]) => path.includes("/content") && options?.method === "PUT")!;
  const blob = (request!.body as FormData).get("file") as Blob;
  const bytes = await new Promise<string>((resolve, reject) => {
    const reader = new FileReader(); reader.onload = () => resolve(String(reader.result)); reader.onerror = reject; reader.readAsText(blob);
  });
  expect(bytes).toBe("修改一行\r\n修改二行");
});
