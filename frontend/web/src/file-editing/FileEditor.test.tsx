// @vitest-environment jsdom
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, expect, it, vi } from "vitest";
import FileEditor from "./FileEditor";
import { api, ApiError } from "../api";
import type { DocumentNode } from "../types";
vi.mock("../api", async original => ({ ...(await original<typeof import("../api")>()), api: { request: vi.fn() } }));
vi.mock("../CodeEditor", () => ({ default: ({ text, readOnly, onEdit }: any) => <textarea aria-label="文本正文" value={text} readOnly={readOnly} onChange={e => onEdit(e.target.value)} /> }));
vi.mock("./RichEditor", () => ({ default: () => null }));
const node = { id: 9, name: "readme.md", parentId: null, rowVersion: 2 } as DocumentNode;
function load() { vi.mocked(api.request).mockResolvedValueOnce(node).mockResolvedValueOnce({ arrayBuffer: async () => new TextEncoder().encode("# 标题").buffer }); }
afterEach(() => { cleanup(); vi.resetAllMocks(); });
it("saves using the version paired with the loaded bytes and clears dirty only on success", async () => {
  load(); vi.mocked(api.request).mockResolvedValueOnce({ ...node, rowVersion: 3 });
  const onDirty = vi.fn(), onSaved = vi.fn(), user = userEvent.setup();
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={onDirty} onSaved={onSaved} />);
  await user.type(await screen.findByLabelText("文本正文"), "修改");
  await user.click(screen.getByRole("button", { name: "保存" }));
  await screen.findByText("已保存到空间");
  expect(api.request).toHaveBeenLastCalledWith("/workspaces/7/files/9/content?rowVersion=2", expect.objectContaining({ method: "PUT", body: expect.any(FormData) }));
  expect(onSaved).toHaveBeenCalledWith(expect.objectContaining({ rowVersion: 3 }));
  expect(onDirty).toHaveBeenLastCalledWith(false);
});
it("conflict leaves edits dirty and does not reload or overwrite", async () => {
  load(); vi.mocked(api.request).mockRejectedValueOnce(new ApiError("DOCUMENT_VERSION_CONFLICT", 409, "conflict"));
  const onDirty = vi.fn(), user = userEvent.setup();
  render(<FileEditor workspaceId={7} node={node} canEdit onDirty={onDirty} onSaved={vi.fn()} />);
  await user.type(await screen.findByLabelText("文本正文"), "保留我");
  await user.click(screen.getByRole("button", { name: "保存" }));
  await screen.findByRole("alert");
  await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("未覆盖服务器内容"));
  expect((screen.getByLabelText("文本正文") as HTMLTextAreaElement).value).toContain("保留我");
  expect(onDirty).toHaveBeenLastCalledWith(true);
  expect(api.request).toHaveBeenCalledTimes(3);
});
it("viewer gets a read-only editor and no save action", async () => {
  load(); render(<FileEditor workspaceId={7} node={node} canEdit={false} onDirty={vi.fn()} onSaved={vi.fn()} />);
  expect((await screen.findByLabelText("文本正文") as HTMLTextAreaElement).readOnly).toBe(true);
  expect(screen.queryByRole("button", { name: "保存" })).toBeNull();
});
