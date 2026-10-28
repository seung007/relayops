"use client";

// 긴 작업(하루 실행·과거 날짜 정정)의 접수·진행·재연결. 서버는 202와 상태 주소를 돌려주고 실행은 서버 실행기에서 돈다.
// 상태 주소는 회사별 세션 저장소에 남겨 새로 고침·연결 끊김 뒤에도 같은 실행을 이어 본다. 끝나거나 이어 가기가 필요하면 지운다.
import { useCallback, useEffect, useRef, useState } from "react";
import { crm, type ApiError } from "@/lib/crm-api";
import { useSession } from "@/lib/session";

export type LongRunView = { status: string; resumable?: boolean; statusUrl?: string | null };

const storageKey = (org: string | undefined, key: string) => `relayops.longrun.${org ?? "none"}.${key}`;
const read = (name: string) => { try { return window.sessionStorage.getItem(name); } catch { return null; } };
const write = (name: string, value: string | null) => {
  try { if (value === null) window.sessionStorage.removeItem(name); else window.sessionStorage.setItem(name, value); } catch { /* 저장소를 못 쓰면 이 화면 동안만 본다 */ }
};

export function useLongRun<T extends LongRunView>(key: string) {
  const { me } = useSession();
  const org = me?.organization?.id;
  const name = storageKey(org, key);
  const [view, setView] = useState<T | null>(null);
  const [offline, setOffline] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const ticket = useRef(0);

  const follow = useCallback(async (statusUrl: string) => {
    const mine = ++ticket.current;
    write(name, statusUrl);
    let wait = 1500;
    while (mine === ticket.current) {
      try {
        const next = await crm.poll<T>(statusUrl);
        if (mine !== ticket.current) return;
        setOffline(false);
        wait = 1500;
        setView(next);
        if (next.status !== "RUNNING" || next.resumable) { write(name, null); return; }
      } catch (failure) {
        if (mine !== ticket.current) return;
        const code = (failure as ApiError)?.code;
        if (code === "ABORTED") return;
        if (code === "SERVER_UNREACHABLE") { setOffline(true); wait = Math.min(wait * 2, 10_000); }
        else { setError(failure); write(name, null); return; }
      }
      await new Promise((resolve) => setTimeout(resolve, wait));
    }
  }, [name]);

  // 새로 고침·다시 연결: 남겨 둔 상태 주소가 있으면 이어서 본다
  useEffect(() => {
    const saved = read(name);
    if (saved) void follow(saved);
    return () => { ticket.current++; };
  }, [name, follow]);

  /** 요청을 보내고 202면 상태 주소를 따라간다. 같은 날 다른 실행이 돌고 있으면(409) 그 실행을 따라간다. */
  const start = useCallback(async (call: () => Promise<T>) => {
    setError(null);
    try {
      const accepted = await call();
      setView(accepted);
      if (accepted.status === "RUNNING" && accepted.statusUrl && !accepted.resumable) void follow(accepted.statusUrl);
    } catch (failure) {
      const body = failure as ApiError & { statusUrl?: string };
      if (body?.code === "JOB_RUNNING" && body.statusUrl) { void follow(body.statusUrl); return; }
      setError(failure);
    }
  }, [follow]);

  const running = view?.status === "RUNNING" && !view.resumable;
  return { view, running, offline, error, start };
}
