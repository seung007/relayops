"use client";

// 직원 세션 문맥. 신원·회사·역할·허용 기능은 모두 서버의 GET /me가 정한다. 화면은 받은 capabilities로 메뉴와 버튼만 고른다.
// 회사를 바꾸거나 로그아웃하면 진행 중 요청을 끊고(abortAll) 본문을 새 key로 다시 그려 이전 회사의 상태를 버린다.
import { createContext, useCallback, useContext, useEffect, useMemo, useState } from "react";
import { abortAll, crm, failureKind, type Me, type Organization } from "@/lib/crm-api";

type SessionState =
  | { status: "loading" }
  | { status: "signed-out" }
  | { status: "server-down" }
  | { status: "ready"; me: Me };

type SessionValue = {
  state: SessionState;
  me: Me | null;
  can: (capability: string) => boolean;
  organizations: Organization[];
  generation: number;
  refresh: () => Promise<void>;
  signedIn: (me: Me, organizations: Organization[]) => void;
  switchOrganization: (organizationId: string) => Promise<void>;
  logout: () => Promise<void>;
};

const SessionContext = createContext<SessionValue | null>(null);
const ORGANIZATIONS_KEY = "relayops.organizations"; // 회사 이름·역할만. 비밀번호·토큰은 저장하지 않는다

function readOrganizations(): Organization[] {
  try {
    const raw = window.sessionStorage.getItem(ORGANIZATIONS_KEY);
    return raw ? (JSON.parse(raw) as Organization[]) : [];
  } catch {
    return [];
  }
}

function writeOrganizations(organizations: Organization[] | null) {
  try {
    if (organizations) window.sessionStorage.setItem(ORGANIZATIONS_KEY, JSON.stringify(organizations));
    else window.sessionStorage.removeItem(ORGANIZATIONS_KEY);
  } catch {
    // 저장소를 못 쓰면 회사 바꾸기만 숨긴다
  }
}

export function SessionProvider({ children }: { children: React.ReactNode }) {
  const [state, setState] = useState<SessionState>({ status: "loading" });
  const [organizations, setOrganizations] = useState<Organization[]>([]);
  const [generation, setGeneration] = useState(0);

  const refresh = useCallback(async () => {
    try {
      setState({ status: "ready", me: await crm.me() });
    } catch (failure) {
      const kind = failureKind(failure);
      setState(kind === "SERVER_DOWN" ? { status: "server-down" } : { status: "signed-out" });
    }
  }, []);

  useEffect(() => {
    setOrganizations(readOrganizations());
    void refresh();
  }, [refresh]);

  const signedIn = useCallback((me: Me, list: Organization[]) => {
    writeOrganizations(list);
    setOrganizations(list);
    setGeneration((n) => n + 1);
    setState({ status: "ready", me });
  }, []);

  // 회사를 고르면 서버가 세션 ID를 바꾼다. 바꾸는 동안 화면이 옛 세션 ID로 요청을 보내면 쿠키가 꼬일 수 있어
  // 끝날 때까지 본문을 그리지 않고(불러오는 중), 새 세션·새 CSRF 토큰을 받은 뒤에 새 key로 다시 그린다.
  const switchOrganization = useCallback(async (organizationId: string) => {
    abortAll();
    setState({ status: "loading" });
    try {
      const me = await crm.selectOrganization(organizationId);
      setGeneration((n) => n + 1);
      setState({ status: "ready", me });
    } catch (failure) {
      await refresh();
      throw failure;
    }
  }, [refresh]);

  const logout = useCallback(async () => {
    abortAll();
    try {
      await crm.logout();
    } catch {
      // 이미 끝난 세션이어도 화면은 로그아웃 상태로 둔다
    }
    writeOrganizations(null);
    setOrganizations([]);
    setGeneration((n) => n + 1);
    setState({ status: "signed-out" });
  }, []);

  const value = useMemo<SessionValue>(() => {
    const me = state.status === "ready" ? state.me : null;
    const capabilities = new Set(me?.capabilities ?? []);
    return {
      state, me, organizations, generation, refresh, signedIn, switchOrganization, logout,
      can: (capability: string) => capabilities.has(capability),
    };
  }, [state, organizations, generation, refresh, signedIn, switchOrganization, logout]);

  return <SessionContext.Provider value={value}>{children}</SessionContext.Provider>;
}

export function useSession(): SessionValue {
  const value = useContext(SessionContext);
  if (!value) throw new Error("SessionProvider 밖에서 useSession을 불렀습니다.");
  return value;
}

export const roleLabel: Record<string, string> = {
  OWNER: "대표", ADMIN: "시스템 운영 관리자", MANAGER: "CS 팀장", AGENT: "CS·고객경험 담당자", MARKETER: "마케팅 담당자", PLANNER: "상품·서비스 기획 담당자",
};
