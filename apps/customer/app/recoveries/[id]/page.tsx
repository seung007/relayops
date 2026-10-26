"use client";

// 고객 해결 확인 페이지. 링크 # 뒤 토큰을 읽고 곧바로 주소에서 지운다(새로 고침·공유·기록에 남지 않게).
// 열어 보기(GET)는 아무것도 기록하지 않고, 고객이 버튼을 눌렀을 때만 응답(POST)이 남는다.
import { useEffect, useRef, useState } from "react";
import { useParams } from "next/navigation";
import { recovery, RecoveryError, RecoveryView } from "@/lib/recovery";

type Phase = "loading" | "ready" | "done" | "error";

function keyFor(id: string): string {
  // 같은 응답을 다시 보내도(네트워크 재시도) 한 번만 기록되게 페이지마다 요청 키를 하나 둔다.
  const name = `recovery-key-${id}`;
  try {
    const saved = sessionStorage.getItem(name);
    if (saved) return saved;
    const fresh = crypto.randomUUID();
    sessionStorage.setItem(name, fresh);
    return fresh;
  } catch {
    return crypto.randomUUID();
  }
}

export default function RecoveryPage() {
  const { id } = useParams<{ id: string }>();
  const token = useRef<string>("");
  const [phase, setPhase] = useState<Phase>("loading");
  const [view, setView] = useState<RecoveryView | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [sending, setSending] = useState(false);

  useEffect(() => {
    function readLink() {
      const fragment = new URLSearchParams(window.location.hash.slice(1));
      token.current = fragment.get("token") ?? token.current;
      if (window.location.hash) window.history.replaceState(null, "", window.location.pathname);
      setView(null);
      setMessage(null);
      if (!token.current) {
        setPhase("error");
        setMessage("링크가 올바르지 않아요. 받은 메시지의 링크로 다시 열어 주세요.");
        return;
      }
      setPhase("loading");
      recovery.view(id, token.current).then(next => {
        setView(next);
        setPhase(next.currentFullyConfirmed ? "done" : "ready");
      }).catch((failure: RecoveryError) => {
        setPhase("error");
        setMessage(failure.status === 404 ? "확인할 수 있는 내용이 없어요. 링크가 만료됐을 수 있어요." : failure.message);
      });
    }
    readLink();
    // 같은 페이지에서 다른 링크(# 뒤만 다름)를 열어도 새 토큰으로 다시 읽는다
    window.addEventListener("hashchange", readLink);
    return () => window.removeEventListener("hashchange", readLink);
  }, [id]);

  async function answer(value: "RESOLVED" | "NOT_RESOLVED") {
    if (!view) return;
    setSending(true);
    setMessage(null);
    try {
      const next = await recovery.confirm(id, token.current, view.basisRevision, value, keyFor(id));
      setView(next);
      setPhase("done");
      setMessage(value === "RESOLVED" ? "확인해 주셔서 고마워요." : "알려 주셔서 고마워요. 담당 팀이 다시 살펴볼게요.");
    } catch (failure) {
      const error = failure as RecoveryError;
      if (error.code === "STALE_BASIS" && error.details) {
        setView(error.details); // 그사이 확인할 상담이 바뀌었으면 새 내용을 보여 주고 다시 누르게 한다
        setMessage(error.message);
      } else if (error.status === 410) {
        setPhase("done");
        setMessage("이미 응답해 주셨어요.");
      } else {
        setMessage(error.message ?? "응답을 보내지 못했어요. 잠시 뒤 다시 눌러 주세요.");
      }
    } finally {
      setSending(false);
    }
  }

  return (
    <main className="mx-auto max-w-md space-y-4 p-6 text-slate-900">
      <h1 className="text-lg font-semibold">문의하신 내용이 해결됐나요?</h1>
      {phase === "loading" && <p className="text-slate-600">불러오는 중…</p>}
      {phase === "error" && <p role="alert" className="rounded border border-red-300 bg-red-50 p-3 text-red-800">{message}</p>}
      {view && phase !== "error" && (
        <section className="space-y-3 rounded border p-4">
          <p>최근 문의 {view.conversationCount}건({view.conversationDates.join(", ")})에 대해 여쭤봐요.</p>
          {phase === "ready" && (
            <div className="flex gap-2">
              <button className="rounded bg-slate-900 px-4 py-2 text-white disabled:opacity-50" disabled={sending} onClick={() => answer("RESOLVED")}>
                해결됐어요
              </button>
              <button className="rounded border px-4 py-2 disabled:opacity-50" disabled={sending} onClick={() => answer("NOT_RESOLVED")}>
                아직이에요
              </button>
            </div>
          )}
          {message && <p role="status" className="text-slate-700">{message}</p>}
          {phase === "done" && !message && <p className="text-slate-700">이미 확인해 주셨어요.</p>}
        </section>
      )}
    </main>
  );
}
