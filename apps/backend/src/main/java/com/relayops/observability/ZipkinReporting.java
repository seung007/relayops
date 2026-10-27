package com.relayops.observability;

import brave.handler.MutableSpan;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import zipkin2.reporter.BytesEncoder;
import zipkin2.reporter.BytesMessageSender;
import zipkin2.reporter.brave.AsyncZipkinSpanHandler;
import zipkin2.reporter.metrics.micrometer.MicrometerReporterMetrics;

import java.util.concurrent.TimeUnit;

/**
 * Zipkin 보고(관측 R5). 기본 자동 설정과 같은 비동기 보고에 두 가지만 더한다.
 * 1) 큐 상한: span 1,000개. 넘치면 요청을 기다리게 하지 않고 버린다(Zipkin이 느리거나 죽어도 업무 요청은 막히지 않음).
 * 2) 버린 수·큐 크기를 지표(zipkin_reporter_*)로 낸다. 관측 장애가 조용히 묻히지 않게 한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "management.tracing.enabled", havingValue = "true")
class ZipkinReporting {
    @Bean
    AsyncZipkinSpanHandler asyncZipkinSpanHandler(BytesMessageSender sender, BytesEncoder<MutableSpan> encoder, MeterRegistry registry) {
        return AsyncZipkinSpanHandler.newBuilder(sender)
                .queuedMaxSpans(1_000)
                .messageTimeout(1, TimeUnit.SECONDS)
                .metrics(MicrometerReporterMetrics.create(registry))
                .build(encoder);
    }
}
