import { NextResponse, type NextRequest } from "next/server";

// /backend/customer/… 요청을 Java의 /api/customer/…로 넘긴다(설계서 6부 3장 "화면을 Vercel에 둘 때"). next.config의 rewrites 대신 여기서 넘겨
// 서버 전용 값을 요청 머리글에 붙일 수 있게 했다. 대상 주소·비밀값은 서버 환경 변수에서만 읽고 브라우저 코드에 넣지 않는다.
// - RELAYOPS_EDGE_SECRET이 있으면 공개 입구(게이트웨이)가 Vercel에서 온 요청인지 확인할 값을 붙인다. 브라우저가 같은 이름으로 보낸 값은 지운다.
// - Vercel에서는 방문자 주소를 Vercel이 넣은 머리글에서 읽어 따로 전한다(게이트웨이는 비밀값이 맞을 때만 이 값을 Java에 넘긴다).
const EDGE_HEADER = "x-relayops-edge";
const CLIENT_IP_HEADER = "x-relayops-client-ip";
const ADDRESS = /^[0-9a-fA-F:.]{2,45}$/;

function visitorAddress(request: NextRequest): string | null {
  const real = request.headers.get("x-real-ip")?.trim();
  const forwarded = request.headers.get("x-forwarded-for")?.split(",")[0]?.trim();
  const value = real || forwarded || "";
  return ADDRESS.test(value) ? value : null;
}

export function proxy(request: NextRequest) {
  const backend = process.env.RELAYOPS_BACKEND_URL ?? "http://127.0.0.1:8080";
  const rest = request.nextUrl.pathname.slice("/backend/customer".length);
  const target = new URL(`${backend}/api/customer${rest}${request.nextUrl.search}`);
  const headers = new Headers(request.headers);
  headers.delete("host"); // 대상 주소의 이름으로 다시 정해지게(터널은 이름으로 길을 찾음)
  headers.delete(EDGE_HEADER);
  headers.delete(CLIENT_IP_HEADER);
  headers.delete("x-relayops-public-https"); // 공개 HTTPS 표시는 게이트웨이만 붙인다
  const secret = process.env.RELAYOPS_EDGE_SECRET;
  if (secret) {
    headers.set(EDGE_HEADER, secret);
    const address = process.env.VERCEL ? visitorAddress(request) : null;
    if (address) headers.set(CLIENT_IP_HEADER, address);
  }
  return NextResponse.rewrite(target, { request: { headers } });
}

export const config = { matcher: "/backend/customer/:path*" };
