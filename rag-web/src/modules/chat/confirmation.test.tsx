import { act } from "react";
import { createRoot, Root } from "react-dom/client";
import { MemoryRouter } from "react-router-dom";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { clearAuthStorage, setStoredToken, setStoredUserId } from "../auth/storage";
import { ChatPage } from "./pages/ChatPage";

const card = {
  conversationId: "conv-1", messageId: "m-1", question: "更新工单",
  calls: [{ name: "tickets.update", displayName: "更新工单状态", arguments: '{"id":"90071992547409933","text":"<确认>"}' }]
};
const json = (data: unknown) => Response.json({ success: true, data });
const sse = (events: string) => new Response(events, { headers: { "Content-Type": "text/event-stream" } });

describe("工具执行确认", () => {
  let root: Root;
  let host: HTMLDivElement;
  let pending: typeof card | null;
  let history: { role: string; content: string }[];
  let failDecision: boolean;
  let failLookup: boolean;
  let decisions: unknown[];
  let queries: string[];
  let stale: boolean;

  function button(label: string) {
    const match = Array.from(host.querySelectorAll("button")).find(b => b.textContent?.includes(label));
    if (!match) throw Error("缺少按钮 " + label);
    return match;
  }

  async function mount() {
    root = createRoot(host);
    await act(async () => root.render(<MemoryRouter><ChatPage /></MemoryRouter>));
  }

  beforeEach(() => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    setStoredToken("token");
    setStoredUserId("u-1");
    sessionStorage.clear();
    decisions = [];
    queries = [];
    stale = false;
    pending = card;
    history = [];
    failDecision = false;
    failLookup = false;
    host = document.createElement("div");
    document.body.append(host);
    vi.stubGlobal("fetch", vi.fn(async (input: string, init?: RequestInit) => {
      if (input.startsWith("/api/conversation?")) return json([{ id: card.conversationId, title: "工单会话" }]);
      if (input.startsWith("/api/memory")) return json(history);
      if (input.includes("/confirm/pending?")) {
        if (failLookup) throw Error("状态查询断开");
        return json(pending);
      }
      if (input === "/api/rag/v1/chat/confirm") {
        expect(init?.method).toBe("POST");
        decisions.push(JSON.parse(String(init?.body)));
        if (failDecision) {
          failLookup = true;
          throw Error("连接中断");
        }
        pending = null;
        if (stale) return Response.json({ success: false, message: "本轮确认已失效" });
        return sse("event: task\ndata: t1\n\nevent: thinking\ndata: 分析\n\nevent: message\ndata: 已处理\n\nevent: done\ndata: t1\n\n");
      }
      if (input.startsWith("/api/rag/v1/chat?")) {
        const query = new URL(input, "http://localhost").searchParams;
        queries.push(query.get("userQuestion")!);
        pending = { ...card, conversationId: query.get("conversationId")! };
        return sse("event: task\r\ndata: t1\r\n\r\nevent: confirm\r\ndata: " + JSON.stringify(pending) + "\r\n\r\n");
      }
      throw Error("意外请求 " + input);
    }));
  });

  afterEach(async () => {
    if (root) await act(async () => root.unmount());
    host.remove();
    clearAuthStorage();
    sessionStorage.clear();
    vi.unstubAllGlobals();
  });

  it.each([true, false])("restores a pending turn and submits approved=%s once", async approved => {
    await mount();
    await act(async () => button("工单会话").click());
    expect(host.textContent).toContain(card.calls[0].displayName);
    expect(host.querySelector("pre")?.textContent).toBe(card.calls[0].arguments);
    expect(host.querySelector("textarea")?.disabled).toBe(true);

    await act(async () => root.unmount());
    await mount();
    const choice = button(approved ? "确认执行" : "拒绝执行");
    await act(async () => { choice.click(); choice.click(); });

    expect(decisions).toEqual([{ messageId: card.messageId, conversationId: card.conversationId, approved }]);
    expect(host.querySelectorAll(".chat-turn.user")).toHaveLength(1);
    expect(host.querySelectorAll(".chat-turn.assistant")).toHaveLength(1);
    expect(host.textContent).toContain("已处理");
    expect(host.querySelector("textarea")?.disabled).toBe(false);
  });

  it("handles a terminal confirm event on a new question and resumes the original assistant", async () => {
    await mount();
    const input = host.querySelector("textarea")!;
    const setValue = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, "value")!.set!;
    await act(async () => {
      setValue.call(input, card.question);
      input.dispatchEvent(new Event("input", { bubbles: true }));
    });
    await act(async () => input.form!.requestSubmit());
    expect(host.querySelector("pre")?.textContent).toBe(card.calls[0].arguments);
    await act(async () => input.form!.requestSubmit());
    const assistant = host.querySelector(".chat-turn.assistant");
    await act(async () => button("确认执行").click());
    expect(host.querySelector(".chat-turn.assistant")).toBe(assistant);
    expect(host.textContent).toContain("已处理");
    expect(queries).toEqual([card.question]);
  });

  it("recovers after a stale decision returned as JSON, allowing switching to another chat", async () => {
    await mount();
    await act(async () => button("工单会话").click());
    await act(async () => button("开启新对话").click());
    expect(host.querySelector("textarea")?.disabled).toBe(false);
    await act(async () => button("工单会话").click());
    stale = true;
    await act(async () => button("拒绝执行").click());
    expect(host.textContent).toContain("本轮确认已失效");
    expect(host.querySelector("pre")).toBeNull();
    expect(host.querySelector("textarea")?.disabled).toBe(false);
  });

  it("blocks a second decision after a lost response until the pending status is verified", async () => {
    failDecision = true;
    await mount();
    await act(async () => button("工单会话").click());
    await act(async () => button("确认执行").click());
    expect(host.querySelector("textarea")?.disabled).toBe(true);
    expect(host.textContent).toContain("重新查询");
    expect(decisions).toHaveLength(1);

    failLookup = false;
    pending = null;
    history = [{ role: "user", content: card.question }, { role: "assistant", content: "服务端已完成" }];
    await act(async () => button("重新查询").click());
    expect(host.textContent).toContain("服务端已完成");
    expect(host.querySelector("textarea")?.disabled).toBe(false);
    expect(decisions).toHaveLength(1);
  });
});
