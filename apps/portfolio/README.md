# RelayOps 공개 포트폴리오 페이지

프로젝트를 설명하는 **정적 페이지**다. CRM(Java·PostgreSQL·Python·관측 도구)은 여기서 실행되지 않는다. 화면 캡처와 수치는 합성 데이터 재현 환경에서 얻었고, 페이지에 출처 SHA를 적는다.

## 빌드

```bash
cd apps/portfolio
npm ci
npm run build   # next build(정적 내보내기 out/) + scripts/check.mjs
```

`scripts/check.mjs`는 빌드 결과에 내부 주소(`/api/console`, `/backend/`, 재현 환경 포트)나 비밀값처럼 보이는 문자열이 없는지, 페이지가 가리키는 파일이 모두 있는지 본다. 하나라도 걸리면 빌드가 실패한다.

## Vercel 연결(기존 계정, 무료 Hobby)

1. Vercel → Add New → Project → 이 저장소를 고른다. 다른 기존 프로젝트를 고치지 않고 새 프로젝트로 만든다.
2. Root Directory: `apps/portfolio`. Framework Preset: Next.js(자동). Build Command·Output은 기본값.
3. 환경 변수: 없음. 비밀값을 넣지 않는다.
4. 배포 뒤 비로그인 브라우저(시크릿 창)와 휴대폰에서 주소를 열어 본다.

저장소가 비공개면 Vercel이 저장소를 읽을 권한(GitHub 앱 연결)이 필요하다. 페이지의 GitHub 링크는 `content/site.ts`의 `github.public`을 `true`로 바꿀 때만 보인다(비공개 저장소 링크는 방문자에게 404).

## 자료 연결

시연 영상(MP4·자막 VTT)·6쪽 설명서 PDF·인프라 구조도는 별도 담당이 만든다. 파일을 `public/media/`에 넣고 `content/site.ts`의 `video`·`pdf`·`infra`에 경로를 적으면 그 칸이 나타난다. 값이 없으면 링크·버튼을 만들지 않는다.
