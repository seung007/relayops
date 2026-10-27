package com.relayops;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;

import java.util.Arrays;
import java.util.Map;

/**
 * 마이그레이션 전용 실행(배포 전환, docs/DEPLOYMENT.md "쓰기를 멈추는 전환"). Spring 앱을 띄우지 않고 Flyway만 실행한 뒤 끝난다.
 * 그래서 합성 시드(f0)·고객 의견 축 보정·작업자·예약 실행·발송이 하나도 시작되지 않는다(쓰기 중지 → 적용 → 대사 → 재기동 사이에 쓰기 없음).
 * 같은 이미지 안의 같은 마이그레이션 파일(application.yml의 spring.flyway.locations)과 같은 DB 설정 환경 변수(RELAYOPS_DB_URL·USERNAME·PASSWORD,
 * application.yml의 기본값 포함)를 쓴다. 켜는 법: 환경 변수 RELAYOPS_MIGRATE_ONLY=true 또는 인자 --migrate-only.
 */
public final class MigrateOnly {
    /** application.yml spring.flyway.locations와 같아야 한다(MigrateOnlyTest가 대조). */
    static final String LOCATIONS = "classpath:db/migration";
    static final String DEFAULT_URL = "jdbc:postgresql://localhost:54329/relayops";
    static final String DEFAULT_USERNAME = "relayops";
    static final String DEFAULT_PASSWORD = "relayops-local";

    private MigrateOnly() {}

    static boolean requested(String[] args, Map<String, String> env) {
        return "true".equalsIgnoreCase(env.getOrDefault("RELAYOPS_MIGRATE_ONLY", "")) || Arrays.asList(args).contains("--migrate-only");
    }

    /** 끝난 뒤 성공한 마지막 스키마 판. 실패하면 예외(종료 코드 1). */
    static String migrate(Map<String, String> env) {
        Flyway flyway = Flyway.configure()
                .dataSource(env.getOrDefault("RELAYOPS_DB_URL", DEFAULT_URL), env.getOrDefault("RELAYOPS_DB_USERNAME", DEFAULT_USERNAME),
                        env.getOrDefault("RELAYOPS_DB_PASSWORD", DEFAULT_PASSWORD))
                .locations(LOCATIONS)
                .load();
        MigrateResult result = flyway.migrate();
        MigrationInfo current = flyway.info().current();
        String version = current == null ? "0" : current.getVersion().getVersion();
        // 비밀값·접속 주소는 찍지 않는다
        System.out.println("migrate-only: applied=" + result.migrationsExecuted + " schema=" + version);
        return version;
    }

    static void runAndExit(Map<String, String> env) {
        try {
            migrate(env);
            System.exit(0);
        } catch (RuntimeException failure) {
            System.err.println("migrate-only: failed: " + failure.getMessage());
            System.exit(1);
        }
    }
}
