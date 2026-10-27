"use client";

// 상담 목록 쪽 넘김. 첫 쪽(큐별 수 포함)을 받고 "더 보기"로 다음 쪽을 뒤에 붙인다.
// 큐·유형·회사·새로고침 번호가 바뀌면 처음부터 다시 받고, 그 전에 보낸 요청의 늦은 응답은 버린다(번호표).
import { useCallback, useEffect, useRef, useState } from "react";
import { crm, type ConversationList } from "@/lib/crm-api";
import type { ConversationSummaryView } from "@/lib/session-types";

export type ConversationPages = {
  first: ConversationList | null;
  items: ConversationSummaryView[];
  hasNext: boolean;
  loading: boolean;
  loadingMore: boolean;
  error: unknown;
  moreError: unknown;
  reload: () => Promise<void>;
  more: () => Promise<void>;
};

export function useConversationPages(enabled: boolean, queue: string, type: string | undefined, resetKey: unknown, size = 20): ConversationPages {
  const [first, setFirst] = useState<ConversationList | null>(null);
  const [items, setItems] = useState<ConversationSummaryView[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(enabled);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [moreError, setMoreError] = useState<unknown>(null);
  const ticket = useRef(0);

  const reload = useCallback(async () => {
    const mine = ++ticket.current;
    setLoadingMore(false);
    setMoreError(null);
    if (!enabled) { setLoading(false); return; }
    setLoading(true);
    setError(null);
    try {
      const page = await crm.conversations({ queue, type, size });
      if (mine !== ticket.current) return;
      setFirst(page);
      setItems(page.conversations);
      setCursor(page.page?.hasNext ? page.page.nextCursor ?? null : null);
    } catch (failure) {
      if (mine === ticket.current) setError(failure);
    } finally {
      if (mine === ticket.current) setLoading(false);
    }
  }, [enabled, queue, type, size]);

  useEffect(() => {
    // 조건이 바뀌면 앞 조건의 목록을 바로 비워 다른 큐·회사의 행이 섞여 보이지 않게 한다
    setFirst(null);
    setItems([]);
    setCursor(null);
    void reload();
  }, [reload, resetKey]);

  const more = useCallback(async () => {
    if (!cursor || loadingMore) return;
    const mine = ticket.current;
    setLoadingMore(true);
    setMoreError(null);
    try {
      const page = await crm.conversations({ queue, type, size, cursor });
      if (mine !== ticket.current) return;
      setItems((current) => {
        const seen = new Set(current.map((c) => c.id));
        return [...current, ...page.conversations.filter((c) => !seen.has(c.id))];
      });
      setCursor(page.page?.hasNext ? page.page.nextCursor ?? null : null);
    } catch (failure) {
      if (mine === ticket.current) setMoreError(failure);
    } finally {
      if (mine === ticket.current) setLoadingMore(false);
    }
  }, [cursor, loadingMore, queue, type, size]);

  return { first, items, hasNext: cursor !== null, loading, loadingMore, error, moreError, reload, more };
}
