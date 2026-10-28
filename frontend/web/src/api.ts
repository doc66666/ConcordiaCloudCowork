import type { Envelope, Session } from "./types";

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
export class ApiClient {
  private session: Session | null = null;
  private refreshing: Promise<Session> | null = null;
  private generation = 0;
  onSession: (session: Session | null) => void = () => {};
  currentUserId(): string | null { return this.session ? String(this.session.id) : null; }
  constructor(private transport: typeof fetch = (...args) => fetch(...args)) {}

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
      this.refreshing = this.withSessionLock(() =>
        this.send<Session>("/auth/refresh", { method: "POST" }),
      )
        .then((session) => {
          if (generation !== this.generation)
            throw new ApiError("UNAUTHORIZED", 401, "会话已改变，请重新登录。");
          this.publish(session);
          return session;
        })
        .catch((error) => {
          if (
            generation === this.generation &&
            error instanceof ApiError &&
            [400, 401, 403].includes(error.status)
          )
            this.publish(null);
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
    const session = await this.withSessionLock(() =>
      this.send<Session>("/auth/login", {
        method: "POST",
        body: JSON.stringify({ email: email.trim(), password }),
      }),
    );
    this.generation++;
    this.publish(session);
    return session;
  }
  async logout() {
    // Do not display a successful logout if the server could not revoke the cookie/session.
    await this.withSessionLock(async () => {
      try {
        await this.send(
          "/auth/logout",
          { method: "POST" },
          this.session?.accessToken,
        );
      } catch (error) {
        if (!(error instanceof ApiError) || error.status !== 401) throw error;
        // An expired/revoked bearer must not prevent revoking the still-present refresh cookie.
        await this.send("/auth/logout", { method: "POST" });
      }
    });
    this.generation++;
    this.publish(null);
  }
  download(path: string): Promise<Blob> { return this.request<Blob>(path, {}, true); }
  async request<T>(path: string, options: RequestInit = {}, binary = false): Promise<T> {
    const token = this.session?.accessToken;
    try {
      return await this.send<T>(path, options, token, binary);
    } catch (error) {
      if (
        !(error instanceof ApiError) ||
        error.status !== 401 ||
        options.signal?.aborted
      )
        throw error;
      // Another request may already have refreshed while this one was in flight.
      if (!this.session || token === this.session.accessToken)
        await this.refresh();
      try {
        return await this.send<T>(path, options, this.session?.accessToken, binary);
      } catch (retryError) {
        if (retryError instanceof ApiError && retryError.status === 401)
          this.publish(null);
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
