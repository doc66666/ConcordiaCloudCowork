// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { act, cleanup, render, screen, waitFor, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import RealtimeConnection from "./RealtimeConnection";
import { api, ApiError } from "./api";

vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()), api: { request: vi.fn(), currentUserId: vi.fn(() => null) },
}));
vi.mock("./realtime/outbox", () => ({ IndexedDbOutbox: class {
  async load() { return []; }
  async put() {}
  async remove() {}
} }));
class FakeSocket {
  static OPEN = 1;
  static instances: FakeSocket[] = [];
  readyState = 0;
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onclose: ((event?: {code:number}) => void) | null = null;
  onmessage: ((event: { data: string }) => void) | null = null;
  send = vi.fn(); close = vi.fn();
  constructor(public url: string) { FakeSocket.instances.push(this); }
}
const request = vi.mocked(api.request);
const ticket = { webSocketUrl: "ws://127.0.0.1:8082/realtime?ticket=secret", expiresInSeconds: 30, expiresAt: "2026-10-04T08:00:30Z" };
beforeEach(() => {
  request.mockReset(); request.mockResolvedValue(ticket);
  vi.mocked(api.currentUserId).mockReturnValue(null);
  FakeSocket.instances = [];
  vi.stubGlobal("WebSocket", FakeSocket);
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.useRealTimers(); });

async function editingConnection() {
  vi.mocked(api.currentUserId).mockReturnValue("8");render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button",{name:"建立实时连接"}));
  await waitFor(()=>expect(FakeSocket.instances).toHaveLength(1));const ws=FakeSocket.instances[0];
  act(()=>{ws.readyState=1;ws.onopen?.();});const join=JSON.parse(ws.send.mock.calls[0][0]);
  await act(async()=>{
    for(const [type,data,requestId] of [
      ["JOIN_ACCEPTED",{documentId:"10",accessMode:"EDIT"},join.requestId],
      ["SNAPSHOT_BEGIN",{serverSeq:"0",bytes:2},null],
      ["SNAPSHOT_CHUNK",{offset:0,payload:"AAA="},null],
      ["SNAPSHOT_END",{serverSeq:"0"},null],["SYNC_READY",{serverSeq:"0"},null],
    ]) ws.onmessage?.({data:JSON.stringify({v:"0.1",type,data,requestId})});
  });return ws;
}
it("keeps a previously authorized editor writable offline without claiming cloud save",async()=>{
  const ws=await editingConnection();act(()=>ws.onclose?.({code:1006}));
  expect((screen.getByLabelText("协作正文") as HTMLTextAreaElement).readOnly).toBe(false);
  await act(async()=>fireEvent.change(screen.getByLabelText("协作正文"),{target:{value:"offline idea"}}));
  expect((screen.getByLabelText("协作正文") as HTMLTextAreaElement).value).toBe("offline idea");
  expect(screen.getByText(/本地草稿模式/)).toBeTruthy();expect(screen.queryByText("没有待归档更新")).toBeNull();
});
it("does not reconnect or allow editing after explicit revocation",async()=>{
  const ws=await editingConnection();vi.useFakeTimers();
  await act(async()=>ws.onmessage?.({data:JSON.stringify({v:"0.1",type:"ERROR",data:{code:"DOCUMENT_NOT_ACCESSIBLE",message:"revoked",retryable:false}})}));
  await act(async()=>vi.advanceTimersByTimeAsync(60000));
  expect(FakeSocket.instances).toHaveLength(1);expect((screen.getByLabelText("协作正文") as HTMLTextAreaElement).readOnly).toBe(true);
});
it("limits automatic reconnects to three and leaves a manual retry",async()=>{
  render(<RealtimeConnection documentId={10}/>);await userEvent.click(screen.getByRole("button",{name:"建立实时连接"}));
  await waitFor(()=>expect(FakeSocket.instances).toHaveLength(1));vi.useFakeTimers();
  act(()=>FakeSocket.instances.at(-1)?.onerror?.());
  for(const delay of [1500,4000,10000]) {
    await act(async()=>vi.advanceTimersByTimeAsync(delay));act(()=>FakeSocket.instances.at(-1)?.onerror?.());
  }
  await act(async()=>vi.advanceTimersByTimeAsync(60000));
  expect(FakeSocket.instances).toHaveLength(4);expect(screen.getByText(/自动重连已暂停/)).toBeTruthy();
  expect(screen.getByRole("button",{name:"建立实时连接"})).toBeTruthy();
});

it("renders negotiated participants and clears the list on disconnect", async () => {
  vi.mocked(api.currentUserId).mockReturnValue("8");
  render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", {name:"建立实时连接"}));
  await waitFor(()=>expect(FakeSocket.instances).toHaveLength(1));
  const ws=FakeSocket.instances[0];act(()=>{ws.readyState=1;ws.onopen?.();});
  const join=JSON.parse(ws.send.mock.calls[0][0]);
  const connectionId="123e4567-e89b-12d3-a456-426614174002";
  const send=(type:string,data:object,requestId:string|null=null)=>ws.onmessage?.({data:JSON.stringify({v:"0.1",type,data,requestId})});
  await act(async()=>{
    send("HELLO",{connectionId,features:["document-presence"]});
    send("JOIN_ACCEPTED",{documentId:"10",accessMode:"VIEW"},join.requestId);
    send("SNAPSHOT_BEGIN",{serverSeq:"0",bytes:2});send("SNAPSHOT_CHUNK",{offset:0,payload:"AAA="});
    send("SNAPSHOT_END",{serverSeq:"0"});send("SYNC_READY",{serverSeq:"0"});
    send("PRESENCE_SNAPSHOT",{documentId:"10",available:true,capacityReached:false,participants:[{
      connectionId,userId:"8",clientInstanceId:join.data.clientInstanceId,anchor:null,head:null,
    }]});
  });
  await waitFor(()=>expect(screen.getByLabelText("在线协作者").textContent).toContain("当前显示 1 个在线连接"));
  expect(screen.getByLabelText("在线协作者").textContent).toContain("用户 8（当前连接）");
  await userEvent.click(screen.getByRole("button",{name:"断开连接"}));
  expect(screen.getByLabelText("在线协作者").textContent).not.toContain("用户 8");
});

it("automatically heartbeats after JOIN and disconnects a silent server without discarding local content", async () => {
  render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", {name:"建立实时连接"}));
  await waitFor(()=>expect(FakeSocket.instances).toHaveLength(1));
  const ws=FakeSocket.instances[0];act(()=>{ws.readyState=1;ws.onopen?.();});
  const join=JSON.parse(ws.send.mock.calls[0][0]);
  vi.useFakeTimers();
  await act(async()=>{
    ws.onmessage?.({data:JSON.stringify({v:"0.1",type:"HELLO",data:{heartbeatIntervalMs:500,heartbeatTimeoutMs:2000}})});
    ws.onmessage?.({data:JSON.stringify({v:"0.1",type:"JOIN_ACCEPTED",requestId:join.requestId,data:{documentId:"10",accessMode:"VIEW"}})});
  });
  await act(async()=>{await vi.advanceTimersByTimeAsync(500);});
  expect(JSON.parse(ws.send.mock.calls[1][0]).type).toBe("PING");
  await act(async()=>{await vi.advanceTimersByTimeAsync(3000);});
  expect(ws.close).toHaveBeenCalled();expect(screen.getByRole("alert").textContent).toContain("心跳超时");
});

it("uses the ticket client identity for JOIN, waits for acceptance, sends PING and closes on unmount", async () => {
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
  const join = JSON.parse(ws.send.mock.calls[0][0]);
  expect(join).toMatchObject({ v: "0.1", type: "JOIN", data: {
    documentId: "10", clientInstanceId: body.clientInstanceId, lastSeenServerSeq: "0", schemaVersion: 1,
  } });
  expect(screen.queryByRole("button", { name: "发送测试消息" })).toBeNull();
  await act(async () => { ws.onmessage?.({ data: JSON.stringify({ v: "0.1", type: "JOIN_ACCEPTED", requestId: join.requestId,
    data: { documentId: "10", accessMode: "VIEW", permissionVersion: "9", contentSyncReady: false } }) }); });
  await user.click(screen.getByRole("button", { name: "发送测试消息" }));
  expect(JSON.parse(ws.send.mock.calls[1][0])).toMatchObject({ v: "0.1", type: "PING", data: {} });
  const pong = JSON.stringify({ v: "0.1", type: "PONG", requestId: "test", data: {} });
  await act(async () => { ws.onmessage?.({ data: pong }); });
  expect(screen.getByLabelText("服务器响应").textContent).toBe(pong);
  expect(document.body.textContent).not.toContain("ticket=secret");
  view.unmount(); expect(ws.close).toHaveBeenCalled();
});

it("does not enable document actions when JOIN is rejected after the handshake", async () => {
  render(<RealtimeConnection documentId={10} />);
  await userEvent.click(screen.getByRole("button", { name: "建立实时连接" }));
  await waitFor(() => expect(FakeSocket.instances).toHaveLength(1));
  const ws = FakeSocket.instances[0];
  act(() => { ws.readyState = 1; ws.onopen?.(); });
  await act(async () => { ws.onmessage?.({ data: JSON.stringify({ v: "0.1", type: "ERROR", requestId: "test",
    data: { code: "DOCUMENT_NOT_ACCESSIBLE", message: "Document is not accessible" } }) }); });
  expect(screen.getByRole("alert").textContent).toContain("Document is not accessible");
  expect(screen.queryByRole("button", { name: "发送测试消息" })).toBeNull();
  expect(ws.close).toHaveBeenCalled();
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

it("automatic retry excludes failed endpoints but never includes the bearer ticket",async()=>{
  render(<RealtimeConnection documentId={10}/>);
  await userEvent.click(screen.getByRole("button",{name:"建立实时连接"}));
  await waitFor(()=>expect(FakeSocket.instances).toHaveLength(1));
  vi.useFakeTimers();
  request.mockResolvedValue({...ticket,webSocketUrl:"ws://127.0.0.1:8084/realtime?ticket=another-secret"});
  act(()=>FakeSocket.instances[0].onerror?.());
  await act(async()=>vi.advanceTimersByTimeAsync(1500));
  expect(FakeSocket.instances).toHaveLength(2);
  const body=JSON.parse(request.mock.calls[1][1]?.body as string);
  expect(body.failedEndpoints).toEqual(["ws://127.0.0.1:8082/realtime"]);
  expect(JSON.stringify(body)).not.toContain("secret");
  expect(FakeSocket.instances[1].url).toContain(":8084/");
});
