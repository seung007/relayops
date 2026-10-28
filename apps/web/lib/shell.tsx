"use client";

// 업무 화면 틀: 왼쪽 메뉴 + 본문. 메뉴는 GET /me의 capabilities로만 고른다(화면이 권한을 만들지 않음).
// 아래쪽에 직원·회사·직책, 회사 바꾸기, 로그아웃. 회사를 바꾸면 본문을 새 key로 다시 그려 이전 회사 상태를 버린다.
import {
  BarChart3, CheckSquare, HeartHandshake, Home, LogOut, MessageSquareQuote, MessagesSquare, Repeat2, Search, Settings, ShieldAlert, type LucideIcon,
} from "lucide-react";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import { useEffect, useState } from "react";
import { roleLabel, SessionProvider, useSession } from "@/lib/session";
import { Loading, Problem } from "@/lib/states";

type NavItem = { href: string; label: string; icon: LucideIcon; any?: string[]; soon?: boolean };

// any: 이 중 하나라도 허용되면 보인다. 없으면 로그인한 직원 모두. soon: 아직 새 로그인 방식에 잇지 않은 메뉴(눌러도 요청하지 않음)
export const NAV: NavItem[] = [
  { href: "/", label: "내 업무", icon: Home },
  { href: "/customers", label: "고객", icon: Search, any: ["CUSTOMER_SEARCH", "CUSTOMER_STATE_READ"] },
  { href: "/console", label: "상담", icon: MessagesSquare, any: ["CONVERSATION_READ", "CONVERSATION_TYPE_READ"] },
  { href: "/recovery", label: "관계 회복", icon: HeartHandshake, any: ["TASK_READ", "RECOVERY_RESULTS_READ", "RECOVERY_EVALUATE"] },
  { href: "/flows", label: "메시지 흐름", icon: Repeat2, any: ["FLOW_RESULTS_READ", "FLOW_TOGGLE", "FLOW_EVALUATE", "PRODUCT_CYCLE_WRITE", "FLOW_ADJUSTMENT_READ"] },
  { href: "/approvals", label: "승인함", icon: CheckSquare, any: ["COMPENSATION_DECIDE", "PROPOSAL_DECIDE", "COMPENSATION_LIMIT_SET", "MY_REQUESTS_READ", "POLICY_DECIDE"] },
  { href: "/voc", label: "고객 의견", icon: MessageSquareQuote, any: ["VOC_READ"] },
  { href: "/issues", label: "반복 문제", icon: ShieldAlert, any: ["ISSUE_READ"] },
  { href: "/performance", label: "성과", icon: BarChart3, any: ["FLOW_RESULTS_READ", "RECOVERY_RESULTS_READ", "KPI_READ", "STAGE_TRANSITIONS_READ"] },
  { href: "/settings", label: "설정", icon: Settings, any: ["COMPENSATION_LIMIT_SET", "STATE_RUN", "STATE_CORRECTION_RUN", "POLICY_READ", "ML_SCOPE_READ"] },
];

const BARE = ["/login", "/welcome", "/crm", "/legacy-console"];

export function Shell({ children }: { children: React.ReactNode }) {
  return <SessionProvider><Frame>{children}</Frame></SessionProvider>;
}

function Frame({ children }: { children: React.ReactNode }) {
  const path = usePathname() ?? "/";
  const router = useRouter();
  const { state, me, can, organizations, generation, switchOrganization, logout, refresh } = useSession();
  const bare = BARE.some((prefix) => path === prefix || path.startsWith(`${prefix}/`));
  const [switchError, setSwitchError] = useState<unknown>(null);
  const [switching, setSwitching] = useState(false);

  // 로그인 전이거나 회사를 고르지 않았으면 로그인 화면으로 보낸다
  useEffect(() => {
    if (bare) return;
    if (state.status === "signed-out" || (state.status === "ready" && !state.me.organization)) router.replace("/login");
  }, [bare, state, router]);

  if (bare) return <>{children}</>;
  if (state.status === "server-down") {
    return <main className="login-stage aurora-bg"><div style={{ width: "min(520px, 100%)" }}><Problem error={{ code: "SERVER_UNREACHABLE", message: "", status: 0 }} retry={() => void refresh()} /></div></main>;
  }
  if (!me?.organization) return <main className="page" aria-busy="true"><Loading /></main>;

  const items = NAV.filter((item) => !item.any || item.any.some(can));
  const others = organizations.filter((organization) => organization.id !== me.organization?.id);

  async function onSwitch(organizationId: string) {
    if (!organizationId || switching) return;
    setSwitchError(null);
    setSwitching(true);
    try {
      await switchOrganization(organizationId);
      router.push("/");
    } catch (failure) {
      setSwitchError(failure);
    } finally {
      setSwitching(false);
    }
  }

  async function onLogout() {
    await logout();
    router.replace("/login");
  }

  return (
    <div className="shell">
      <a className="skip-link" href="#main">본문으로 건너뛰기</a>
      <aside className="side" aria-label="주 메뉴">
        <Link className="side-brand" href="/">
          <span className="tile"><img src="/brand/hero_mascot.webp" alt="" /></span>RelayOps
        </Link>
        <nav className="side-nav">
          {items.map(({ href, label, icon: Icon }) => {
            const active = href === "/" ? path === "/" : path === href || path.startsWith(`${href}/`);
            return <Link key={href} href={href} aria-current={active ? "page" : undefined}><Icon aria-hidden="true" />{label}</Link>;
          })}
        </nav>
        <div className="side-foot">
          <div className="side-me">
            <b className="side-name">{me.user.displayName}</b>
            <small>{me.organization.name} · {roleLabel[me.role ?? ""] ?? "직책 미확인"}</small>
            {others.length > 0 && (
              <label style={{ marginTop: 8 }}>회사 바꾸기
                <select value="" disabled={switching} onChange={(event) => void onSwitch(event.target.value)}>
                  <option value="">{switching ? "바꾸는 중" : "다른 회사 고르기"}</option>
                  {others.map((organization) => (
                    <option key={organization.id} value={organization.id}>{organization.name} · {roleLabel[organization.role] ?? organization.role}</option>
                  ))}
                </select>
              </label>
            )}
            {switchError ? <small role="alert" style={{ color: "var(--red)" }}>회사를 바꾸지 못했어요. 다시 시도해 주세요.</small> : null}
          </div>
          <button className="btn small side-logout" onClick={() => void onLogout()}><LogOut size={14} aria-hidden="true" />로그아웃</button>
        </div>
      </aside>
      <main className="main-area" id="main" tabIndex={-1} key={`${generation}:${me.organization.id}`}>{children}</main>
    </div>
  );
}

export function PageHead({ crumb, title, desc, children }: { crumb?: string; title: string; desc?: React.ReactNode; children?: React.ReactNode }) {
  return (
    <header className="page-head rise">
      <div>
        {crumb && <div className="crumb">{crumb}</div>}
        <h1>{title}</h1>
        {desc && <p>{desc}</p>}
      </div>
      {children && <div className="acts">{children}</div>}
    </header>
  );
}

/** 기준 시각 막대. 숫자는 서버가 준 기준 시각 기준이라는 것을 함께 보인다. */
export function AsOfBar({ asOf, note }: { asOf?: string | null; note?: string }) {
  return (
    <div className="page-bar">
      <span>기준 <b className="num">{asOf ? formatDateTime(asOf) : "지금"}</b></span>
      {note && <span>{note}</span>}
    </div>
  );
}

export function formatDateTime(value: string): string {
  return new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" })
    .format(new Date(value));
}

export function formatDate(value: string): string {
  return new Intl.DateTimeFormat("ko-KR", { timeZone: "Asia/Seoul", year: "numeric", month: "short", day: "numeric" }).format(new Date(value));
}
