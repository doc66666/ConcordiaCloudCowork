import { originalText, type HistoryReference, type HistoryTurn } from "./history";

/** Deterministic previews, not invented model summaries. Full text stays in IndexedDB. */
export function turnPreview(turn: HistoryTurn) {
  const questions = turn.messages.filter(m => m.role === "user");
  const answer = turn.messages.filter(m => m.role === "assistant" && !m.toolCalls?.length).at(-1);
  const question = questions.map(m => m.content).join("\n");
  const answerText = answer?.content ?? turn.partialAnswer ?? "";
  const tools = turn.messages.filter(m => m.role === "tool");
  return { turnId: turn.id, turnStatus: turn.status, createdAt: turn.createdAt,
    question: question.slice(0, 700), answer: answerText.slice(0, 1200),
    questionTruncated: question.length > 700, answerTruncated: answerText.length > 1200,
    messageIds: [...questions.map(m => m.id), ...(answer ? [answer.id] : [])],
    toolCount: tools.length, tools: tools.slice(0, 5).map(m => ({ messageId: m.id, name: m.name,
      outcome: toolOutcome(m.content) })), moreTools: tools.length > 5,
    images: turn.messages.flatMap(m => m.images ?? []).slice(0, 5),
    imageCount: turn.messages.reduce((n, m) => n + (m.images?.length ?? 0), 0),
    caution: turn.status === "completed" ? "助手回答是历史陈述，操作结果需按需核对工具原文。" : "任务未完成；不能把部分输出当成功，不重放旧操作。" };
}
function toolOutcome(content: string) {
  try {
    const result = JSON.parse(content);
    if (result.error || result.isError) return "返回错误";
    if (result.status) return String(result.status).slice(0, 50);
    if (result.saved === true) return "已保存";
  } catch { /* opaque output stays opaque */ }
  return "已返回（详细结果按需读取）";
}
export function referenceIndex(ref: HistoryReference) {
  return { referenceId: ref.id, sourceSessionId: ref.sourceSessionId, sourceTitle: ref.sourceTitle,
    sourceWorkspaceId: ref.sourceWorkspaceId, sourceTurnId: ref.sourceTurnId, sourceTurnStatus: ref.sourceTurnStatus,
    messageId: ref.message.id, mode: ref.mode, reason: ref.reason,
    preview: (ref.turnSnapshot?.messages.find(m => m.role === "user")?.content ?? ref.message.content).slice(0, 160),
    recoverable: true };
}
export function referenceContext(ref: HistoryReference) {
  return { ...referenceIndex(ref), role: ref.message.role, createdAt: ref.message.createdAt,
    ...(ref.mode === "original" && ref.turnSnapshot ? { overview: turnPreview(ref.turnSnapshot) } : {}),
    text: ref.mode === "summary" ? ref.summary : ref.turnSnapshot ? undefined : originalText(ref.message) };
}
