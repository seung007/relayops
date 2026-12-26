package com.relayops.ddaiga;

import com.relayops.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 사람 전용 고객사의 글은 로컬 모델만 본다(설계서 2부 10장 "바깥 AI 차단", ADR-063). Python이 읽는 것과 같은 두 값
 * `AI_PROVIDER`·`VOC_AI_PROVIDER`(비면 `AI_PROVIDER`, 그것도 비면 local)를 Java도 읽어, 하나라도 local이 아니면
 * 그 고객사의 글을 고객 의견·고객 요약·개선 초안 경로로 보내기 전에 막는다. 막은 일은 연결 이력(AI_SKIP)과 로그에 남긴다.
 * 다른 고객사에는 아무것도 바꾸지 않는다.
 */
@Component
public class LocalAiGuard {
    private static final Logger log = LoggerFactory.getLogger(LocalAiGuard.class);
    public static final String CODE = "LOCAL_AI_ONLY_TENANT";

    private final HumanOnlyTenants tenants;
    private final DdaigaSyncLog syncLog;
    private final boolean localOnly;

    public LocalAiGuard(HumanOnlyTenants tenants, DdaigaSyncLog syncLog,
                        @Value("${relayops.ai.provider:local}") String aiProvider,
                        @Value("${relayops.ai.voc-provider:}") String vocProvider) {
        this.tenants = tenants;
        this.syncLog = syncLog;
        this.localOnly = localOnly(aiProvider, vocProvider);
    }

    /** 상담 분석은 AI_PROVIDER, 고객 의견·요약·초안은 VOC_AI_PROVIDER(비면 AI_PROVIDER)를 따른다. 둘 다 local이어야 로컬만 본다고 본다. */
    static boolean localOnly(String aiProvider, String vocProvider) {
        String ai = aiProvider == null || aiProvider.isBlank() ? "local" : aiProvider.strip().toLowerCase();
        String voc = vocProvider == null || vocProvider.isBlank() ? ai : vocProvider.strip().toLowerCase();
        return "local".equals(ai) && "local".equals(voc);
    }

    public boolean blocks(long organizationId) {
        return !localOnly && tenants.isHumanOnly(organizationId);
    }

    /** 막아야 하면 이력을 남기고 409를 던진다. 글은 Python으로 나가지 않는다. */
    public void requireLocal(long organizationId, String path) {
        if (!blocks(organizationId)) return;
        syncLog.append(organizationId, DdaigaSyncLog.Direction.AI_SKIP, 0, "SKIPPED_" + path, null, 0);
        log.warn("human-only tenant org={} path={} skipped: AI provider is not local", organizationId, path);
        throw new ApiException(HttpStatus.CONFLICT, CODE, "이 고객사의 글은 로컬 모델만 봅니다. 바깥 AI 설정에서는 이 분석을 건너뜁니다.");
    }
}
