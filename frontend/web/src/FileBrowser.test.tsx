// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import FileBrowser from "./FileBrowser";
import { api, ApiError } from "./api";
import type { DocumentNode, Workspace } from "./types";

vi.mock("./api", async (importOriginal) => ({
  ...(await importOriginal<typeof import("./api")>()),
  api: { currentUserId: () => "11", request: vi.fn(), download: vi.fn() },
}));
const request = vi.mocked(api.request);
const workspace: Workspace = {
  id: 7,
  name: "测试空间",
  description: null,
  currentUserRole: "OWNER",
  rowVersion: 0,
};
const node: DocumentNode = {
  id: 10,
  workspaceId: 7,
  parentId: null,
  name: "项目说明",
  type: "DOCUMENT",
  path: "w7.n10",
  rowVersion: 3,
  createdAt: "2026-10-04T00:00:00Z",
  updatedAt: "2026-10-04T00:00:00Z",
  createdBy: 8,
};
beforeEach(() => {
  request.mockReset();
  vi.mocked(api.download).mockReset();
  request.mockResolvedValue([node]);
  HTMLDialogElement.prototype.showModal = function () {
    this.setAttribute("open", "");
  };
  HTMLDialogElement.prototype.close = function () {
    this.removeAttribute("open");
  };
});
afterEach(cleanup);

describe("file manager interactions", () => {
  it("keeps document editors mounted while switching in-page tabs", async () => {
    const second={...node,id:11,name:"第二份文档"};
    request.mockImplementation(async path=>{if(path.endsWith("ws-tickets"))throw new Error("offline");return [node,second];});
    const user=userEvent.setup();render(<FileBrowser workspace={workspace}/>);
    await user.click(await screen.findByRole("button",{name:node.name}));
    const editor=screen.getByLabelText("协作正文");
    await user.click(screen.getByRole("button",{name:second.name}));
    expect(screen.getAllByRole("tab")).toHaveLength(2);
    expect(document.body.contains(editor)).toBe(true);
    await user.click(screen.getByRole("tab",{name:node.name}));
    expect(screen.getByRole("tabpanel").contains(editor)).toBe(true);
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  it("blocks repeated filename/download clicks while a download is pending", async () => {
    const user = userEvent.setup(); request.mockResolvedValue([{ ...node, type: "FILE" }]);
    let reject!: (error: Error) => void;
    vi.mocked(api.download).mockImplementation(() => new Promise((_resolve, fail) => { reject = fail; }));
    render(<FileBrowser workspace={workspace} />);
    const name = await screen.findByRole("button", { name: "项目说明" });
    const download = screen.getByRole("button", { name: "下载 项目说明" });
    await user.click(download);
    expect(name).toHaveProperty("disabled", true);
    expect(download).toHaveProperty("disabled", true);
    await user.click(name); await user.click(download);
    expect(api.download).toHaveBeenCalledTimes(1);
    reject(new Error("暂时不可用"));
    await screen.findByRole("alert");
    expect(name).toHaveProperty("disabled", false);
  });
  it("uploads one selected file as multipart and refreshes the directory", async () => {
    const user = userEvent.setup();
    request.mockImplementation(async (_path, options) => options?.method === "POST" ? { ...node, type: "FILE" } : [node]);
    render(<FileBrowser workspace={workspace} />);
    await screen.findByRole("button", { name: "项目说明" });
    await user.upload(screen.getByLabelText("上传文件"), new File(["hello"], "hello.txt", { type: "text/plain" }));
    await waitFor(() => expect(request).toHaveBeenCalledWith("/workspaces/7/files", { method: "POST", body: expect.any(FormData) }));
    expect(await screen.findByRole("status")).toHaveProperty("textContent", expect.stringContaining("文件已上传"));
  });
  it("ordinary files download without entering the collaboration editor and viewers cannot upload", async () => {
    const user = userEvent.setup(); request.mockResolvedValue([{ ...node, type: "FILE" }]);
    vi.mocked(api.download).mockRejectedValueOnce(new ApiError("FILE_STORAGE_UNAVAILABLE", 503, "offline"));
    render(<FileBrowser workspace={{ ...workspace, currentUserRole: "VIEWER" }} />);
    await user.click(await screen.findByRole("button", { name: "下载 项目说明" }));
    expect(api.download).toHaveBeenCalledWith("/workspaces/7/files/10/content");
    expect(await screen.findByRole("alert")).toBeTruthy();
    expect(screen.queryByLabelText("上传文件")).toBeNull();
    expect(screen.queryByRole("heading", { name: "协作正文" })).toBeNull();
  });
  it("shows actual metadata and the collaboration entry, and viewers have no write actions", async () => {
    const user = userEvent.setup();
    render(
      <FileBrowser workspace={{ ...workspace, currentUserRole: "VIEWER" }} />,
    );
    await user.click(await screen.findByRole("button", { name: "项目说明" }));
    expect(screen.getByRole("tab", { name: "项目说明" })).toBeTruthy();
    expect(screen.queryByRole("dialog")).toBeNull();
    expect(screen.getByLabelText("协作正文")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "新建文档" })).toBeNull();
    expect(screen.queryByRole("button", { name: "删除 项目说明" })).toBeNull();
  });
  it("requires exact name confirmation and sends the displayed row version on deletion", async () => {
    const user = userEvent.setup();
    request.mockImplementation(async (_path, options) =>
      options?.method === "DELETE" ? true : [node],
    );
    render(<FileBrowser workspace={workspace} />);
    await user.click(
      await screen.findByRole("button", { name: "删除 项目说明" }),
    );
    const confirm = screen.getByRole("button", { name: "确认永久删除" });
    expect((confirm as HTMLButtonElement).disabled).toBe(true);
    await user.type(screen.getByLabelText("输入完整名称以确认"), "项目说明");
    await user.click(confirm);
    await waitFor(() =>
      expect(request).toHaveBeenCalledWith(
        "/workspaces/7/nodes/10?rowVersion=3",
        { method: "DELETE" },
      ),
    );
    expect(await screen.findByRole("status")).toHaveProperty(
      "textContent",
      expect.stringContaining("永久删除"),
    );
  });
  it("cancelling deletion never sends a write request", async () => {
    const user = userEvent.setup();
    render(<FileBrowser workspace={workspace} />);
    await user.click(
      await screen.findByRole("button", { name: "删除 项目说明" }),
    );
    await user.click(screen.getByRole("button", { name: "取消" }));
    expect(request).toHaveBeenCalledTimes(1);
  });
  it("preserves rename conflict instead of overwriting or retrying", async () => {
    const user = userEvent.setup();
    request.mockImplementation(async (_path, options) => {
      if (options?.method === "PATCH")
        throw new ApiError("DOCUMENT_VERSION_CONFLICT", 409, "conflict");
      return [node];
    });
    render(<FileBrowser workspace={workspace} />);
    await user.click(
      await screen.findByRole("button", { name: "重命名 项目说明" }),
    );
    await user.clear(screen.getByLabelText("名称"));
    await user.type(screen.getByLabelText("名称"), "新的说明");
    await user.click(screen.getByRole("button", { name: "保存" }));
    expect(await screen.findByRole("alert")).toHaveProperty(
      "textContent",
      expect.stringContaining("DOCUMENT_VERSION_CONFLICT"),
    );
    expect(
      request.mock.calls.filter(([, options]) => options?.method === "PATCH"),
    ).toHaveLength(1);
  });
  it("does not truncate a full directory page and uses the final ID for the next page", async () => {
    const user = userEvent.setup();
    const page = Array.from({ length: 100 }, (_, i) => ({
      ...node,
      id: i + 1,
      name: `文件${i + 1}`,
    }));
    request.mockImplementation(async (path) =>
      path.includes("afterId=100")
        ? [{ ...node, id: 101, name: "文件101" }]
        : page,
    );
    render(<FileBrowser workspace={workspace} />);
    await user.click(
      await screen.findByRole("button", { name: "加载更多文件" }),
    );
    expect(await screen.findByRole("button", { name: "文件101" })).toBeTruthy();
    expect(request).toHaveBeenCalledWith(
      "/workspaces/7/nodes?limit=100&afterId=100",
    );
    expect(screen.queryByRole("button", { name: "加载更多文件" })).toBeNull();
  });
  it("selecting the current root again does not disable the move confirmation", async () => {
    const user = userEvent.setup();
    render(<FileBrowser workspace={workspace} />);
    await user.click(
      await screen.findByRole("button", { name: "移动 项目说明" }),
    );
    await waitFor(() =>
      expect(
        (
          screen.getByRole("button", {
            name: "移动到此目录",
          }) as HTMLButtonElement
        ).disabled,
      ).toBe(false),
    );
    // The second root button belongs to the move dialog, after the main breadcrumb.
    await user.click(
      screen.getAllByRole("button", { name: "空间根目录" }).at(-1)!,
    );
    expect(
      (
        screen.getByRole("button", {
          name: "移动到此目录",
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(false);
  });
});
