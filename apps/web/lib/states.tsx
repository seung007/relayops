"use client";

// 빈 칸 상태 다섯 가지를 서로 다른 모양으로: 불러오는 중, 없음, 권한 없음, 실패(서버 꺼짐·로그인 끝남 구분), 아직 연결 전.
// 일반 화면에는 서버 주소나 내부 코드를 쓰지 않는다. 실패 칸에만 문의용 요청 번호를 작게 둔다.
import { AlertTriangle, Hourglass, Lock, PlugZap, RefreshCw, ServerOff } from "lucide-react";
import Link from "next/link";
import { failureKind, type ApiError } from "@/lib/crm-api";

export function Loading({ lines = 3 }: { lines?: number }) {
  return (
    <div className="state loading" role="status" aria-live="polite">
      <span className="visually-hidden">불러오는 중</span>
      <div style={{ flex: 1, display: "grid", gap: 8 }} aria-hidden="true">
        {Array.from({ length: lines }, (_, i) => <div key={i} className="skeleton" style={{ width: `${92 - i * 14}%` }} />)}
      </div>
    </div>
  );
}

export function Empty({ title, children, mascot = true }: { title: string; children?: React.ReactNode; mascot?: boolean }) {
  return (
    <div className="state empty">
      {mascot && <img className="mascot" src="/brand/ai_01.webp" alt="" />}
      <div><b>{title}</b>{children}</div>
    </div>
  );
}

export function Forbidden({ children }: { children?: React.ReactNode }) {
  return (
    <div className="state forbidden" role="status">
      <Lock size={18} aria-hidden="true" />
      <div><b>이 직책으로는 볼 수 없어요</b>{children ?? "필요하면 대표나 팀장에게 권한을 요청해 주세요."}</div>
    </div>
  );
}

/** 새 로그인 방식에 아직 잇지 않은 기능. 쓴 글은 지우지 않고 요청도 보내지 않는다. */
export function Unavailable({ title, children }: { title: string; children?: React.ReactNode }) {
  return (
    <div className="state pending-api" role="status">
      <PlugZap size={18} aria-hidden="true" />
      <div><b>{title}</b>{children ?? "아직 새 로그인 방식에 연결되지 않은 기능이에요. 연결되면 여기에서 바로 쓸 수 있어요."}</div>
    </div>
  );
}

export function Waiting({ title, children }: { title: string; children?: React.ReactNode }) {
  return (
    <div className="state empty" role="status">
      <Hourglass size={18} aria-hidden="true" />
      <div><b>{title}</b>{children}</div>
    </div>
  );
}

/** 실패를 종류별로 보인다. 서버 꺼짐·로그인 끝남·권한 없음·연결 전을 섞지 않는다. */
export function Problem({ error, retry }: { error: unknown; retry?: () => void }) {
  const kind = failureKind(error);
  const known = error as ApiError | undefined;
  if (kind === "ABORTED") return null;
  if (kind === "FORBIDDEN") return <Forbidden>{known?.message}</Forbidden>;
  if (kind === "NOT_CONNECTED") return <Unavailable title="아직 연결 전이에요" />;
  if (kind === "SIGNED_OUT") {
    return (
      <div className="state forbidden" role="alert">
        <Lock size={18} aria-hidden="true" />
        <div><b>로그인이 끝났어요</b>다시 로그인하면 이어서 볼 수 있어요. <Link href="/login" className="more-link">로그인하기</Link></div>
      </div>
    );
  }
  if (kind === "SERVER_DOWN") {
    return (
      <div className="state error" role="alert">
        <ServerOff size={18} aria-hidden="true" />
        <div>
          <b>서버에 연결하지 못했어요</b>잠시 뒤 다시 시도해 주세요. 입력한 내용은 그대로 남겨 두었어요.
          {retry && <div style={{ marginTop: 8 }}><button className="btn small" onClick={retry}><RefreshCw size={14} aria-hidden="true" />다시 시도</button></div>}
        </div>
      </div>
    );
  }
  return (
    <div className="state error" role="alert">
      <AlertTriangle size={18} aria-hidden="true" />
      <div>
        <b>{kind === "NOT_FOUND" ? "찾을 수 없어요" : kind === "CONFLICT" ? "그사이 다른 사람이 바꿨어요" : "처리하지 못했어요"}</b>
        {known?.message ?? "잠시 뒤 다시 시도해 주세요."}
        {known?.requestId && <small className="muted" style={{ display: "block", marginTop: 4 }}>문의용 요청 번호 {known.requestId}</small>}
        {retry && <div style={{ marginTop: 8 }}><button className="btn small" onClick={retry}><RefreshCw size={14} aria-hidden="true" />다시 불러오기</button></div>}
      </div>
    </div>
  );
}

/** 버튼 바로 아래 한 줄 실패 안내. 입력값은 지우지 않는다. */
export function InlineProblem({ error }: { error: unknown }) {
  if (!error || failureKind(error) === "ABORTED") return null;
  const known = error as ApiError;
  const kind = failureKind(error);
  const text = kind === "SERVER_DOWN" ? "서버에 연결하지 못했어요. 입력한 내용은 그대로 있어요."
    : kind === "SIGNED_OUT" ? "로그인이 끝났어요. 다시 로그인해 주세요."
      : kind === "FORBIDDEN" ? known.message ?? "이 직책으로는 할 수 없어요."
        : kind === "NOT_CONNECTED" ? "아직 연결 전인 기능이에요."
          : known.message ?? "처리하지 못했어요.";
  return <p className="inline-problem" role="alert">{text}</p>;
}
