// 공개 페이지 설정. 값이 없는 항목은 화면에 링크·버튼을 만들지 않는다(깨진 링크·가짜 다운로드 금지).
// 자료 담당이 최종 파일을 주면 public/media/에 넣고 아래 경로를 적는다. 빌드 뒤 scripts/check.mjs가 파일이 실제로 있는지 확인한다.
export const site = {
  /** 화면·측정에 쓴 CRM 코드 SHA(이 페이지 코드가 아니라 캡처·측정 당시 CRM). */
  crmSha: "8e68804",
  /** 캡처 때 쓴 화면 이미지 결함 수정이 들어간 SHA. */
  captureSha: "c03d434",
  /** 저장소가 공개일 때만 링크를 보인다. 비공개 저장소 링크는 방문자에게 404라 넣지 않는다. */
  github: { url: "https://github.com/seung007/relayops", public: false },
  /** 시연 영상(자막·음성 포함 MP4)과 자막 파일. 예: "/media/relayops-demo.mp4" */
  video: null as null | { src: string; captions?: string; poster?: string; label: string },
  /** 6쪽 설명서 PDF. 예: "/media/relayops-6p.pdf" */
  pdf: null as null | { href: string; label: string },
  /** 인프라 구조도 이미지(별도 담당이 갱신). 예: "/media/infra.webp" */
  infra: null as null | { src: string; alt: string },
};
