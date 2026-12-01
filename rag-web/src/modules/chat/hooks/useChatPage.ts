import { useEffect, useMemo, useRef, useState } from "react";
import { getStoredUserId } from "../../auth/storage";
import {
  fetchConversationMessages, fetchConversations, fetchPendingConfirmation, resumeChat, stopChatTask, streamChat
} from "../services/chat";
import { ChatHandlers, ChatMessage, ConfirmationCard, Conversation } from "../types";

function createConversationId() {
  return crypto.randomUUID().replaceAll("-", "");
}

function chatMessage(role: string, content: string, id: string = crypto.randomUUID()): ChatMessage {
  return { id, role: role === "assistant" || role === "system" ? role : "user", content };
}

export function useChatPage() {
  const userId = getStoredUserId();
  const selectionKey = `rag-web:chat:${userId}`;
  const [restoredId] = useState(() => userId ? sessionStorage.getItem(selectionKey) : null);
  const [conversationId, setConversationId] = useState(() => restoredId || createConversationId());
  const [notice, setNotice] = useState("");
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const [conversationSearch, setConversationSearch] = useState("");
  const [question, setQuestion] = useState("");
  const [deepThinking, setDeepThinking] = useState(false);
  const [chatLoading, setChatLoading] = useState(false);
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [pending, setPending] = useState<ConfirmationCard | null>(null);
  const [lookup, setLookup] = useState<"ready" | "checking" | "unknown">(restoredId ? "checking" : "ready");
  const active = useRef<AbortController | null>(null);
  const taskId = useRef("");
  const composerBlocked = !!pending || lookup !== "ready";

  useEffect(() => {
    if (userId) void refreshConversations();
    if (restoredId) void loadConversation(restoredId);
    return () => {
      active.current?.abort();
      active.current = null;
    };
  }, []);

  async function refreshConversations() {
    if (!userId) return;
    try {
      setConversations((await fetchConversations(userId)) ?? []);
    } catch (error) {
      setNotice(error instanceof Error ? error.message : "刷新会话失败");
    }
  }

  /** 切换前先使旧请求失效，迟到的历史记录、确认卡和流结束回调都不能更新新会话。 */
  function detachChat() {
    active.current?.abort();
    active.current = null;
    const previousTask = taskId.current;
    taskId.current = "";
    setChatLoading(false);
    return previousTask;
  }

  function switchAway() {
    const previousTask = detachChat();
    if (previousTask) void stopChatTask(previousTask).catch(() => {});
    setQuestion("");
    setMessages([]);
    setPending(null);
    setNotice("");
  }

  /**
   * 待裁决的一轮尚未写入历史，读服务端快照时补回问题与助手占位。
   * 无法确认状态时保持输入锁定，允许重新查询或切换会话。
   */
  async function loadConversation(id: string, report = "") {
    active.current?.abort();
    const controller = new AbortController();
    active.current = controller;
    setLookup("checking");
    const [history, confirmation] = await Promise.allSettled([
      fetchConversationMessages(id, controller.signal), fetchPendingConfirmation(id, controller.signal)
    ]);
    if (active.current !== controller) return;
    active.current = null;

    const records = history.status === "fulfilled"
      ? (history.value ?? []).map(item => chatMessage(item.role, item.content)) : [];
    if (confirmation.status === "rejected") {
      if (records.length) setMessages(records);
      setPending(null);
      setLookup("unknown");
      setNotice([report, "暂时无法核对待确认状态"].filter(Boolean).join("。"));
      return;
    }
    const card = confirmation.value;
    if (card) {
      records.push(chatMessage("user", card.question), chatMessage("assistant", "", card.messageId));
    }
    // 网络中断后，历史可能正在落库；保留已显示的回答，以便用户核对。
    if (records.length || !report) setMessages(records);
    setPending(card);
    setLookup("ready");
    setNotice(history.status === "rejected" ? [report, "历史消息加载失败"].filter(Boolean).join("。") : report);
  }

  function selectConversation(conversation: Conversation) {
    switchAway();
    setConversationId(conversation.id);
    sessionStorage.setItem(selectionKey, conversation.id);
    setDeepThinking(conversation.deepThinking === 1);
    return loadConversation(conversation.id);
  }

  function newConversation() {
    switchAway();
    sessionStorage.removeItem(selectionKey);
    setConversationId(createConversationId());
    setLookup("ready");
  }

  function updateMessage(id: string, update: (message: ChatMessage) => ChatMessage) {
    setMessages(current => current.map(message => message.id === id ? update(message) : message));
  }

  function finishThinking(message: ChatMessage): ChatMessage {
    return message.thinkingStartedAt ? {
      ...message, thinkingCollapsed: true,
      thinkingDurationSeconds: Math.max(1, Math.round((Date.now() - message.thinkingStartedAt) / 1000))
    } : message;
  }

  /**
   * 首次提问新建一轮，确认和拒绝则沿用挂起助手的消息 ID。
   * 请求已发出即锁定按钮；连接中断只回查快照，不自动重发裁决。
   */
  async function runTurn(approved?: boolean) {
    if (active.current || lookup !== "ready") return;
    const userQuestion = question.trim();
    const decision = approved !== undefined && pending
      ? { conversationId, messageId: pending.messageId, approved } : null;
    if (approved === undefined ? pending || !userQuestion : !decision) return;

    const controller = new AbortController();
    active.current = controller;
    sessionStorage.setItem(selectionKey, conversationId);
    const assistantId = decision?.messageId ?? crypto.randomUUID();
    setNotice("");
    setChatLoading(true);
    if (!decision) {
      setQuestion("");
      setMessages(current => [...current, chatMessage("user", userQuestion), chatMessage("assistant", "", assistantId)]);
    }
    const handlers: ChatHandlers = {
      onOpen: () => {
        if (active.current === controller && decision) setPending(null);
      },
      onTask: id => {
        if (active.current === controller) taskId.current = id;
      },
      onToken: text => {
        if (active.current === controller) updateMessage(assistantId, message => ({ ...message, content: message.content + text }));
      },
      onThinking: text => {
        if (active.current !== controller) return;
        updateMessage(assistantId, message => ({
          ...message, thinkingCollapsed: false, thinkingStartedAt: message.thinkingStartedAt ?? Date.now(),
          thinkingContent: (message.thinkingContent ?? "") + text
        }));
      },
      onConfirm: card => {
        if (active.current !== controller) return;
        updateMessage(assistantId, message => ({ ...finishThinking(message), id: card.messageId }));
        setPending(card);
      },
      onError: message => { throw new Error(message); },
      onCancelled: message => { if (active.current === controller) setNotice(message); },
      onDone: () => {}
    };

    try {
      if (decision) await resumeChat(decision, handlers, controller.signal);
      else await streamChat({ userQuestion, conversationId, deepThinking }, handlers, controller.signal);
    } catch (error) {
      if (active.current !== controller) return;
      setChatLoading(false);
      taskId.current = "";
      const detail = error instanceof Error ? error.message : "聊天请求失败";
      await loadConversation(conversationId, decision ? `裁决结果请以会话记录为准。${detail}` : detail);
    } finally {
      if (active.current === controller) {
        updateMessage(assistantId, finishThinking);
        taskId.current = "";
        active.current = null;
        setChatLoading(false);
        void refreshConversations();
      }
    }
  }

  async function stopChat() {
    const previousTask = detachChat();
    // 停止的是模型生成；已发出的工具裁决只能向后端重新核对。
    const controller = new AbortController();
    active.current = controller;
    setLookup("checking");
    let report = "已停止当前聊天请求";
    try {
      if (previousTask) await stopChatTask(previousTask);
    } catch (error) {
      report = error instanceof Error ? error.message : "停止聊天失败";
    }
    if (active.current === controller) await loadConversation(conversationId, report);
  }

  const filteredConversations = useMemo(() => {
    const keyword = conversationSearch.trim().toLowerCase();
    return keyword ? conversations.filter(item =>
      `${item.title ?? ""} ${item.description ?? ""}`.toLowerCase().includes(keyword)
    ) : conversations;
  }, [conversationSearch, conversations]);

  return {
    userId, notice, conversationId, filteredConversations, conversationSearch, question, deepThinking,
    chatLoading, messages, pending, lookup, composerBlocked, refreshConversations, setConversationSearch,
    setQuestion, setDeepThinking, sendMessage: () => runTurn(), submitDecision: (approved: boolean) => runTurn(approved),
    stopChat, selectConversation, newConversation, retryLookup: () => loadConversation(conversationId),
    toggleThinking: (id: string) => updateMessage(id, message => ({ ...message, thinkingCollapsed: !message.thinkingCollapsed }))
  };
}
