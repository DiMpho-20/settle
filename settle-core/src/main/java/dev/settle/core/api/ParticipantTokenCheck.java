package dev.settle.core.api;

import dev.settle.core.security.ParticipantAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Refuses a bank's request without the right token. Interceptors run after the endpoint has been
 * found, so no spelling of the path gets around this one, and before the body is read.
 */
@Configuration
class ParticipantTokenCheck implements WebMvcConfigurer, HandlerInterceptor {

    private final ParticipantAuthentication authentication;

    ParticipantTokenCheck(ParticipantAuthentication authentication) {
        this.authentication = authentication;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/participants/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!authentication.accepts(request.getHeader(ParticipantAuthentication.HEADER))) {
            throw new UnauthorizedException("missing or wrong " + ParticipantAuthentication.HEADER);
        }
        return true;
    }
}
