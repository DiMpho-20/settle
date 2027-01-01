package dev.settle.core.observability;

import io.micrometer.observation.ObservationPredicate;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

@Configuration(proxyBeanMethods = false)
class ObservabilityConfiguration {

    /** Health checks and scrapes every few seconds would bury the payments. */
    @Bean
    ObservationPredicate noActuatorRequests() {
        return (name, context) -> {
            HttpServletRequest request = context instanceof ServerRequestObservationContext observed ? observed.getCarrier() : null;
            return request == null || !request.getRequestURI().startsWith("/actuator");
        };
    }
}
