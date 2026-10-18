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
  INVALID_CREDENTIALS: "邮箱或密码不正确。",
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
  WORKSPACE_NOT_FOUND: "空间不存在或你已无权访问。",
  VALIDATION_ERROR: "请检查输入内容。",
  INVALID_DOCUMENT_REQUEST: "名称、节点或版本不符合要求。",
  RATE_LIMIT_EXCEEDED: "操作过于频繁，请稍后再试。",
  TOO_MANY_ATTEMPTS: "尝试次数过多，请稍后再试。",
};
export const errorText = (error: unknown) =>
  error instanceof ApiError
    ? `${messages[error.code] ?? error.message} (${error.code})`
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
  ): Promise<T> {
    const controller = new AbortController();
    let timedOut = false;
    const abort = () => controller.abort();
    if (options.signal?.aborted) abort();
    options.signal?.addEventListener("abort", abort, { once: true });
    const deadline = setTimeout(() => { timedOut = true; controller.abort(); }, 12000);
    const timeoutError = () => new ApiError("REQUEST_TIMEOUT", 0,
      "请求超时。输入内容仍保留；如果刚才执行了修改，请先刷新确认结果，再决定是否重试。");
    try {
    const headers = new Headers(options.headers);
    if (options.body) headers.set("Content-Type", "application/json");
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
    let result: Envelope<T>;
    try {
      result = await response.json();
    } catch {
      if (timedOut) throw timeoutError();
      if (options.signal?.aborted) throw new DOMException("Aborted", "AbortError");
      throw new ApiError(
        "SERVICE_UNAVAILABLE",
        response.status,
        "后端服务未就绪，请检查 Java 应用是否启动。",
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
  async request<T>(path: string, options: RequestInit = {}): Promise<T> {
    const token = this.session?.accessToken;
    try {
      return await this.send<T>(path, options, token);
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
        return await this.send<T>(path, options, this.session?.accessToken);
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
