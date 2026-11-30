import type { Envelope, Session } from "./types";
import { browserSessionCoordination, type SessionCoordination, type SessionStamp } from "./sessionSync";

export class ApiError extends Error {
  constructor(
    public code: string,
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
const messages: Record<string, string> = {
  AUTH_STATE_UNAVAILABLE: "登录状态校验暂时不可用，请稍后重试；当前内容仍保留。",
  NOT_FOUND: "请求的资源不存在，请刷新后重试。",
  METHOD_NOT_ALLOWED: "此操作不适用于当前接口，请刷新页面后重试。",
  UNSUPPORTED_MEDIA_TYPE: "提交的数据格式不受支持，请检查文件或请求格式。",
  SESSION_CHANGED: "登录身份已变化，本次操作已停止。请确认当前账号后重新操作；已发送的修改请核对结果。",
  EMAIL_ALREADY_EXISTS: "这个邮箱已经注册，请直接登录。",
  INVALID_CREDENTIALS: "邮箱或密码不正确。",
  FILE_TOO_LARGE: "单个文件不能超过 10 MiB。",
  FILE_STORAGE_UNAVAILABLE: "文件存储暂时不可用，请稍后再试。",
  INVALID_FILE_UPLOAD: "请选择一个需要上传的文件。",
  FILE_EDIT_BUSY: "文件正被人工编辑或助手独占。请对方将光标移出编辑区，或等待助手结束后重试。",
  FILE_EDIT_LEASE_LOST: "编辑许可已失效，未覆盖服务器文件。请保留草稿，重新获取许可后再保存。",
  INVALID_REFRESH_TOKEN: "登录已过期，请重新登录。",
  REFRESH_TOKEN_REUSED: "会话已失效，请重新登录。",
  UNAUTHORIZED: "登录已过期，请重新登录。",
  DOCUMENT_ALREADY_EXISTED: "当前目录已有同名文件或文件夹，请换一个名称。",
  DOCUMENT_VERSION_CONFLICT: "节点已被修改，请关闭窗口并刷新目录后再操作。",
  DOCUMENT_MOVE_INVALID_TARGET: "不能将文件夹移到自身或它的后代中。",
  DOCUMENT_PARENT_NOT_FOLDER: "目标必须是文件夹。",
  DOCUMENT_PARENT_NOT_FOUND: "目标文件夹已不存在，请刷新目录。",
  DOCUMENT_NOT_FOUND: "节点已不存在或不可见，请刷新目录。",
  DOCUMENT_DELETE_LIMIT_EXCEEDED: "子树超过同步删除上限，未删除任何节点。",
  DOCUMENT_TREE_BUSY: "空间正在处理其他操作，请稍后再试。",
  DOCUMENT_LOCK_UNAVAILABLE: "锁服务暂时不可用，此次操作未执行。",
  WORKSPACE_FORBIDDEN: "你没有此操作的权限。",
  WORKSPACE_MEMBER_NOT_FOUND: "该成员已不在空间中，请刷新列表。",
  WORKSPACE_MEMBER_CONFLICT: "成员信息已发生变化，请刷新后再操作。",
  INVALID_MEMBER_ROLE: "不支持该角色，不能通过此操作转让所有权。",
  WORKSPACE_NOT_FOUND: "空间不存在或你已无权访问。",
  WORKSPACE_VERSION_CONFLICT: "空间已被其他成员修改，请刷新后再操作。",
  INVITEE_UNAVAILABLE: "未找到可邀请的账号，请检查邮箱，并确认对方已注册。",
  INVITATION_NOT_FOUND: "邀请不存在或你无权查看，请确认当前登录账号。",
  INVITATION_UNAVAILABLE: "这份邀请已失效或不再可用，请刷新卡片状态，必要时请管理员重新邀请。",
  INVITATION_CONFLICT: "邀请或成员状态已发生变化，请刷新卡片和成员列表后再操作。",
  FORBIDDEN: "你暂时无权访问此会话，请确认账号和空间成员资格。",
  SERVICE_UNAVAILABLE: "服务暂时不可用，请稍后重试。",
  MESSAGE_CONFLICT: "这条消息的发送记录与内容不一致，请核对会话中的消息后再发送。",
  VALIDATION_ERROR: "请检查输入内容。",
  INVALID_DOCUMENT_REQUEST: "名称、节点或版本不符合要求。",
  RATE_LIMIT_EXCEEDED: "操作过于频繁，请稍后再试。",
  TOO_MANY_ATTEMPTS: "尝试次数过多，请稍后再试。",
};
const invitationConflicts: Record<string, string> = {
  "This user already has a workspace membership": "对方已经是空间成员，无需重复邀请；如已暂停，请先确认其成员状态。",
  "An invitation is already pending or the user is already a member": "已存在待处理邀请，或对方已经是成员。请先查看私聊邀请卡片和成员列表。",
};
export const errorText = (error: unknown) =>
  error instanceof ApiError
    ? `${(error.code === "INVITATION_CONFLICT" ? invitationConflicts[error.message] : undefined) ?? messages[error.code] ?? error.message} (${error.code})`
    : error instanceof Error
      ? error.message
      : "操作失败，请重试。";

// Access tokens remain in memory. Refresh cookies are managed only by the browser/server.
const defaultTransport: typeof fetch = (...args) => fetch(...args);
export class ApiClient {
  private session: Session | null = null;
  private refreshing: Promise<Session> | null = null;
  private generation = 0;
  private epoch: string | null = null;
  private requests = new Set<AbortController>();
  onSession: (session: Session | null) => void = () => {};
  currentUserId(): string | null { return this.session ? String(this.session.id) : null; }
  constructor(private transport: typeof fetch = defaultTransport,
    private coordination: SessionCoordination | undefined = transport === defaultTransport ? browserSessionCoordination() : undefined) {
    coordination?.subscribe(() => this.observeSession());
  }
  private changed() { return new ApiError("SESSION_CHANGED", 409, messages.SESSION_CHANGED); }
  private observeSession() {
    const shared = this.coordination?.read();
    if (this.session && shared && this.epoch !== shared.epoch) this.invalidate();
  }
  private invalidate() {
    this.generation++;
    for (const request of this.requests) request.abort();
    this.publish(null);
  }
  private assertGeneration(generation: number) {
    this.observeSession();
    if (this.generation !== generation) throw this.changed();
  }
  private announce(session: Session | null, fresh = false) {
    const shared = this.coordination?.read();
    const stamp: SessionStamp = !fresh && session && shared?.userId === String(session.id) && shared.sessionId === session.sessionId
      ? shared : { epoch: crypto.randomUUID(), userId: session ? String(session.id) : null, sessionId: session?.sessionId };
    this.epoch = stamp.epoch;
    this.coordination?.write(stamp);
    this.publish(session);
  }
  private expectedHeaders(session = this.session): HeadersInit {
    return session?.sessionId ? { "X-Session-ID": session.sessionId } : {};
  }

  private publish(session: Session | null) {
    this.session = session;
    this.onSession(session);
  }

  private async send<T>(
    path: string,
    options: RequestInit = {},
    token?: string,
    binary = false,
  ): Promise<T> {
    const controller = new AbortController();
    this.requests.add(controller);
    let timedOut = false;
    const abort = () => controller.abort();
    if (options.signal?.aborted) abort();
    options.signal?.addEventListener("abort", abort, { once: true });
    const deadline = setTimeout(() => { timedOut = true; controller.abort(); }, binary || options.body instanceof FormData ? 60000 : 12000);
    const timeoutError = () => new ApiError("REQUEST_TIMEOUT", 0,
      "请求超时。输入内容仍保留；如果刚才执行了修改，请先刷新确认结果，再决定是否重试。");
    try {
    const headers = new Headers(options.headers);
    if (typeof options.body === "string") headers.set("Content-Type", "application/json");
    if (token) headers.set("Authorization", `Bearer ${token}`);
    let response: Response;
    try {
      response = await this.transport("/api/v1" + path, {
        ...options,
        signal: controller.signal,
        headers,
        credentials: "same-origin",
        cache: "no-store",
      });
    } catch (error) {
      if (timedOut) throw timeoutError();
      if (error instanceof DOMException && error.name === "AbortError")
        throw error;
      throw new Error(
        "无法连接服务。若正在执行修改，请先刷新确认结果，不要连续重复提交。",
      );
    }
    if (binary && response.ok) {
      try { return await response.blob() as T; }
      catch (error) { if (timedOut) throw timeoutError(); throw error; }
    }
    let result: Envelope<T>;
    try {
      result = await response.json();
    } catch {
      if (timedOut) throw timeoutError();
      if (options.signal?.aborted) throw new DOMException("Aborted", "AbortError");
      throw new ApiError(
        "SERVICE_UNAVAILABLE",
        response.status,
        "后端服务未就绪，请检查对应服务是否启动。",
      );
    }
    if (!response.ok || result.code !== "OK")
      throw new ApiError(
        result.code ?? "HTTP_ERROR",
        response.status,
        result.message ?? "请求失败",
      );
    return result.data;
    } finally {
      this.requests.delete(controller);
      clearTimeout(deadline);
      options.signal?.removeEventListener("abort", abort);
    }
  }

  // Serialize cookie rotations across tabs when Web Locks is available; same-tab callers share a promise.
  private withSessionLock<T>(action: () => Promise<T>): Promise<T> {
    return typeof navigator !== "undefined" && navigator.locks
      ? navigator.locks.request("concordia-auth-cookie", action)
      : action();
  }
  refresh(): Promise<Session> {
    if (!this.refreshing) {
      const generation = this.generation;
      const expected = this.session;
      this.refreshing = this.withSessionLock(() => {
        this.assertGeneration(generation);
        return this.send<Session>("/auth/refresh", { method: "POST", headers: this.expectedHeaders(expected) });
      })
        .then((session) => {
          this.assertGeneration(generation);
          if (expected && (String(expected.id) !== String(session.id) || expected.sessionId !== session.sessionId)) {
            this.invalidate(); throw this.changed();
          }
          if (expected) this.publish(session); else this.announce(session);
          return session;
        })
        .catch((error) => {
          if (error instanceof ApiError && error.code === "SESSION_CHANGED" && generation === this.generation) this.invalidate();
          else if (
            generation === this.generation &&
            error instanceof ApiError &&
            [400, 401, 403].includes(error.status)
          )
            { this.invalidate(); this.announce(null, true); }
          throw error;
        })
        .finally(() => {
          this.refreshing = null;
        });
    }
    return this.refreshing;
  }
  register(email: string, password: string, displayName: string) {
    // Registration does not publish a session or rotate a login cookie.
    return this.send<boolean>("/auth/register", json("POST", {
      email: email.trim(), password, displayName: displayName.trim(),
    }));
  }
  async login(email: string, password: string) {
    const session = await this.withSessionLock(async () => {
      const session = await this.send<Session>("/auth/login", {
        method: "POST",
        body: JSON.stringify({ email: email.trim(), password }),
      });
      this.generation++;
      for (const request of this.requests) request.abort();
      this.announce(session, true);
      return session;
    });
    return session;
  }
  async logout() {
    const generation = this.generation, expected = this.session;
    // Do not display a successful logout if the server could not revoke the cookie/session.
    await this.withSessionLock(async () => {
      this.assertGeneration(generation);
      try {
        await this.send(
          "/auth/logout",
          { method: "POST", headers: this.expectedHeaders(expected) },
          this.session?.accessToken,
        );
      } catch (error) {
        if (!(error instanceof ApiError) || error.status !== 401) throw error;
        // An expired/revoked bearer must not prevent revoking the still-present refresh cookie.
        this.assertGeneration(generation);
        await this.send("/auth/logout", { method: "POST", headers: this.expectedHeaders(expected) });
      }
      this.assertGeneration(generation);
      this.invalidate(); this.announce(null, true);
    });
  }
  download(path: string): Promise<Blob> { return this.request<Blob>(path, {}, true); }
  async request<T>(path: string, options: RequestInit = {}, binary = false): Promise<T> {
    const generation = this.generation;
    this.assertGeneration(generation);
    // Cookie bootstrap is explicit (refresh on application startup). A stale callback
    // after logout must not bootstrap a different tab's new login and replay its intent.
    if (!this.session) throw this.changed();
    const token = this.session?.accessToken;
    try {
      const result = await this.send<T>(path, options, token, binary);
      this.assertGeneration(generation); return result;
    } catch (error) {
      this.assertGeneration(generation);
      if (
        !(error instanceof ApiError) ||
        error.status !== 401 ||
        options.signal?.aborted
      )
        throw error;
      // Another request may already have refreshed while this one was in flight.
      if (!this.session || token === this.session.accessToken)
        await this.refresh();
      this.assertGeneration(generation);
      try {
        const result = await this.send<T>(path, options, this.session?.accessToken, binary);
        this.assertGeneration(generation); return result;
      } catch (retryError) {
        if (retryError instanceof ApiError && retryError.status === 401)
          { this.invalidate(); this.announce(null, true); }
        throw retryError;
      }
    }
  }
}
export const api = new ApiClient();
export const json = (method: string, body: unknown): RequestInit => ({
  method,
  body: JSON.stringify(body),
});
