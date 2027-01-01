package dev.settle.core.api;

import dev.settle.core.paymentswitch.ParticipantTokens;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Refuses a bank's request without that bank's token. Interceptors run after the endpoint has been
 * found, so no spelling of the path gets around this one, and before the body is read.
 */
@Configuration
class ParticipantTokenCheck implements WebMvcConfigurer, HandlerInterceptor {

    private final ParticipantTokens tokens;

    ParticipantTokenCheck(ParticipantTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/participants/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // The code the endpoint is going to use, read from the path in the same way.
        var path = (Map<?, ?>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String code = path == null ? null : (String) path.get("code");
        if (!tokens.accepts(code, request.getHeader(ParticipantTokens.HEADER))) {
            throw new UnauthorizedException("missing or wrong " + ParticipantTokens.HEADER);
        }
        return true;
    }
}
