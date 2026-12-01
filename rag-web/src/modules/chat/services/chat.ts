import { buildApiUrl, request } from "../../../services/http";
import { getStoredToken } from "../../auth/storage";
import { ChatHandlers, ConfirmationCard, ConfirmationDecision, Conversation, MemoryQueryMessage } from "../types";

export function fetchConversations(userId: string) {
  return request<Conversation[]>(`/conversation?userId=${encodeURIComponent(userId)}`);
}

export function fetchConversationMessages(conversationId: string, signal?: AbortSignal) {
  return request<MemoryQueryMessage[]>(`/memory/v1/query?conversionId=${encodeURIComponent(conversationId)}`, { signal });
}

/** 恢复与实时事件共用校验，缺少工具参数或不属于当前会话的卡片不能裁决。 */
function readConfirmation(data: unknown, conversationId: string): ConfirmationCard {
  const card = data as Partial<ConfirmationCard> | null;
  if (!card || card.conversationId !== conversationId || typeof card.messageId !== "string" || !card.messageId ||
      typeof card.question !== "string" || !Array.isArray(card.calls) || !card.calls.length ||
      !card.calls.every(call => call && typeof call.name === "string" && call.name &&
        typeof call.arguments === "string" && (!call.displayName || typeof call.displayName === "string"))) {
    throw new Error("服务端返回的工具确认信息不完整");
  }
  return card as ConfirmationCard;
}

export async function fetchPendingConfirmation(conversationId: string, signal: AbortSignal) {
  const data = await request<unknown>(`/rag/v1/chat/confirm/pending?conversationId=${encodeURIComponent(conversationId)}`, { signal });
  return data === null ? null : readConfirmation(data, conversationId);
}

function extractSseText(raw: string) {
  try {
    const json = JSON.parse(raw);
    if (json && typeof json === "object") return String(json.content ?? json.data ?? json.message ?? json.text ?? raw);
  } catch {
    // Spring 的普通 token 和 taskId 直接放在 data 行中。
  }
  return raw;
}

export function streamChat(
  params: { userQuestion: string; conversationId: string; deepThinking: boolean },
  handlers: ChatHandlers, signal: AbortSignal
) {
  const query = new URLSearchParams({ ...params, deepThinking: String(params.deepThinking) });
  return readChatStream(`/rag/v1/chat?${query}`, params.conversationId, { signal }, handlers);
}

export function resumeChat(decision: ConfirmationDecision, handlers: ChatHandlers, signal: AbortSignal) {
  return readChatStream("/rag/v1/chat/confirm", decision.conversationId, {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(decision), signal
  }, handlers);
}

/** 首问与裁决共用 SSE 协议。confirm 自身是终止事件，意外断流需要回查服务端状态。 */
async function readChatStream(path: string, conversationId: string, init: RequestInit, handlers: ChatHandlers) {
  const headers = new Headers(init.headers);
  const token = getStoredToken();
  if (token) headers.set("s-token", token);

  const response = await fetch(buildApiUrl(path), { ...init, headers });
  const contentType = response.headers.get("Content-Type") ?? "";
  if (contentType.includes("application/json")) {
    const result = await response.json();
    throw new Error(result.message || "聊天请求未受理");
  }
  if (!response.ok || !response.body || !contentType.includes("text/event-stream")) {
    throw new Error(`聊天请求失败：${response.status}`);
  }

  handlers.onOpen?.();
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) throw new Error("聊天连接中断，请核对会话状态");
      buffer += decoder.decode(value, { stream: true });
      const frames = buffer.split(/\r?\n\r?\n/);
      buffer = frames.pop() ?? "";
      for (const frame of frames) {
        const lines = frame.split(/\r?\n/);
        const event = lines.find(line => line.startsWith("event:"))?.slice(6).trim();
        const raw = lines.filter(line => line.startsWith("data:")).map(line => line.replace(/^data: ?/, "")).join("\n");
        const text = extractSseText(raw);
        if (event === "confirm") {
          handlers.onConfirm(readConfirmation(JSON.parse(raw), conversationId));
          return;
        }
        if (event === "done" || raw.trim() === "[DONE]") {
          handlers.onDone();
          return;
        }
        if (event === "error") {
          handlers.onError(text || "服务端返回错误");
          return;
        }
        if (event === "cancel") {
          handlers.onCancelled?.(text || "当前聊天请求已取消");
          return;
        }
        if (event === "task") handlers.onTask?.(text);
        else if (event === "thinking") handlers.onThinking?.(text);
        else if ((!event || event === "message") && text) handlers.onToken(text);
      }
    }
  } finally {
    void reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function stopChatTask(taskId: string) {
  return request<void>(`/rag/v1/stop?taskId=${encodeURIComponent(taskId)}`, { method: "POST" });
}
