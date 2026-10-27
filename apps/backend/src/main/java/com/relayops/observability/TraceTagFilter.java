package com.relayops.observability;

import io.micrometer.observation.ObservationFilter;
import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * 추적·요청 지표 다듬기(관측 R5).
 * 1) span에서 원래 주소(http.url)를 뺀다. 원래 주소에는 고객·주문·회사 번호가 들어갈 수 있다.
 *    경로 틀(uri: /api/console/customers/{id}/timeline)·방법·상태는 남으므로 어느 기능이 느렸는지는 그대로 보인다.
 * 2) 상태 확인·지표 수집(/actuator)은 관측하지 않는다(30초마다 생기는 span이 업무 추적을 덮지 않게).
 */
@Configuration(proxyBeanMethods = false)
class TraceTagFilter {
    @Bean
    ObservationFilter dropRawUrl() {
        return context -> context.removeHighCardinalityKeyValue("http.url");
    }

    @Bean
    ObservationPredicate skipActuator() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext server
                && server.getCarrier().getRequestURI().startsWith("/actuator"));
    }
}
