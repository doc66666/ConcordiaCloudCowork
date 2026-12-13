import { EventSourceParserStream } from "eventsource-parser/stream";
import { isAIMessage, type BaseMessage } from "@langchain/core/messages";
import { estimateTokens } from "./context";

export const protocols = {
  auto: "自动识别",
  chat: "Chat Completions · reasoning_effort",
  responses: "Responses · 思考摘要",
  thinking: "Chat · thinking.type",
  enable: "Chat · enable_thinking",
  template: "Chat · chat_template_kwargs",
  router: "Chat · reasoning.enabled",
  default: "仅展示 · 不发送开关参数",
} as const;
export type ThinkingProtocol = keyof typeof protocols;
export interface ThinkingOptions { thinking?: boolean; thinkingProtocol?: ThinkingProtocol }
export function protocolFor(baseURL: string, protocol?: ThinkingProtocol): Exclude<ThinkingProtocol, "auto"> {
  if (protocol && protocol !== "auto") return protocol;
  const host = new URL(baseURL).hostname;
  if (host === "api.openai.com") return "responses";
  if (host === "api.deepseek.com") return "thinking";
  if (host === "openrouter.ai") return "router";
  if (/^dashscope(?:-[\w-]+)?\.aliyuncs\.com$/.test(host)) return "enable";
  return "chat";
}

function parameters(protocol: ReturnType<typeof protocolFor>, on: boolean) {
  switch (protocol) {
    case "responses": return { reasoning: on ? { effort: "medium", summary: "auto" } : { effort: "none" } };
    case "thinking": return { thinking: { type: on ? "enabled" : "disabled" } };
    case "enable": return { enable_thinking: on };
    case "template": return { chat_template_kwargs: { enable_thinking: on } };
    case "router": return { reasoning: { enabled: on } };
    case "chat": return { reasoning_effort: on ? "medium" : "none" };
    case "default": return {};
  }
}

type Fields = Record<string, unknown>;
const string = (value: unknown) => typeof value === "string" ? value : "";
function readable(value: unknown): string {
  if (Array.isArray(value)) return value.map(readable).join("");
  if (!value || typeof value !== "object") return string(value);
  const part = value as Fields;
  if (part.type === "reasoning.encrypted" || part.type === "redacted_thinking") return "";
  return string(part.text) || string(part.thinking) || string(part.reasoning) || readable(part.summary);
}

// Treat a leading, possibly token-split <think> block as a provider envelope.
// Literal tags inside a normal answer (for instance a code example) stay intact.
class ThinkingPrefix {
  private phase: "start" | "thinking" | "answer" = "start";
  private pending = "";
  read(text: string, show: (part: string) => void, done = false): string {
    if (this.phase === "answer") return text;
    this.pending += text;
    if (this.phase === "start") {
      const first = this.pending.trimStart();
      if (!done && "<think>".startsWith(first) && first !== "<think>") return "";
      if (!first.startsWith("<think>")) {
        this.phase = "answer";
        return this.pending;
      }
      this.pending = first.slice(7);
      this.phase = "thinking";
    }
    const end = this.pending.indexOf("</think>");
    if (end >= 0) {
      this.phase = "answer";
      show(this.pending.slice(0, end));
      return this.pending.slice(end + 8);
    }
    let keep = 0;
    // Closing-tag fragments are suffixes of arbitrary length, e.g. "</th".
    if (!done) for (let n = 7; n > 0; n--) {
      if (this.pending.endsWith("</think>".slice(0, n))) { keep = n; break; }
    }
    show(this.pending.slice(0, this.pending.length - keep));
    this.pending = this.pending.slice(this.pending.length - keep);
    return "";
  }
}

interface Replay {
  reasoning_content?: string;
  reasoning?: string;
  reasoning_details?: Fields[];
}

// One instance per streamed model request. Preserve signed/opaque
// provider fields for tool continuation, never display them or put them in the journal.
class ModelStream {
  private prefix = new ThinkingPrefix();
  readonly replay: Replay = {};
  private details = new Map<string, Fields>();
  private responseParts = new Set<string>();
  private ended = false;
  private responseDelta(payload: Fields) {
    const type = string(payload.type);
    if (type === "response.completed") this.ended = true;
    if (type === "response.failed" || type === "response.incomplete") throw new Error("INCOMPLETE_RESPONSE");
    // OpenAI provides a summary. Compatible Responses servers may stream an
    // explicit reasoning_text item instead. Encrypted payloads are never read.
    const match = /^response\.(reasoning_summary_text|reasoning_text)\.(delta|done)$/.exec(type);
    if (!match) return;
    const key = [match[1], payload.item_id, payload.summary_index ?? payload.content_index ?? 0].join(":");
    if (match[2] === "delta") {
      this.responseParts.add(key);
      this.show(string(payload.delta));
    } else if (!this.responseParts.has(key)) this.show(string(payload.text));
  }
  constructor(private show: (part: string) => void) {}

  private delta(data: string): string {
    if (data === "[DONE]") { this.ended = true; return data; }
    const payload = JSON.parse(data);
    if (string(payload.type).startsWith("response.")) {
      this.responseDelta(payload);
      return data;
    }
    const choice = payload.choices?.[0], delta = choice?.delta;
    if (choice?.finish_reason === "length" || choice?.finish_reason === "content_filter") throw new Error("INCOMPLETE_RESPONSE");
    if (choice?.finish_reason) this.ended = true;
    if (!delta) return data;
    const { reasoning_content, reasoning, reasoning_details, thinking } = delta;
    if (typeof reasoning_content === "string") this.replay.reasoning_content = (this.replay.reasoning_content ?? "") + reasoning_content;
    if (typeof reasoning === "string") this.replay.reasoning = (this.replay.reasoning ?? "") + reasoning;
    if (Array.isArray(reasoning_details)) {
      for (const part of reasoning_details) {
        if (!part || typeof part.type !== "string") continue;
        const key = part.type + ":" + (part.index ?? part.id ?? 0);
        const prior = this.details.get(key);
        const combined = { ...prior, ...part };
        for (const field of ["text", "summary", "data", "signature"]) {
          if (prior && typeof prior[field] === "string" && typeof part[field] === "string") combined[field] = prior[field] + part[field];
        }
        this.details.set(key, combined);
      }
      this.replay.reasoning_details = [...this.details.values()];
    }
    // Several gateways mirror one delta in both a string and a structured field.
    let visible = readable(reasoning_content) || readable(reasoning) || readable(reasoning_details) || readable(thinking);
    for (const field of ["reasoning_content", "reasoning", "reasoning_details", "thinking"]) delete delta[field];
    if (Array.isArray(delta.content)) {
      const parts: Fields[] = delta.content;
      visible ||= readable(parts.filter(p => ["reasoning", "thinking", "reasoning_content"].includes(String(p.type))));
      delta.content = parts.filter(p => p.type === "text" || p.type === "output_text").map(p => string(p.text)).join("");
    }
    if (visible) this.show(visible);
    if (typeof delta.content === "string" || choice.finish_reason) {
      const answer = this.prefix.read(string(delta.content), this.show, Boolean(choice.finish_reason));
      if (typeof delta.content === "string" || answer) delta.content = answer;
    }
    return JSON.stringify(payload);
  }

  convert(response: Response): Response {
    const body = response.body!.pipeThrough(new TextDecoderStream())
      .pipeThrough(new EventSourceParserStream({ maxBufferSize: 4 * 1024 * 1024 }))
      .pipeThrough(new TransformStream({
        transform: ({ event, data }, controller) => {
          const header = event ? "event: " + event + "\n" : "";
          controller.enqueue(header + "data: " + this.delta(data) + "\n\n");
        },
        // A clean TCP EOF alone must never authorize a partial tool batch.
        flush: () => { if (!this.ended) throw new Error("INCOMPLETE_RESPONSE"); },
      })).pipeThrough(new TextEncoderStream());
    return new Response(body, { status: response.status, headers: response.headers });
  }
}

async function rejectedSwitch(response: Response) {
  if (![400, 422].includes(response.status)) return false;
  try {
    const body = await response.clone().json();
    const error = body.error ?? body;
    const parameter = String(error.param ?? "");
    const message = [error.code, error.message, body.detail].join(" ");
    if (/context.length|reasoning_content|reasoning_details|tool.call|token.limit/i.test(message)) return false;
    return /^(reasoning(_effort)?|thinking|enable_thinking|chat_template_kwargs)(\.|$)/.test(parameter)
      || (/\b(reasoning(_effort)?|thinking|enable_thinking|chat_template_kwargs)\b/i.test(message)
        && /unsupported|not support|not allowed|invalid|unknown|unrecognized|not permitted|must be|does not have access/i.test(message));
  } catch { return false; }
}

// Per task, shared by model steps but never by different users, runs or the summarizer.
export class ReasoningTransport {
  private replay: { id: string; fields: Replay; tokens: number }[] = [];
  private current?: ModelStream;
  private fallback = false;
  readonly protocol: ReturnType<typeof protocolFor>;
  constructor(baseURL: string, private config: ThinkingOptions, private active: () => void,
    private show: (part: string) => void, private notice: (text: string) => void) {
    this.protocol = protocolFor(baseURL, config.thinkingProtocol);
  }

  // LangChain does not forward Chat extension fields. Attach them to exactly the
  // surviving assistant/tool exchange, even after old exchanges were compacted.
  remember(messages: BaseMessage[]) {
    const message = messages[0];
    if (!message || !isAIMessage(message)) return;
    const id = message.tool_calls?.[0]?.id;
    const fields = this.current?.replay;
    if (id && fields) this.replay.push({ id, fields, tokens: Object.keys(fields).length ? estimateTokens(fields) : 0 });
    this.current = undefined;
  }

  extraTokens(messages: BaseMessage[]) {
    const count = messages.filter(m => isAIMessage(m) && m.tool_calls?.length).length;
    return count ? this.replay.slice(-count).reduce((sum, entry) => sum + entry.tokens, 0) : 0;
  }

  fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    this.active();
    const body = JSON.parse(String(init?.body));
    const responses = Array.isArray(body.input);
    if (responses) body.store = false;
    if (!responses) {
      // Compaction only removes a prefix of complete exchanges. Pair from the
      // tail as some compatible servers restart tool IDs on every model step.
      const calls = body.messages.filter((m: { role: string; tool_calls?: unknown[] }) => m.role === "assistant" && m.tool_calls?.length);
      this.replay = calls.length ? this.replay.slice(-calls.length) : [];
      for (const [index, entry] of this.replay.entries()) {
        const message = calls[index];
        if (message.tool_calls[0].id === entry.id) Object.assign(message, entry.fields);
      }
    }
    const send = (params: Fields) => {
      this.active();
      return fetch(input, { ...init, credentials: "omit", redirect: "error", body: JSON.stringify({ ...body, ...params }) });
    };
    const params = this.fallback ? {} : parameters(responses ? "responses" : this.protocol, Boolean(this.config.thinking));
    let response = await send(params);
    // Only retry an explicit pre-stream parameter rejection. Never retry network
    // failures, context overflow, partial streams, model tool calls or writes.
    if (Object.keys(params).length && await rejectedSwitch(response)) {
      this.fallback = true;
      this.notice("模型不支持所选思考参数，本次已改用模型默认模式。可在设置中调整协议。");
      response = await send({});
    }
    if (!response.ok || !response.body) return response;
    this.current = new ModelStream(part => {
      if (part && this.config.thinking) { this.active(); this.show(part); }
    });
    return this.current.convert(response);
  };
}
