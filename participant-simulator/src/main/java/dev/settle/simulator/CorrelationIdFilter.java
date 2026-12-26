package dev.settle.simulator;

import dev.settle.messages.CorrelationId;
import io.micrometer.context.ContextRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Logs everything the bank does about an instruction under the correlation id Settle sent with it,
 * and lets work that is scheduled for later take the id along.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class CorrelationIdFilter extends OncePerRequestFilter {

    CorrelationIdFilter() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(CorrelationId.LOG_KEY,
                () -> MDC.get(CorrelationId.LOG_KEY),
                id -> MDC.put(CorrelationId.LOG_KEY, id),
                () -> MDC.remove(CorrelationId.LOG_KEY));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = CorrelationId.acceptOrCreate(request.getHeader(CorrelationId.HEADER));
        response.setHeader(CorrelationId.HEADER, id);
        try (var ignored = MDC.putCloseable(CorrelationId.LOG_KEY, id)) {
            chain.doFilter(request, response);
        }
    }
}
