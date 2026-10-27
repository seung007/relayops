"use client";

// 화면 한 칸의 읽기 상태. 실패를 지우지 않고 다시 불러오기를 준다. 회사를 바꾸면 틀이 칸을 새로 그리므로 여기서 회사를 따로 보지 않는다.
import { useCallback, useEffect, useRef, useState } from "react";

export type Load<T> = { data: T | null; error: unknown; loading: boolean; reload: () => Promise<void> };

export function useLoad<T>(load: (() => Promise<T>) | null, deps: unknown[]): Load<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(load !== null);
  const latest = useRef(0);

  // eslint-disable-next-line react-hooks/exhaustive-deps
  const run = useCallback(async () => {
    if (!load) {
      setLoading(false);
      return;
    }
    const ticket = ++latest.current;
    setLoading(true);
    setError(null);
    try {
      const next = await load();
      if (ticket === latest.current) setData(next);
    } catch (failure) {
      if (ticket === latest.current) setError(failure);
    } finally {
      if (ticket === latest.current) setLoading(false);
    }
  }, deps);

  useEffect(() => {
    void run();
  }, [run]);

  return { data, error, loading, reload: run };
}

/** 쓰기 버튼 하나의 상태. 누르는 동안 다시 누르지 못하게 하고, 실패하면 입력을 지우지 않고 오류만 남긴다. */
export function useAction() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const lock = useRef(false);
  const run = useCallback(async (action: () => Promise<unknown>): Promise<boolean> => {
    if (lock.current) return false;
    lock.current = true;
    setBusy(true);
    setError(null);
    try {
      await action();
      return true;
    } catch (failure) {
      setError(failure);
      return false;
    } finally {
      lock.current = false;
      setBusy(false);
    }
  }, []);
  return { busy, error, run, clear: () => setError(null) };
}
