"use client";

// 직원 로그인(메인 홈 확정안의 모양). 실제 세션 주소로 로그인 → 회사 선택 → 내 정보 순서로 간다.
// 비밀번호는 서버에만 보내고 저장하지 않는다. 이메일·비밀번호가 틀리면 비밀번호만 비우고, 서버에 닿지 못하면 둘 다 남긴다.
import Link from "next/link";
import { useRouter } from "next/navigation";
import { FormEvent, useEffect, useRef, useState } from "react";
import { crm, failureKind, type LoginResult, type Organization } from "@/lib/crm-api";
import { roleLabel, useSession } from "@/lib/session";
import { InlineProblem } from "@/lib/states";

export default function LoginPage() {
  const router = useRouter();
  const { state, organizations: stored, signedIn, logout } = useSession();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [login, setLogin] = useState<LoginResult | null>(null);
  const passwordRef = useRef<HTMLInputElement>(null);

  const pickCompany = login ? login.organizations : state.status === "ready" && !state.me.organization ? stored : null;

  useEffect(() => {
    if (state.status === "ready" && state.me.organization) router.replace("/");
  }, [state, router]);

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      const result = await crm.login(email.trim(), password);
      setPassword("");
      if (result.selectedOrganization) {
        signedIn(await crm.me(), result.organizations);
        router.replace("/");
      } else {
        setLogin(result);
      }
    } catch (failure) {
      setError(failure);
      if (failureKind(failure) === "SIGNED_OUT") {
        setPassword("");
        passwordRef.current?.focus();
      }
    } finally {
      setBusy(false);
    }
  }

  async function choose(organization: Organization) {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      const me = await crm.selectOrganization(organization.id);
      signedIn(me, pickCompany ?? [organization]);
      router.replace("/");
    } catch (failure) {
      setError(failure);
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="login-stage aurora-bg">
      <div className="login-card">
        <img className="login-hero" src="/brand/hero_mascot.webp" alt="택배 상자와 하트 말풍선을 든 RelayOps 마스코트" />
        <h1>RelayOps</h1>
        <p>AI 기반 이커머스 고객 문의 분류·응대 자동화</p>
        <div className="login-go">
          {pickCompany ? (
            <section className="login-form" aria-labelledby="pick-company">
              <h2 id="pick-company" className="login-step">일할 회사를 골라 주세요</h2>
              {pickCompany.length === 0 && <p className="muted">고를 수 있는 회사가 없어요. 다시 로그인해 주세요.</p>}
              {pickCompany.map((organization) => (
                <button key={organization.id} className="lp-btn block ghost company-pick" disabled={busy} onClick={() => void choose(organization)}>
                  <span>{organization.name}</span><small>{roleLabel[organization.role] ?? organization.role}</small>
                </button>
              ))}
              <InlineProblem error={error} />
              <button className="btn small" style={{ justifySelf: "center" }} onClick={() => { setLogin(null); void logout(); }}>다른 계정으로 로그인</button>
            </section>
          ) : (
            <form className="login-form" onSubmit={submit} aria-busy={busy}>
              <label>회사 이메일<input type="email" name="email" autoComplete="username" required value={email} onChange={(event) => setEmail(event.target.value)} /></label>
              <label>비밀번호<input ref={passwordRef} type="password" name="password" autoComplete="current-password" required value={password}
                onChange={(event) => setPassword(event.target.value)} /></label>
              <button className="lp-btn block" type="submit" disabled={busy}>{busy ? "확인하는 중" : "로그인"}</button>
              {error ? <LoginProblem error={error} /> : null}
            </form>
          )}
          <p className="login-new">아직 회사 계정이 없으신가요? <Link href="/welcome#contact">도입 문의</Link></p>
          <p className="login-inv">초대받은 직원은 메일의 초대 링크로 가입합니다</p>
          <p className="login-inv">마스코트 그림: AI 생성 이미지</p>
        </div>
      </div>
    </main>
  );
}

function LoginProblem({ error }: { error: unknown }) {
  const kind = failureKind(error);
  if (kind === "SIGNED_OUT") return <p className="inline-problem" role="alert">이메일 또는 비밀번호가 맞지 않아요.</p>;
  if (kind === "OTHER" && (error as { status?: number }).status === 429) {
    return <p className="inline-problem" role="alert">시도가 많아 잠시 막혔어요. 조금 뒤 다시 해 주세요.</p>;
  }
  return <InlineProblem error={error} />;
}
