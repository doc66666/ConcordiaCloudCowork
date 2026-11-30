import type { OAuthClientProvider, OAuthDiscoveryState, StoredOAuthTokens, StoredOAuthClientInformation } from "@modelcontextprotocol/client";
import { AgentGraphError } from "./graph";

// One instance belongs to one configured service in one panel. Nothing is persisted.
export class BrowserMcpOAuth {
  readonly provider: OAuthClientProvider;
  pending = false;
  private popup: Window | null = null;
  private verifier = "";
  private stateValue = crypto.randomUUID();
  private info: StoredOAuthClientInformation | undefined;
  private credentials: StoredOAuthTokens | undefined;
  private callback: URLSearchParams | undefined;
  private discovery: OAuthDiscoveryState | undefined;
  private listener: ((event: MessageEvent) => void) | undefined;
  constructor(clientId = "") {
    if (clientId) this.info = { client_id: clientId };
    const redirectUrl = new URL("/mcp-oauth-callback.html", location.origin).href;
    this.provider = {
      redirectUrl, clientMetadata: { client_name: "Concordia Browser Agent", redirect_uris: [redirectUrl],
        grant_types: ["authorization_code", "refresh_token"], response_types: ["code"], token_endpoint_auth_method: "none" },
      state: () => this.stateValue,
      clientInformation: () => this.info,
      saveClientInformation: value => { this.info = value; },
      tokens: () => this.credentials,
      saveTokens: value => { this.credentials = value; },
      saveCodeVerifier: value => { this.verifier = value; }, codeVerifier: () => this.verifier,
      saveDiscoveryState: value => { this.discovery = value; }, discoveryState: () => this.discovery,
      redirectToAuthorization: url => {
        if (!this.popup || this.popup.closed) throw new AgentGraphError("需要重新点击 OAuth 授权按钮。");
        if (!['https:', 'http:'].includes(url.protocol)) throw new Error("Invalid authorization URL");
        this.pending = true; this.popup.location.href = url.href;
      },
      invalidateCredentials: scope => {
        if (scope === "all" || scope === "tokens") this.credentials = undefined;
        if (scope === "all" || scope === "client") this.info = undefined;
        if (scope === "all" || scope === "verifier") this.verifier = "";
        if (scope === "all" || scope === "discovery") this.discovery = undefined;
      },
    };
  }
  /** Call synchronously inside the user's click handler to avoid popup blocking. */
  open() {
    this.closePopup(); this.callback = undefined; this.stateValue = crypto.randomUUID();
    this.popup = window.open("about:blank", "_blank", "popup,width=650,height=780");
    if (!this.popup) throw new AgentGraphError("浏览器拦截了授权窗口，请允许此页面弹窗后重试。");
    this.listener = event => {
      if (event.origin !== location.origin || event.source !== this.popup || event.data?.type !== "concordia-mcp-oauth") return;
      const params = new URLSearchParams(event.data.query);
      if (params.get("state") !== this.stateValue) return;
      this.callback = params;
    };
    window.addEventListener("message", this.listener);
  }
  async waitForCallback(signal: AbortSignal) {
    const end = Date.now() + 5 * 60 * 1000;
    try {
      while (!this.callback) {
        signal.throwIfAborted();
        if (!this.popup || this.popup.closed || Date.now() > end) throw new AgentGraphError("OAuth 授权未完成，请重新授权。");
        await new Promise(resolve => setTimeout(resolve, 100));
      }
      if (this.callback.has("error")) throw new AgentGraphError("OAuth 服务拒绝了本次授权。");
      return this.callback;
    } finally { this.pending = false; this.closePopup(); }
  }
  secrets() { return [this.credentials?.access_token, this.credentials?.refresh_token].filter((s): s is string => Boolean(s)); }
  closePopup() { if (this.listener) window.removeEventListener("message", this.listener); this.listener = undefined; this.popup?.close(); this.popup = null; }
  dispose() { this.closePopup(); this.credentials = undefined; this.info = undefined; this.discovery = undefined; this.verifier = ""; }
}
