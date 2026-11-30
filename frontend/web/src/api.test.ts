import { describe, it, expect, vi } from "vitest";
import { ApiClient, ApiError, json } from "./api";
import { canEdit, invalidMoveTarget } from "./types";
import type { DocumentNode } from "./types";
import type { SessionCoordination, SessionStamp } from "./sessionSync";

const ok = (data: unknown) =>
  new Response(JSON.stringify({ code: "OK", message: "success", data }));
async function authenticated(transport: typeof fetch) {
  const client = new ApiClient((url, options) => url === "/api/v1/auth/login" ? Promise.resolve(ok(session)) : transport(url, options));
  await client.login("test@example.test", "password"); return client;
}

describe("ordinary file transport", () => {
  it("keeps browser multipart boundaries and sends a file without JSON encoding", async () => {
    const transport = vi.fn<typeof fetch>().mockResolvedValue(ok({ id: 1, type: "FILE" }));
    const body = new FormData(); body.append("file", new Blob(["hello"]), "hello.txt");
    await (await authenticated(transport)).request("/workspaces/1/files", { method: "POST", body });
    expect(new Headers(transport.mock.calls[0][1]?.headers).has("Content-Type")).toBe(false);
    expect(transport.mock.calls[0][1]?.body).toBe(body);
  });
  it("returns binary downloads but still handles JSON authorization failures", async () => {
    const transport = vi.fn<typeof fetch>().mockResolvedValueOnce(new Response(new Uint8Array([0, 255, 13])))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: "WORKSPACE_NOT_FOUND", message: "denied" }), { status: 404 }));
    const client = await authenticated(transport);
    expect(new Uint8Array(await (await client.download("/workspaces/1/files/2/content")).arrayBuffer())).toEqual(new Uint8Array([0, 255, 13]));
    await expect(client.download("/workspaces/1/files/2/content")).rejects.toMatchObject({ status: 404 });
  });
});
const fail = (status: number, code: string) =>
  new Response(JSON.stringify({ code, message: code, data: null }), { status });
const session = {
  id: 1,
  email: "test@example.test",
  displayName: "Test",
  accessToken: "memory-only-token",
  expiresIn: 86400,
};

describe("API contract", () => {
  it("never bootstraps a cookie implicitly for an unauthenticated business request", async () => {
    const transport = vi.fn<typeof fetch>(); const client = new ApiClient(transport);
    await expect(client.request("/workspaces", json("POST", { name: "stale callback" }))).rejects.toMatchObject({code:"SESSION_CHANGED"});
    expect(transport).not.toHaveBeenCalled();
  });
  it("never replays an old write after refresh returns a different user or login family", async () => {
    for (const replacement of [{ ...session, id: 2, sessionId: "B" }, { ...session, sessionId: "B" }]) {
      const transport = vi.fn<typeof fetch>().mockResolvedValueOnce(ok({ ...session, sessionId: "A" }))
        .mockResolvedValueOnce(fail(401, "UNAUTHORIZED")).mockResolvedValueOnce(ok(replacement));
      const client = new ApiClient(transport); await client.login("a", "password");
      await expect(client.request("/workspaces", json("POST", { name: "old intent" }))).rejects.toMatchObject({ code: "SESSION_CHANGED" });
      expect(transport).toHaveBeenCalledTimes(3); expect(client.currentUserId()).toBeNull();
    }
  });
  it("blocks a stale-tab logout even if the change notification was missed", async () => {
    let stamp: SessionStamp | null = null;
    const bus: SessionCoordination = { read: () => stamp, write: value => { stamp = value; }, subscribe: () => () => {} };
    const transport = vi.fn<typeof fetch>().mockResolvedValue(ok({ ...session, sessionId: "A" }));
    const client = new ApiClient(transport, bus); await client.login("a", "password");
    stamp = { epoch: "other-login", userId: "2", sessionId: "B" };
    await expect(client.logout()).rejects.toMatchObject({ code: "SESSION_CHANGED" });
    expect(transport).toHaveBeenCalledTimes(1); expect(stamp.sessionId).toBe("B");
  });
  it("discards old responses after a new login even when the transport ignores abort", async () => {
    let finish!: (response: Response) => void;
    const transport = vi.fn<typeof fetch>().mockResolvedValueOnce(ok(session))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce(ok({ ...session, id: 2 }));
    const client = new ApiClient(transport); await client.login("a", "password");
    const old = client.request("/workspaces"); await client.login("b", "password"); finish(ok(["private A"]));
    await expect(old).rejects.toMatchObject({ code: "SESSION_CHANGED" }); expect(client.currentUserId()).toBe("2");
  });
  it("registers without publishing a session or retrying via refresh", async () => {
    const transport = vi.fn<typeof fetch>().mockResolvedValueOnce(ok(true))
      .mockResolvedValueOnce(fail(409, "EMAIL_ALREADY_EXISTS"));
    const client = new ApiClient(transport); client.onSession = vi.fn();
    expect(await client.register(" new@example.test ", " password-123 ", " Alice ")).toBe(true);
    expect(transport.mock.calls[0][0]).toBe("/api/v1/auth/register");
    expect(JSON.parse(String(transport.mock.calls[0][1]?.body))).toEqual({
      email:"new@example.test", password:" password-123 ", displayName:"Alice",
    });
    await expect(client.register("new@example.test", "password-123", "Alice")).rejects.toMatchObject({ status:409 });
    expect(client.onSession).not.toHaveBeenCalled();
    expect(transport).toHaveBeenCalledTimes(2);
  });
  it("bounds stalled requests without replaying writes or clearing a valid login", async () => {
    vi.useFakeTimers();
    const transport=vi.fn<typeof fetch>().mockResolvedValueOnce(ok(session)).mockImplementation((_url,options)=>new Promise((_resolve,reject)=>{
      options?.signal?.addEventListener("abort",()=>reject(new DOMException("Aborted","AbortError")),{once:true});
    }));
    const client=new ApiClient(transport);client.onSession=vi.fn();
    try {
      await client.login("test@example.test","password");
      const assertion=expect(client.request("/workspaces",json("POST",{name:"keep me"}))).rejects.toMatchObject({code:"REQUEST_TIMEOUT"});
      await vi.advanceTimersByTimeAsync(12000);await assertion;
      expect(transport).toHaveBeenCalledTimes(2);expect(client.onSession).not.toHaveBeenCalledWith(null);
    } finally {vi.useRealTimers();}
  });
  it("unwraps envelopes and sends bearer credentials without persisting tokens", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(ok(session))
      .mockResolvedValueOnce(ok([]));
    const client = new ApiClient(transport);
    await client.login(" test@example.test ", "password");
    expect(await client.request("/workspaces")).toEqual([]);
    expect(JSON.parse(transport.mock.calls[0][1]!.body as string).email).toBe(
      "test@example.test",
    );
    expect(
      new Headers(transport.mock.calls[1][1]?.headers).get("Authorization"),
    ).toBe("Bearer memory-only-token");
    expect(transport.mock.calls[1][1]?.credentials).toBe("same-origin");
  });
  it("shares one in-flight refresh across parallel callers", async () => {
    let complete!: (response: Response) => void;
    const transport = vi.fn<typeof fetch>().mockImplementation(
      () =>
        new Promise((resolve) => {
          complete = resolve;
        }),
    );
    const client = new ApiClient(transport);
    const first = client.refresh();
    const second = client.refresh();
    expect(first).toBe(second);
    complete(ok(session));
    await Promise.all([first, second]);
    expect(transport).toHaveBeenCalledTimes(1);
  });
  it("refreshes a 401 once but never loops", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(fail(401, "UNAUTHORIZED"))
      .mockResolvedValueOnce(ok(session))
      .mockResolvedValueOnce(fail(401, "UNAUTHORIZED"));
    await expect(
      (await authenticated(transport)).request("/workspaces"),
    ).rejects.toMatchObject({ status: 401 });
    expect(transport).toHaveBeenCalledTimes(3);
  });
  it("does not retry destructive writes on conflicts or transport errors", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValue(fail(409, "DOCUMENT_VERSION_CONFLICT"));
    await expect(
      (await authenticated(transport)).request("/workspaces/1/nodes/2?rowVersion=0", {
        method: "DELETE",
      }),
    ).rejects.toBeInstanceOf(ApiError);
    expect(transport).toHaveBeenCalledTimes(1);
    const disconnected = vi
      .fn<typeof fetch>()
      .mockRejectedValue(new TypeError("offline"));
    await expect(
      (await authenticated(disconnected)).request(
        "/workspaces",
        json("POST", { name: "test" }),
      ),
    ).rejects.toThrow("请先刷新确认结果");
    expect(disconnected).toHaveBeenCalledTimes(1);
  });
  it("reports non-JSON gateway failures and clears invalid sessions", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(new Response("Bad Gateway", { status: 502 }))
      .mockResolvedValueOnce(fail(401, "INVALID_REFRESH_TOKEN"));
    const client = await authenticated(transport);
    client.onSession = vi.fn();
    await expect(client.request("/workspaces")).rejects.toMatchObject({
      code: "SERVICE_UNAVAILABLE",
    });
    await expect(client.refresh()).rejects.toMatchObject({ status: 401 });
    expect(client.onSession).toHaveBeenCalledWith(null);
  });
  it("only clears local session when server logout succeeds", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(ok(session))
      .mockResolvedValueOnce(fail(503, "DATABASE_ERROR"))
      .mockResolvedValueOnce(ok(true));
    const client = new ApiClient(transport);
    client.onSession = vi.fn();
    await client.login("test@example.test", "password");
    await expect(client.logout()).rejects.toMatchObject({ status: 503 });
    expect(client.onSession).not.toHaveBeenCalledWith(null);
    await client.logout();
    expect(client.onSession).toHaveBeenCalledWith(null);
  });
  it("retries logout with the refresh cookie when the bearer has expired", async () => {
    const transport = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(ok(session))
      .mockResolvedValueOnce(fail(401, "UNAUTHORIZED"))
      .mockResolvedValueOnce(ok(true));
    const client = new ApiClient(transport);
    client.onSession = vi.fn();
    await client.login("test@example.test", "password");
    await client.logout();
    expect(
      new Headers(transport.mock.calls[1][1]?.headers).get("Authorization"),
    ).toBe("Bearer memory-only-token");
    expect(
      new Headers(transport.mock.calls[2][1]?.headers).has("Authorization"),
    ).toBe(false);
    expect(transport.mock.calls[2][1]?.credentials).toBe("same-origin");
    expect(client.onSession).toHaveBeenLastCalledWith(null);
  });
});

describe("file-tree UI guards", () => {
  it("allows ancestors and similar labels, rejects self, descendants and files", () => {
    const source = { path: "w7.n20", type: "FOLDER" } as DocumentNode;
    expect(invalidMoveTarget(source, source)).toBe(true);
    expect(invalidMoveTarget(source, { ...source, path: "w7.n20.n30" })).toBe(
      true,
    );
    expect(invalidMoveTarget(source, { ...source, path: "w7.n200" })).toBe(
      false,
    );
    expect(
      invalidMoveTarget(
        { ...source, path: "w7.n10.n20" },
        { ...source, path: "w7.n10" },
      ),
    ).toBe(false);
    expect(
      invalidMoveTarget(source, {
        ...source,
        path: "w7.n30",
        type: "DOCUMENT",
      }),
    ).toBe(true);
  });
  it("does not show mutation actions for viewers", () => {
    expect(canEdit("VIEWER")).toBe(false);
    for (const role of ["OWNER", "ADMIN", "EDITOR"] as const)
      expect(canEdit(role)).toBe(true);
  });
});
