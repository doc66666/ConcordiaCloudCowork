// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { act, cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import RealtimeConnection from "./RealtimeConnection";
import { api, ApiError } from "./api";

vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()), api: { request: vi.fn() },
}));
class FakeSocket {
  static OPEN = 1;
  static instances: FakeSocket[] = [];
  readyState = 0;
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onclose: (() => void) | null = null;
  onmessage: ((event: { data: string }) => void) | null = null;
  send = vi.fn(); close = vi.fn();
  constructor(public url: string) { FakeSocket.instances.push(this); }
}
const request = vi.mocked(api.request);
const ticket = { webSocketUrl: "ws://127.0.0.1:8082/realtime?ticket=secret", expiresInSeconds: 30, expiresAt: "2026-10-04T08:00:30Z" };
beforeEach(() => {
  request.mockReset(); request.mockResolvedValue(ticket);
  FakeSocket.instances = [];
  vi.stubGlobal("WebSocket", FakeSocket);
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it("requests a ticket before opening WebSocket, sends echo, and closes on unmount", async () => {
  const user = userEvent.setup();
  const view = render(<RealtimeConnection documentId={10} />);
  expect(FakeSocket.instances).toHaveLength(0);
  await user.click(screen.getByRole("button", { name: "建立实时连接" }));
  await waitFor(() => expect(FakeSocket.instances).toHaveLength(1));
  expect(request.mock.calls[0][0]).toBe("/documents/10/ws-tickets");
  const body = JSON.parse(request.mock.calls[0][1]?.body as string);
  expect(body.deviceId).toMatch(/^[0-9a-f-]{36}$/);
  expect(body.clientInstanceId).toMatch(/^[0-9a-f-]{36}$/);
  const ws = FakeSocket.instances[0];
  expect(ws.url).toBe(ticket.webSocketUrl);
  act(() => { ws.readyState = 1; ws.onopen?.(); });
  await user.click(screen.getByRole("button", { name: "发送测试消息" }));
  expect(ws.send).toHaveBeenCalledWith("连接测试");
  act(() => ws.onmessage?.({ data: "服务器收到：连接测试" }));
  expect(screen.getByLabelText("服务器回显").textContent).toBe("服务器收到：连接测试");
  expect(document.body.textContent).not.toContain("ticket=secret");
  view.unmount(); expect(ws.close).toHaveBeenCalled();
});

it("does not create a socket after permission rejection", async () => {
  request.mockRejectedValue(new ApiError("DOCUMENT_NOT_FOUND", 404, "missing"));
  render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", { name: "建立实时连接" }));
  expect(await screen.findByRole("alert")).toBeTruthy();
  expect(FakeSocket.instances).toHaveLength(0);
});

it("ignores a ticket response that arrives after closing the document", async () => {
  let resolve!: (value: typeof ticket) => void;
  request.mockReturnValue(new Promise((r) => { resolve = r; }));
  const view = render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", { name: "建立实时连接" }));
  view.unmount();
  await act(async () => resolve(ticket));
  expect(FakeSocket.instances).toHaveLength(0);
});

it("requests a fresh ticket when retrying after handshake failure", async () => {
  render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", { name: "建立实时连接" }));
  await waitFor(() => expect(FakeSocket.instances).toHaveLength(1));
  act(() => FakeSocket.instances[0].onerror?.());
  await userEvent.click(screen.getByRole("button", { name: "建立实时连接" }));
  await waitFor(() => expect(request).toHaveBeenCalledTimes(2));
  expect(FakeSocket.instances[0].close).toHaveBeenCalled();
  expect(FakeSocket.instances).toHaveLength(2);
});
